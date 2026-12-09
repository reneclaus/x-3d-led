package com.x3dled.app.scan

import android.content.Context
import android.util.Log
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.BrightnessCalibrationRecord
import com.x3dled.core.model.BrightnessCalibrationStep
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CodecConfig
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.ShortExposureFrameMeta
import com.x3dled.core.model.WledEvent
import com.x3dled.core.recon.ReconstructionPipeline
import com.x3dled.core.recon.ReconstructionResult
import com.x3dled.core.recon.ReconstructionStage
import com.x3dled.core.scan.BlobDetector
import com.x3dled.core.scan.BrightnessCaps
import com.x3dled.core.scan.CalibrationDensity
import com.x3dled.core.scan.DetectedBlob
import com.x3dled.core.scan.LedBrightnessCalibrator
import com.x3dled.core.scan.LedColorClass
import com.x3dled.core.scan.LiveScanProgressSnapshot
import com.x3dled.core.scan.LiveScanProgressTracker
import com.x3dled.core.scan.ShortExposurePoses
import com.x3dled.core.scan.ShortWindowTracker
import com.x3dled.core.scan.SparseEccCodec
import com.x3dled.core.scan.SyncLatencyCalibrator
import com.x3dled.core.wled.WledClient
import java.io.File
import java.util.Collections
import kotlin.math.PI
import kotlin.math.atan2
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private typealias CalibrationKey = Pair<LedColorClass, CalibrationDensity>

data class ScanLiveDiagnostics(
    val isScanning: Boolean = false,
    val isReplayMode: Boolean = false,
    val frameCount: Int = 0,
    val fps: Double = 0.0,
    val blobCount: Int = 0,
    val coverageFraction: Float = 0f,
    val coverageBins: List<Boolean> = List(COVERAGE_BINS) { false },
    val trackingHealth: TrackingHealth = TrackingHealth.TRACKING,
    val latestFrame: GrayscaleFrame? = null,
    val latestBlobs: List<DetectedBlob> = emptyList(),
    val liveProgress: LiveScanProgressSnapshot = LiveScanProgressSnapshot(),
    val statusMessage: String = "Ready to scan"
) {
    companion object {
        const val COVERAGE_BINS: Int = 24
    }
}

/**
 * Coordinates hardware/replay frame capture, synchronized WLED `SPARSE_ECC_V1` pattern emission,
 * live 360° angular coverage tracking, optional raw disk recording, and [ReconstructionPipeline].
 */
class ScanOrchestrator(
    private val appContext: Context,
    private val wledRepository: WledRepository,
    private val scope: CoroutineScope
) {
    private val _diagnostics = MutableStateFlow(ScanLiveDiagnostics())
    val diagnostics: StateFlow<ScanLiveDiagnostics> = _diagnostics.asStateFlow()

    private var activeSource: FramePoseSource? = null
    private var captureJob: Job? = null
    private var wledDriverJob: Job? = null
    private var liveDecodeJob: Job? = null
    private var completedCyclesChannel: Channel<Int>? = null
    private var liveTracker: LiveScanProgressTracker? = null
    private var glBlobExtractor: GlBlobExtractor? = null
    private var recorder: SessionRecorder? = null

    private var isDemoSession = false
    private var isRescanSession = false
    private var activeRescanBaseCloud: LedCloud? = null
    private var demoBundle: DemoScanBundle? = null
    private var liveCacheDir: File? = null
    private var capturedIntrinsics: CameraIntrinsics? = null
    private var configuredLedCount: Int = 500
    private var activeCodecConfig: CodecConfig = CodecConfig()
    private val capturedFrames = Collections.synchronizedList(ArrayList<ScanFrameMeta>())
    private val demoFramesByPath = Collections.synchronizedMap(
        LinkedHashMap<String, GrayscaleFrame>()
    )
    private val liveFrameRing =
        object : LinkedHashMap<String, GrayscaleFrame>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, GrayscaleFrame>?
            ): Boolean = size > 48
        }
    private val emittedEvents = Collections.synchronizedList(ArrayList<WledEvent>())
    private val recordedCycleLedMap =
        Collections.synchronizedMap(LinkedHashMap<Int, List<Int>>())

    // Exposure experiments (DECISIONS.md 6.19); all inert unless enabled in [activeExperiments].
    private var activeExperiments = ScanExperimentOptions()
    private var sourceUsesSharedCamera = false
    private var shortExposureJob: Job? = null
    private val shortExposureFrames = Collections.synchronizedList(
        ArrayList<ShortExposureFrameMeta>()
    )

    @Volatile
    private var brightnessCaps: BrightnessCaps? = null

    @Volatile
    private var brightnessRecord: BrightnessCalibrationRecord? = null

    @Volatile
    private var calibrationStatus: String? = null
    private var liveSyncDelay = CompletableDeferred<Double>()

    private val visitedBins = BooleanArray(ScanLiveDiagnostics.COVERAGE_BINS)
    private var centerAccumX = 0.0
    private var centerAccumY = 0.0

    @Volatile
    private var sessionStartMonoNs: Long = System.nanoTime()

    private var firstFrameReady = CompletableDeferred<Unit>()

    val sessionStartMonoNsProvider: () -> Long = { sessionStartMonoNs }

    fun startLiveScan(
        source: FramePoseSource,
        recordRawSession: Boolean,
        rescanBaseCloud: LedCloud? = null,
        experiments: ScanExperimentOptions = ScanExperimentOptions()
    ) {
        resetSession(
            isReplay = false,
            ledCount = wledRepository.activeLedCount(),
            recordRaw = recordRawSession,
            rescanBaseCloud = rescanBaseCloud
        )
        activeSource = source
        activeExperiments = experiments
        sourceUsesSharedCamera = source.usesSharedCamera
        _diagnostics.update {
            it.copy(
                isScanning = true,
                isReplayMode = false,
                statusMessage = "Starting ARCore camera…"
            )
        }
        Log.i(TAG, "Starting live ARCore scan (ledCount=$configuredLedCount, $experiments)")
        launchCaptureLoop(source)
        if (experiments.shortExposureCapture) launchShortExposureCollector(source)
        launchWledPatternLoop(configuredLedCount)
        scope.launch {
            runCatching { source.start() }.onFailure { err ->
                Log.e(TAG, "Camera source failed to start: ${err.message}", err)
                firstFrameReady.cancel()
                _diagnostics.update {
                    it.copy(
                        isScanning = false,
                        trackingHealth = TrackingHealth.UNAVAILABLE,
                        statusMessage = err.message ?: "Failed to start camera source"
                    )
                }
                stopWledDriverAndRelease()
            }
        }
    }

    fun startDemoScan(
        recordRawSession: Boolean,
        frameIntervalMs: Long = 18L,
        onReplayAutoComplete: () -> Unit = {}
    ) {
        val bundle = DemoScanSessionGenerator.generate()
        demoBundle = bundle
        isDemoSession = true
        resetSession(
            isReplay = true,
            ledCount = bundle.session.ledCount,
            recordRaw = recordRawSession
        )
        capturedIntrinsics = bundle.session.intrinsics
        emittedEvents.addAll(bundle.session.wledEvents)

        val replaySource =
            ReplayFramePoseSource(
                bundle = bundle,
                scope = scope,
                frameIntervalMs = frameIntervalMs
            )
        activeSource = replaySource
        _diagnostics.update {
            it.copy(
                isScanning = true,
                isReplayMode = true,
                statusMessage = "Replaying synthetic scan…"
            )
        }
        launchCaptureLoop(
            source = replaySource,
            expectedTotalFrames = bundle.session.frames.size,
            onAllFramesCaptured = onReplayAutoComplete
        )
        scope.launch { replaySource.start() }
    }

    suspend fun stopAndReconstruct(
        onProgress: (ReconstructionStage, Float) -> Unit
    ): Result<ReconstructionResult> {
        val capturedPlanes = activeSource?.snapshotRoomPlanes().orEmpty()
        stopCaptureOnly()
        val session =
            buildCurrentSession(roomPlanes = capturedPlanes)
                ?: return Result.failure(IllegalStateException("No scan frames captured"))

        val useDemoMap = isDemoSession
        val intr = session.intrinsics
        val cacheDirSnapshot = liveCacheDir

        recorder?.let { rec ->
            withContext(Dispatchers.IO) {
                if (!useDemoMap && cacheDirSnapshot != null) {
                    val total = session.frames.size.coerceAtLeast(1)
                    onProgress(ReconstructionStage.SAVING_RECORDING, 0f)
                    val exportedFrames =
                        session.frames.mapIndexed { idx, meta ->
                            if (idx % 15 == 0) {
                                onProgress(
                                    ReconstructionStage.SAVING_RECORDING,
                                    (idx.toFloat() / total).coerceIn(0f, 0.99f)
                                )
                            }
                            val rawFile = File(cacheDirSnapshot, meta.imagePath)
                            if (rawFile.exists()) {
                                val bytes = rawFile.readBytes()
                                if (bytes.size == intr.width * intr.height) {
                                    rec.saveFrame(
                                        meta,
                                        GrayscaleFrame(intr.width, intr.height, bytes)
                                    )
                                } else {
                                    meta
                                }
                            } else {
                                meta
                            }
                        }
                    val exportedShort =
                        session.shortExposureFrames.map { meta ->
                            val f = File(cacheDirSnapshot, meta.imagePath)
                            val bytes = if (f.exists()) f.readBytes() else null
                            if (bytes != null && bytes.size == intr.width * intr.height) {
                                rec.saveShortExposureFrame(
                                    meta,
                                    GrayscaleFrame(intr.width, intr.height, bytes)
                                )
                            } else {
                                meta
                            }
                        }
                    onProgress(ReconstructionStage.SAVING_RECORDING, 1f)
                    rec.writeSession(
                        session.copy(
                            frames = exportedFrames,
                            shortExposureFrames = exportedShort
                        )
                    )
                } else {
                    rec.writeSession(session)
                }
            }
        }
        Log.i(
            TAG,
            "Starting reconstruction: ${session.frames.size} frames, " +
                "${session.wledEvents.size} WLED events, cacheDir=${cacheDirSnapshot?.name}, " +
                "gpu=${!useDemoMap && glBlobExtractor != null}"
        )

        return withContext(Dispatchers.Default) {
            runCatching {
                ReconstructionPipeline.run(
                    session = session,
                    treeId = "scan-${System.currentTimeMillis()}",
                    frameLoader = { meta ->
                        if (useDemoMap) {
                            demoFramesByPath[meta.imagePath]
                        } else {
                            val dir = cacheDirSnapshot ?: return@run null
                            val f = File(dir, meta.imagePath)
                            if (!f.exists()) {
                                null
                            } else {
                                val bytes = f.readBytes()
                                if (bytes.size == intr.width * intr.height) {
                                    GrayscaleFrame(intr.width, intr.height, bytes)
                                } else {
                                    null
                                }
                            }
                        }
                    },
                    blobExtractor = if (useDemoMap) null else glBlobExtractor,
                    sparseRescanMode = isRescanSession,
                    rescanBaseCloud = if (isRescanSession) activeRescanBaseCloud else null,
                    onProgress = onProgress
                )
            }.onSuccess { res ->
                val validCount = session.frames.count { it.trackingValid }
                Log.i(
                    TAG,
                    "Reconstruction complete: decoded=${res.stats.uniqueDecodedCount}, " +
                        "tri0=${res.stats.initialTriangulatedCount}, " +
                        "postBA=${res.stats.postBaTriangulatedCount}, " +
                        "measured=${res.stats.measuredCount}/${res.cloud.ledCount}, " +
                        "interpolated=${res.stats.interpolatedCount}, " +
                        "syncDelay=${res.stats.syncDelayMs}ms (conf=${res.stats.syncConfidence}), " +
                        "frames=$validCount/${session.frames.size}"
                )
            }.onFailure { err ->
                Log.e(TAG, "Reconstruction failed: ${err.message}", err)
            }
        }.also {
            releaseResources()
        }
    }

    fun releaseResources() {
        glBlobExtractor?.close()
        glBlobExtractor = null
    }

    suspend fun stopCaptureOnly() {
        captureJob?.cancel()
        captureJob = null
        shortExposureJob?.cancel()
        shortExposureJob = null
        liveDecodeJob?.cancel()
        liveDecodeJob = null
        completedCyclesChannel?.close()
        completedCyclesChannel = null
        activeSource?.stop()
        activeSource = null
        stopWledDriverAndRelease()
        _diagnostics.update { it.copy(isScanning = false) }
    }

    fun lastRecordedDir(): String? = recorder?.outputDir?.absolutePath

    private fun resetSession(
        isReplay: Boolean,
        ledCount: Int,
        recordRaw: Boolean,
        rescanBaseCloud: LedCloud? = null
    ) {
        captureJob?.cancel()
        wledDriverJob?.cancel()
        liveDecodeJob?.cancel()
        liveDecodeJob = null
        shortExposureJob?.cancel()
        shortExposureJob = null
        activeExperiments = ScanExperimentOptions()
        sourceUsesSharedCamera = false
        shortExposureFrames.clear()
        brightnessCaps = null
        brightnessRecord = null
        calibrationStatus = null
        liveSyncDelay = CompletableDeferred()
        completedCyclesChannel?.close()
        completedCyclesChannel = null
        isDemoSession = isReplay
        isRescanSession = !isReplay && rescanBaseCloud != null && rescanBaseCloud.measuredCount > 0
        activeRescanBaseCloud = if (isRescanSession) rescanBaseCloud else null
        if (!isReplay) demoBundle = null
        glBlobExtractor?.close()
        glBlobExtractor = null
        configuredLedCount = ledCount.coerceIn(1, 1024)
        activeCodecConfig =
            if (isReplay) {
                demoBundle?.session?.codec ?: CodecConfig()
            } else {
                CodecConfig(slotDurationMs = LIVE_SLOT_DURATION_MS)
            }
        sessionStartMonoNs = System.nanoTime()
        firstFrameReady = CompletableDeferred()
        capturedIntrinsics = null
        capturedFrames.clear()
        demoFramesByPath.clear()
        synchronized(liveFrameRing) { liveFrameRing.clear() }
        emittedEvents.clear()
        recordedCycleLedMap.clear()
        visitedBins.fill(false)
        centerAccumX = 0.0
        centerAccumY = 0.0
        val cacheRoot = File(appContext.cacheDir, "scan_cache")
        cacheRoot.deleteRecursively()
        liveCacheDir =
            if (!isReplay) {
                File(cacheRoot, "session_${System.currentTimeMillis()}").apply { mkdirs() }
            } else {
                null
            }
        recorder =
            if (recordRaw) {
                SessionRecorder(appContext, "scan_${System.currentTimeMillis()}")
            } else {
                null
            }
        if (!isReplay) {
            glBlobExtractor = GlBlobExtractor.tryCreate()
        }
        val tracker = LiveScanProgressTracker(configuredLedCount, rescanBaseCloud)
        tracker.setGpuAcceleration(glBlobExtractor != null)
        liveTracker = tracker
        _diagnostics.value =
            ScanLiveDiagnostics(
                isScanning = false,
                isReplayMode = isReplay,
                liveProgress = tracker.snapshot()
            )
    }

    private fun launchCaptureLoop(
        source: FramePoseSource,
        expectedTotalFrames: Int? = null,
        onAllFramesCaptured: (() -> Unit)? = null
    ) {
        captureJob =
            scope.launch(Dispatchers.Default) {
                var lastTsMs = -1.0
                var emaFps = 0.0
                source.frames.collect { frame ->
                    if (!firstFrameReady.isCompleted) {
                        firstFrameReady.complete(Unit)
                        Log.i(
                            TAG,
                            "First frame received: ${frame.image.width}x${frame.image.height}"
                        )
                    }
                    if (capturedIntrinsics == null) {
                        capturedIntrinsics = frame.intrinsics
                    }
                    val path = "frame_%04d.gray".format(frame.frameIndex)
                    val lumaAvg = computeMeanLuma(frame.image)
                    var meta =
                        ScanFrameMeta(
                            frameIndex = frame.frameIndex,
                            timestampMs = frame.timestampMs,
                            pose = frame.pose,
                            imagePath = path,
                            meanLuma = lumaAvg,
                            trackingValid = frame.trackingHealth == TrackingHealth.TRACKING,
                            exposureTimeNs = frame.exposureTimeNs,
                            sensitivityIso = frame.sensitivityIso
                        )
                    if (isDemoSession) {
                        demoFramesByPath[meta.imagePath] = frame.image
                    } else {
                        val rawName = "frame_%04d.luma".format(frame.frameIndex)
                        meta = meta.copy(imagePath = rawName)
                        synchronized(liveFrameRing) {
                            liveFrameRing[rawName] = frame.image
                        }
                        liveCacheDir?.let { dir ->
                            File(dir, rawName).writeBytes(frame.image.luma)
                        }
                    }
                    capturedFrames.add(meta)

                    if (lastTsMs >= 0.0) {
                        val dt = (frame.timestampMs - lastTsMs).coerceAtLeast(1.0)
                        val instFps = 1000.0 / dt
                        emaFps = if (emaFps == 0.0) instFps else 0.8 * emaFps + 0.2 * instFps
                    }
                    lastTsMs = frame.timestampMs

                    // Update running orbit centroid & 360° azimuth coverage bin
                    val n = capturedFrames.size
                    centerAccumX += frame.pose.tx
                    centerAccumY += frame.pose.ty
                    val avgX = centerAccumX / n
                    val avgY = centerAccumY / n
                    val angle = atan2(frame.pose.ty - avgY, frame.pose.tx - avgX)
                    val normAngle = if (angle < 0.0) angle + 2.0 * PI else angle
                    val bin =
                        ((normAngle / (2.0 * PI)) * ScanLiveDiagnostics.COVERAGE_BINS)
                            .toInt()
                            .coerceIn(0, ScanLiveDiagnostics.COVERAGE_BINS - 1)
                    visitedBins[bin] = true
                    val covFrac = visitedBins.count { it }.toFloat() / visitedBins.size

                    val prevDiag = _diagnostics.value
                    val updatePreviewFrame =
                        prevDiag.latestFrame == null ||
                            frame.image.width < 480 ||
                            n % 2 == 0
                    val blobs =
                        if (updatePreviewFrame) {
                            BlobDetector.detect(frame.image, minPeakAboveBg = 28.0, maxBlobs = 120)
                        } else {
                            prevDiag.latestBlobs
                        }

                    _diagnostics.update { prev ->
                        prev.copy(
                            isScanning = true,
                            frameCount = n,
                            fps = emaFps,
                            blobCount = blobs.size,
                            coverageFraction = covFrac,
                            coverageBins = visitedBins.toList(),
                            trackingHealth = frame.trackingHealth,
                            latestFrame = if (updatePreviewFrame) frame.image else prev.latestFrame,
                            latestBlobs = blobs,
                            statusMessage =
                            calibrationStatus
                                ?: trackingStatus(frame.trackingHealth, covFrac)
                        )
                    }

                    if (expectedTotalFrames != null && n >= expectedTotalFrames) {
                        onAllFramesCaptured?.invoke()
                    }
                }
            }
    }

    private fun launchWledPatternLoop(ledCount: Int) {
        wledDriverJob =
            scope.launch(Dispatchers.IO) {
                val client = wledRepository.currentClient() ?: return@launch
                runCatching { firstFrameReady.await() }.getOrElse { return@launch }
                Log.i(TAG, "Starting WLED calibration preamble ($ledCount LEDs)")
                client.enableLiveStream()
                val rgbBuffer = RgbBuffer(ledCount)
                val codec = activeCodecConfig

                // 1. Calibration preamble
                for (slot in 0 until codec.calibrationSlotCount) {
                    if (!isActive) return@launch
                    val tMs = (System.nanoTime() - sessionStartMonoNs) / 1_000_000.0
                    SparseEccCodec.renderCalibrationPattern(slotIndex = slot, outBuffer = rgbBuffer)
                    client.sendFrame(rgbBuffer)
                    emittedEvents.add(
                        WledEvent(
                            sentTimestampMs = tMs,
                            slotIndex = slot,
                            phase = ScanPhase.CALIBRATION,
                            groupIndex = 0,
                            cycleIndex = 0
                        )
                    )
                    delay(codec.calibrationSlotDurationMs.toLong())
                }

                // 2. Adaptive dynamic SPARSE_ECC_V1 rotations
                val cycleChan =
                    Channel<Int>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                completedCyclesChannel = cycleChan
                val tracker = liveTracker
                val cacheDir = liveCacheDir
                if (tracker != null && cacheDir != null) {
                    liveDecodeJob =
                        launchLiveDecodeLoop(
                            codec = codec,
                            tracker = tracker,
                            cacheDir = cacheDir,
                            cycleChannel = cycleChan,
                            ledCount = ledCount,
                            blobExtractor = glBlobExtractor
                        )
                }

                if (activeExperiments.brightnessCalibration) {
                    brightnessCaps = runBrightnessCalibration(client, rgbBuffer, ledCount)
                }
                val caps = brightnessCaps

                var cycleIdx = 0
                var rotationIdx = 0
                while (isActive) {
                    val rotationCycles =
                        tracker?.buildNextRotationCycles(rotationIdx, maxPerCycle = 240)
                            ?: listOf(IntArray(0))
                    if (tracker != null) {
                        val updatedSnap = tracker.snapshot()
                        _diagnostics.update { it.copy(liveProgress = updatedSnap) }
                    }
                    for (groupIdx in rotationCycles.indices) {
                        val cycleLeds = rotationCycles[groupIdx]
                        recordedCycleLedMap[cycleIdx] = cycleLeds.toList()
                        val pal = tracker?.snapshotColorPalette()
                        val activeRgb = pal?.activeRgb?.let { caps?.applyAll(it) ?: it }
                        for (slotInCycle in 0 until codec.codeLength) {
                            if (!isActive) return@launch
                            val tMs = (System.nanoTime() - sessionStartMonoNs) / 1_000_000.0
                            if (pal != null) {
                                SparseEccCodec.renderDynamicEncodingPattern(
                                    slotInCycle = slotInCycle,
                                    cycleLeds = cycleLeds,
                                    activeRgbColors = activeRgb ?: pal.activeRgb,
                                    idleRgbColors = pal.idleRgb,
                                    steadyAlwaysMask = pal.steadyAlways,
                                    outBuffer = rgbBuffer
                                )
                            } else {
                                SparseEccCodec.renderEncodingPattern(
                                    slotInCycle = slotInCycle,
                                    activeGroup = groupIdx,
                                    groupCount = codec.groupCount,
                                    outBuffer = rgbBuffer
                                )
                            }
                            client.sendFrame(rgbBuffer)
                            emittedEvents.add(
                                WledEvent(
                                    sentTimestampMs = tMs,
                                    slotIndex = slotInCycle,
                                    phase = ScanPhase.ENCODING,
                                    groupIndex = groupIdx,
                                    cycleIndex = cycleIdx
                                )
                            )
                            delay(codec.slotDurationMs.toLong())
                        }
                        cycleChan.trySend(cycleIdx)
                        cycleIdx++
                    }
                    rotationIdx++
                }
            }
    }

    private fun launchLiveDecodeLoop(
        codec: CodecConfig,
        tracker: LiveScanProgressTracker,
        cacheDir: File,
        cycleChannel: Channel<Int>,
        ledCount: Int,
        blobExtractor: GlBlobExtractor?
    ): Job = scope.launch(Dispatchers.Default) {
        fun loadCachedFrame(meta: ScanFrameMeta): GrayscaleFrame? = loadLiveFrame(meta, cacheDir)

        delay(450L)
        var syncDelayMs = 120.0
        var locked = false
        for (attempt in 0 until 2) {
            val calibEvents =
                synchronized(emittedEvents) {
                    emittedEvents.filter { it.phase == ScanPhase.CALIBRATION }.toList()
                }
            val calibFrames = synchronized(capturedFrames) { capturedFrames.toList() }
            val res =
                SyncLatencyCalibrator.calibrate(
                    events = calibEvents,
                    frames = calibFrames,
                    frameLoader = ::loadCachedFrame
                )
            if (res.confidence >= 0.15) {
                syncDelayMs = res.estimatedDelayMs
                locked = true
                break
            }
            if (attempt == 0) delay(500L)
        }
        liveSyncDelay.complete(syncDelayMs)
        val snapAfterSync = tracker.setSyncLocked(syncDelayMs)
        _diagnostics.update { it.copy(liveProgress = snapAfterSync) }
        Log.i(TAG, "Live sync ${if (locked) "locked" else "fallback"}: ${syncDelayMs}ms")

        for (cycleIdx in cycleChannel) {
            if (!isActive) break
            val intr = capturedIntrinsics ?: continue
            val cycleEvents =
                synchronized(emittedEvents) {
                    emittedEvents.filter {
                        it.phase == ScanPhase.ENCODING && it.cycleIndex == cycleIdx
                    }.toList()
                }
            if (cycleEvents.isEmpty()) continue

            val cycleEndMs = cycleEvents.last().sentTimestampMs + codec.slotDurationMs
            val nowMs = (System.nanoTime() - sessionStartMonoNs) / 1_000_000.0
            val waitMs = ((cycleEndMs + syncDelayMs + 110.0) - nowMs).toLong()
            if (waitMs > 0L) delay(waitMs.coerceAtMost(500L))

            val tMin = cycleEvents.first().sentTimestampMs - 50.0
            val tMax = cycleEndMs + syncDelayMs + 150.0
            val cycleFrames =
                synchronized(capturedFrames) {
                    capturedFrames.filter { it.trackingValid && it.timestampMs in tMin..tMax }
                }
            if (cycleFrames.size < 4) continue

            val cycleLedMapping =
                recordedCycleLedMap[cycleIdx]?.let { mapOf(cycleIdx to it) }.orEmpty()
            val miniSession =
                ScanSession(
                    ledCount = ledCount,
                    intrinsics = intr,
                    codec = codec,
                    wledEvents = cycleEvents,
                    frames = cycleFrames,
                    cycleLedMap = cycleLedMapping
                )
            val obs =
                ShortWindowTracker.extractObservations(
                    session = miniSession,
                    syncDelayMs = syncDelayMs,
                    frameLoader = ::loadCachedFrame,
                    fastLiveMode = true,
                    blobExtractor = blobExtractor
                )
            val byFrame = cycleFrames.associateBy { it.frameIndex }
            val snap = tracker.ingestCycle(cycleIdx, obs, byFrame, intrinsics = intr)
            _diagnostics.update { it.copy(liveProgress = snap) }
            Log.i(
                TAG,
                "Live cycle $cycleIdx (${if (blobExtractor != null) "GPU" else "CPU"}, " +
                    "${snap.activeGroupCount}g): ${obs.size} obs -> " +
                    "locked=${snap.missingLockedCount}/${snap.expectedMissingCount}, " +
                    "partial=${snap.missingPartialCount}"
            )
        }
    }

    private fun loadLiveFrame(meta: ScanFrameMeta, cacheDir: File): GrayscaleFrame? {
        val cached = synchronized(liveFrameRing) { liveFrameRing[meta.imagePath] }
        if (cached != null) return cached
        val intr = capturedIntrinsics ?: return null
        val f = File(cacheDir, meta.imagePath)
        if (!f.exists()) return null
        val bytes = f.readBytes()
        return if (bytes.size == intr.width * intr.height) {
            GrayscaleFrame(intr.width, intr.height, bytes)
        } else {
            null
        }
    }

    /** Short-exposure experiment: caches each short frame next to the ARCore frames. */
    private fun launchShortExposureCollector(source: FramePoseSource) {
        val cacheDir = liveCacheDir ?: return
        shortExposureJob =
            scope.launch(Dispatchers.IO) {
                source.shortExposureFrames.collect { cap ->
                    val index = shortExposureFrames.size
                    val rawName = "short_%04d.luma".format(index)
                    File(cacheDir, rawName).writeBytes(cap.image.luma)
                    shortExposureFrames.add(
                        ShortExposureFrameMeta(
                            index = index,
                            timestampMs = cap.timestampMs,
                            sensorTimestampNs = cap.sensorTimestampNs,
                            imagePath = rawName,
                            burstId = cap.burstId,
                            burstIndex = cap.burstIndex,
                            evStops = cap.evStops,
                            requestedExposureTimeNs = cap.requestedExposureTimeNs,
                            requestedSensitivityIso = cap.requestedSensitivityIso,
                            referenceExposureTimeNs = cap.referenceExposureTimeNs,
                            referenceSensitivityIso = cap.referenceSensitivityIso,
                            exposureTimeNs = cap.exposureTimeNs,
                            sensitivityIso = cap.sensitivityIso,
                            frameDurationNs = cap.frameDurationNs,
                            meanLuma = computeMeanLuma(cap.image)
                        )
                    )
                }
            }
    }

    /**
     * Brightness-calibration experiment: runs after the sync preamble, before encoding. For each
     * flash color class and lit-LED density it alternates all-OFF and subset-ON holds, measures
     * LED peak luma at the exposure ARCore picks, and searches for the brightest level that does
     * not saturate. Returns the per-class caps; the record goes into `session.json`.
     */
    private suspend fun runBrightnessCalibration(
        client: WledClient,
        rgbBuffer: RgbBuffer,
        ledCount: Int
    ): BrightnessCaps? {
        val cacheDir = liveCacheDir ?: return null
        val criteria = LedBrightnessCalibrator.Criteria()
        fun nowMs(): Double = (System.nanoTime() - sessionStartMonoNs) / 1_000_000.0

        rgbBuffer.clear()
        client.sendFrame(rgbBuffer)
        var offStart = nowMs()
        // Keep the LEDs dark long enough that the sync estimate's window only sees the preamble.
        val firstOnNotBefore = offStart + BRIGHTNESS_PREAMBLE_GUARD_MS
        calibrationStatus = "Hold still: calibrating LED brightness…"
        val syncDelay =
            withTimeoutOrNull(BRIGHTNESS_SYNC_WAIT_MS) { liveSyncDelay.await() }
                ?: FALLBACK_SYNC_DELAY_MS
        val hold = maxOf(BRIGHTNESS_HOLD_MS, syncDelay + 80.0)

        fun framesIn(t0: Double, t1: Double): List<ScanFrameMeta> =
            synchronized(capturedFrames) { capturedFrames.filter { it.timestampMs in t0..t1 } }

        val steps = ArrayList<BrightnessCalibrationStep>()
        val searches = LinkedHashMap<CalibrationKey, LedBrightnessCalibrator.LevelSearch>()

        fun publish(final: Boolean) {
            val levels = LedBrightnessCalibrator.combineLevels(searches)
            brightnessRecord =
                BrightnessCalibrationRecord(
                    syncDelayMs = syncDelay,
                    holdMs = hold.toInt(),
                    saturationLuma = criteria.saturationLuma,
                    maxSaturatedFraction = criteria.maxSaturatedFraction,
                    maxP90PeakLuma = criteria.maxP90PeakLuma,
                    levels = if (final) levels.mapKeys { it.key.name } else emptyMap(),
                    levelsByDensity =
                    searches.entries.associate { (k, v) ->
                        "${k.first.name}/${k.second.name}" to v.resultLevel
                    },
                    steps = steps.toList()
                )
        }

        try {
            for (cls in LedColorClass.entries) {
                for (density in CalibrationDensity.entries) {
                    val subset =
                        LedBrightnessCalibrator.litSubset(ledCount, density.litCount(ledCount))
                    val search = LedBrightnessCalibrator.LevelSearch()
                    searches[cls to density] = search
                    while (currentCoroutineContext().isActive) {
                        val level = search.nextLevel() ?: break
                        calibrationStatus =
                            "Hold still: LED brightness ${cls.name.lowercase()} " +
                            "(${density.name.lowercase()}) at ${(level * 100).toInt()}%"
                        val onAt = maxOf(offStart + hold, firstOnNotBefore)
                        val wait = onAt - nowMs()
                        if (wait > 0) delay(wait.toLong())

                        val rgb = BrightnessCaps.colorAt(cls, level)
                        rgbBuffer.clear()
                        for (i in subset) {
                            rgbBuffer.setLed(
                                i,
                                (rgb ushr 16) and 0xFF,
                                (rgb ushr 8) and 0xFF,
                                rgb and 0xFF
                            )
                        }
                        val onStart = nowMs()
                        client.sendFrame(rgbBuffer)
                        delay(hold.toLong())
                        rgbBuffer.clear()
                        val nextOffStart = nowMs()
                        client.sendFrame(rgbBuffer)
                        // Wait for the last frames of the ON window to arrive.
                        delay((syncDelay + 40.0).toLong())

                        // Skip ~35 ms after each switch (transition / rolling-shutter frames).
                        val lag = syncDelay + 35.0
                        val lead = syncDelay - 15.0
                        val offMetas = framesIn(offStart + lag, onStart + lead)
                        val onMetas = framesIn(onStart + lag, nextOffStart + lead)
                        val measurement =
                            withContext(Dispatchers.Default) {
                                LedBrightnessCalibrator.measure(
                                    onFrames = onMetas.mapNotNull { loadLiveFrame(it, cacheDir) },
                                    offFrames = offMetas.mapNotNull { loadLiveFrame(it, cacheDir) },
                                    criteria = criteria
                                )
                            }
                        val outcome =
                            LedBrightnessCalibrator.evaluate(
                                measurement,
                                search.referenceBlobCount,
                                criteria
                            )
                        val medianExposure = median(onMetas.mapNotNull { it.exposureTimeNs })
                        val medianIso =
                            median(onMetas.mapNotNull { it.sensitivityIso?.toLong() })?.toInt()
                        steps.add(
                            BrightnessCalibrationStep(
                                colorClass = cls.name,
                                density = density.name,
                                litCount = subset.size,
                                level = level,
                                rgb = rgb,
                                offStartMs = offStart,
                                onStartMs = onStart,
                                offFrameIndices = offMetas.map { it.frameIndex },
                                onFrameIndices = onMetas.map { it.frameIndex },
                                blobCount = measurement?.blobCount ?: 0,
                                p50PeakLuma = measurement?.p50PeakLuma ?: 0.0,
                                p90PeakLuma = measurement?.p90PeakLuma ?: 0.0,
                                maxPeakLuma = measurement?.maxPeakLuma ?: 0.0,
                                saturatedFraction = measurement?.saturatedFraction ?: 0.0,
                                offMeanLuma = measurement?.offMeanLuma ?: 0.0,
                                onMeanLuma = measurement?.onMeanLuma ?: 0.0,
                                medianExposureTimeNs = medianExposure,
                                medianSensitivityIso = medianIso,
                                outcome = outcome.name
                            )
                        )
                        search.record(outcome, measurement?.blobCount ?: 0)
                        publish(final = false)
                        Log.i(
                            TAG,
                            "Brightness ${cls.name}/${density.name} level=$level " +
                                "frames=${onMetas.size}/${offMetas.size} -> $outcome " +
                                "(blobs=${measurement?.blobCount}, " +
                                "p90=${measurement?.p90PeakLuma}, " +
                                "sat=${measurement?.saturatedFraction})"
                        )
                        offStart = nextOffStart
                    }
                }
            }
        } finally {
            calibrationStatus = null
        }
        publish(final = true)
        val levels = LedBrightnessCalibrator.combineLevels(searches)
        Log.i(TAG, "Brightness calibration done (sync=${syncDelay}ms): $levels")
        return BrightnessCaps(levels)
    }

    private fun trackingStatus(health: TrackingHealth, coverage: Float): String =
        "${health.label} • ${(coverage * 100).toInt()}% 360°"

    private fun median(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private suspend fun stopWledDriverAndRelease() {
        wledDriverJob?.cancel()
        wledDriverJob = null
        wledRepository.currentClient()?.releaseLiveOverride()
    }

    private fun buildCurrentSession(roomPlanes: List<RoomPlane> = emptyList()): ScanSession? {
        val intrinsics = capturedIntrinsics ?: return null
        val framesSnapshot = synchronized(capturedFrames) { capturedFrames.toList() }
        if (framesSnapshot.isEmpty()) return null
        val eventsSnapshot = synchronized(emittedEvents) { emittedEvents.toList() }
        val codec = demoBundle?.session?.codec ?: activeCodecConfig
        val ledCount = demoBundle?.session?.ledCount ?: configuredLedCount
        val cycleMapSnapshot = synchronized(recordedCycleLedMap) { recordedCycleLedMap.toMap() }
        val shortSnapshot = synchronized(shortExposureFrames) { shortExposureFrames.toList() }
        val isLive = !isDemoSession
        return ScanSession(
            ledCount = ledCount,
            intrinsics = intrinsics,
            codec = codec,
            wledEvents = eventsSnapshot,
            frames = framesSnapshot,
            roomPlanes = roomPlanes,
            cycleLedMap = cycleMapSnapshot,
            experiments = if (isLive) activeExperiments.toRecord(sourceUsesSharedCamera) else null,
            brightnessCalibration = brightnessRecord,
            shortExposureFrames = ShortExposurePoses.attach(framesSnapshot, shortSnapshot)
        )
    }

    private fun computeMeanLuma(frame: GrayscaleFrame): Double {
        var sum = 0L
        for (b in frame.luma) sum += (b.toInt() and 0xFF)
        return sum.toDouble() / frame.luma.size.coerceAtLeast(1)
    }

    companion object {
        private const val TAG: String = "ScanOrchestrator"
        private const val LIVE_SLOT_DURATION_MS: Int = 95
        private const val FALLBACK_SYNC_DELAY_MS: Double = 120.0
        private const val BRIGHTNESS_HOLD_MS: Double = 240.0
        private const val BRIGHTNESS_SYNC_WAIT_MS: Long = 3_000L
        private const val BRIGHTNESS_PREAMBLE_GUARD_MS: Double = 600.0
    }
}
