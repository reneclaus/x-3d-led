package com.x3dled.core.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanPhase
import com.x3dled.core.model.ScanSession
import com.x3dled.core.model.Vec3
import com.x3dled.core.model.WledEvent
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Decoded 2D observation of LED [ledIndex] in frame [frameIndex] at sub-pixel `(u, v)`.
 */
data class LedObservation(
    val ledIndex: Int,
    val frameIndex: Int,
    val u: Double,
    val v: Double,
    val weight: Double = 1.0
)

/**
 * Tracks detected LED blobs across short 16-slot group cycles using 1D epipolar / depth-parameterized
 * 3D ray hypotheses, preventing front/back crossing LEDs from hijacking tracks across OFF slots.
 */
object ShortWindowTracker {
    data class SlotFrame(
        val frameMeta: ScanFrameMeta,
        val cycleIndex: Int,
        val groupIndex: Int,
        val slotInCycle: Int,
        val isInterior: Boolean,
        val offsetFromCenterMs: Double = 0.0
    )

    private class CachedFrameProj(
        val frameIndex: Int,
        val slotInCycle: Int,
        val img: GrayscaleFrame,
        val blobs: List<DetectedBlob>,
        val ox: Double,
        val oy: Double,
        val oz: Double,
        val c00: Double,
        val c01: Double,
        val c02: Double,
        val c10: Double,
        val c11: Double,
        val c12: Double,
        val c20: Double,
        val c21: Double,
        val c22: Double,
        val hasBlankWarp: Boolean,
        val wr00: Double,
        val wr01: Double,
        val wr02: Double,
        val wr10: Double,
        val wr11: Double,
        val wr12: Double,
        val wr20: Double,
        val wr21: Double,
        val wr22: Double,
        val wtx: Double,
        val wty: Double,
        val wtz: Double
    ) {
        val blobsU = DoubleArray(blobs.size) { blobs[it].u }
        val blobsV = DoubleArray(blobs.size) { blobs[it].v }

        /** Uniform-grid (CSR) index of [blobs]; items within a cell stay in ascending order. */
        private val gridCols = maxOf(1, ceil(img.width / GRID_CELL_PX).toInt())
        private val gridRows = maxOf(1, ceil(img.height / GRID_CELL_PX).toInt())
        private val cellStart = IntArray(gridCols * gridRows + 1)
        private val cellItems = IntArray(blobs.size)

        /** Memoized `(peak, background)` samples at each blob centroid (NaN = not yet sampled). */
        val blobPeak = DoubleArray(blobs.size) { Double.NaN }
        val blobBg = DoubleArray(blobs.size) { Double.NaN }

        /** Lazily computed world-space unit viewing rays through each blob (for epipolar pairing). */
        private var dirX: DoubleArray? = null
        private var dirY: DoubleArray? = null
        private var dirZ: DoubleArray? = null

        init {
            if (blobs.isNotEmpty()) {
                val cellOfBlob = IntArray(blobs.size)
                for (k in blobs.indices) {
                    val c = cellRow(blobsV[k]) * gridCols + cellCol(blobsU[k])
                    cellOfBlob[k] = c
                    cellStart[c + 1]++
                }
                for (c in 0 until gridCols * gridRows) cellStart[c + 1] += cellStart[c]
                val fill = cellStart.copyOf(gridCols * gridRows)
                for (k in blobs.indices) {
                    cellItems[fill[cellOfBlob[k]]++] = k
                }
            }
        }

        private fun cellCol(u: Double): Int {
            val c = floor(u * INV_GRID_CELL_PX)
            return if (c.isNaN() || c <= 0.0) 0 else if (c >= gridCols - 1.0) gridCols - 1 else c.toInt()
        }

        private fun cellRow(v: Double): Int {
            val c = floor(v * INV_GRID_CELL_PX)
            return if (c.isNaN() || c <= 0.0) 0 else if (c >= gridRows - 1.0) gridRows - 1 else c.toInt()
        }

        /**
         * Nearest blob within [maxDistPx] (inclusive), with ties resolved to the highest index —
         * exactly matching the original linear scan `if (d2 <= bestD2)` in ascending order.
         */
        fun findNearestBlobIdx(u: Double, v: Double, maxDistPx: Double): Int {
            if (blobs.isEmpty() || u.isNaN() || v.isNaN()) return -1
            // +1 px margin keeps the cell range conservative under floating-point rounding.
            val reach = maxDistPx + 1.0
            val c0 = cellCol(u - reach)
            val c1 = cellCol(u + reach)
            val r0 = cellRow(v - reach)
            val r1 = cellRow(v + reach)
            var bestIdx = -1
            var bestD2 = maxDistPx * maxDistPx
            for (row in r0..r1) {
                val rowBase = row * gridCols
                for (col in c0..c1) {
                    val cell = rowBase + col
                    for (p in cellStart[cell] until cellStart[cell + 1]) {
                        val k = cellItems[p]
                        val du = blobsU[k] - u
                        val dv = blobsV[k] - v
                        val d2 = du * du + dv * dv
                        if (d2 < bestD2 || (d2 == bestD2 && k > bestIdx)) {
                            bestD2 = d2
                            bestIdx = k
                        }
                    }
                }
            }
            return bestIdx
        }

        fun blobDirX(): DoubleArray = dirX!!

        fun blobDirY(): DoubleArray = dirY!!

        fun blobDirZ(): DoubleArray = dirZ!!

        /** Computes (once) the normalized world ray direction for every blob. */
        fun ensureBlobDirs(intrinsics: CameraIntrinsics) {
            if (dirX != null) return
            val n = blobs.size
            val xs = DoubleArray(n)
            val ys = DoubleArray(n)
            val zs = DoubleArray(n)
            for (k in 0 until n) {
                val nx = (blobsU[k] - intrinsics.cx) / intrinsics.fx
                val ny = (blobsV[k] - intrinsics.cy) / intrinsics.fy
                val inv = 1.0 / sqrt(nx * nx + ny * ny + 1.0)
                val dcx = nx * inv
                val dcy = ny * inv
                val dcz = inv
                // Same arithmetic as Vec3(...).normalized()
                val x = c00 * dcx + c01 * dcy + c02 * dcz
                val y = c10 * dcx + c11 * dcy + c12 * dcz
                val z = c20 * dcx + c21 * dcy + c22 * dcz
                val len = sqrt(x * x + y * y + z * z)
                if (len > 1e-12) {
                    xs[k] = x / len
                    ys[k] = y / len
                    zs[k] = z / len
                }
            }
            dirX = xs
            dirY = ys
            dirZ = zs
        }
    }

    private class EvalScratch(val codeLength: Int, maxFrames: Int) {
        val sampleCacheIdx = IntArray(maxFrames)
        val samplePredU = DoubleArray(maxFrames)
        val samplePredV = DoubleArray(maxFrames)
        val sampleBlobIdx = IntArray(maxFrames)
        val sampleSig = DoubleArray(maxFrames)
        val slotCounts = IntArray(codeLength)
        val slotVals = DoubleArray(codeLength * MAX_SAMPLES_PER_SLOT)
        val slotSignals = DoubleArray(codeLength)
        val codeVals = DoubleArray(13)
        val allRefs = DoubleArray(14)
    }

    private data class CandidateDecode(
        val ledIndex: Int,
        val hammingDist: Int,
        val erasureCount: Int,
        val matchedOnCount: Int,
        val matchedDistinctOnSlots: Int,
        val matchedSlotRatio: Double,
        val unexpectedOffSlots: Int,
        val contrastScore: Double,
        val observations: List<LedObservation>,
        val claimedEndKeys: Set<Pair<Int, Int>>,
        /** RMS px of the track against its own ray intersection (0 when not measured). */
        val selfResidualPx: Double = 0.0
    )

    data class CycleData(
        val cycleIndex: Int,
        val groupIndex: Int,
        val orderedFrames: List<SlotFrame>,
        val blobsByFrame: Map<Int, List<DetectedBlob>>,
        val blankFrame: ScanFrameMeta?,
        val cycleLeds: IntArray? = null
    )

    data class ExtractionResult(
        val observations: List<LedObservation>,
        val cycles: List<CycleData>,
        /** Self-residual limit the pilot chose for this session (null when the pilot is off). */
        val selfResidualLimitPx: Double? = null
    )

    fun extractObservations(
        session: ScanSession,
        syncDelayMs: Double,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        approxTreeDepthMeters: Double = 2.15,
        fastLiveMode: Boolean = false,
        blobExtractor: FrameBlobExtractor? = null,
        tuning: DecoderTuning = DecoderTuning.DEFAULT,
        parallelism: Int = 1
    ): List<LedObservation> = extractWithCache(
        session = session,
        syncDelayMs = syncDelayMs,
        frameLoader = frameLoader,
        approxTreeDepthMeters = approxTreeDepthMeters,
        fastLiveMode = fastLiveMode,
        blobExtractor = blobExtractor,
        tuning = tuning,
        parallelism = parallelism
    ).observations

    /**
     * Default worker count for decoding independent cycles concurrently. Capped because every
     * in-flight cycle holds its decoded frames (~45 images) in memory.
     */
    fun defaultParallelism(): Int =
        (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)

    /**
     * Detects blobs and decodes every cycle in [session]. Cycles are independent, so with
     * [parallelism] > 1 they are decoded concurrently; results are always merged in the same
     * cycle order as a sequential run, so output is identical regardless of [parallelism].
     * [frameLoader] and [blobExtractor] must be thread-safe when [parallelism] > 1.
     */
    fun extractWithCache(
        session: ScanSession,
        syncDelayMs: Double,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        approxTreeDepthMeters: Double = 2.15,
        onCycleProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        fastLiveMode: Boolean = false,
        blobExtractor: FrameBlobExtractor? = null,
        tuning: DecoderTuning = DecoderTuning.DEFAULT,
        parallelism: Int = 1
    ): ExtractionResult {
        val encodingEvents =
            session.wledEvents
                .filter { it.phase == ScanPhase.ENCODING }
                .sortedBy { it.sentTimestampMs }
        if (encodingEvents.isEmpty() || session.frames.isEmpty()) {
            return ExtractionResult(emptyList(), emptyList())
        }

        val slotDurationMs = session.codec.slotDurationMs.toDouble()
        val guardBandMs = min(32.0, slotDurationMs * 0.27)

        val slotFrames = ArrayList<SlotFrame>(session.frames.size)
        for (frameMeta in session.frames) {
            if (!frameMeta.trackingValid) continue
            val tLed = frameMeta.timestampMs - syncDelayMs
            val evIdx = findEventIndex(tLed, encodingEvents) ?: continue
            val ev = encodingEvents[evIdx]
            val offsetInSlot = tLed - ev.sentTimestampMs
            if (offsetInSlot < 6.0 || offsetInSlot > slotDurationMs - 6.0) continue
            val isInterior = offsetInSlot in guardBandMs..(slotDurationMs - guardBandMs)
            slotFrames.add(
                SlotFrame(
                    frameMeta = frameMeta,
                    cycleIndex = ev.cycleIndex,
                    groupIndex = ev.groupIndex,
                    slotInCycle = ev.slotIndex,
                    isInterior = isInterior,
                    offsetFromCenterMs = abs(offsetInSlot - slotDurationMs * 0.5)
                )
            )
        }

        val byCycle = slotFrames.groupBy { it.cycleIndex }.entries.toList()
        val totalCycles = byCycle.size
        val nPixels = session.intrinsics.width * session.intrinsics.height

        // Self-residual pilot (DECISIONS.md 6.20): decode a few evenly spaced cycles without the
        // gate and scale the limit from a low quantile of the candidates' self-residuals, which
        // tracks the residual of correct tracks (pose noise) rather than a fixed pixel value.
        var selfResidualLimit: Double? = null
        val cycleTuning =
            if (!fastLiveMode && tuning.bestTrackPerLed && tuning.relativeSelfResidualGate > 0.0 &&
                totalCycles > 0
            ) {
                val pilotTuning =
                    tuning.copy(
                        maxTrackSelfResidualPx = Double.POSITIVE_INFINITY,
                        relativeSelfResidualGate = 0.0
                    )
                val nPilot = minOf(tuning.selfResidualPilotCycles, totalCycles).coerceAtLeast(1)
                val residuals = ArrayList<Double>()
                val pilotScratch = if (blobExtractor == null) CpuScratch(nPixels) else null
                for (k in 0 until nPilot) {
                    val entry = byCycle[((k + 0.5) * totalCycles / nPilot).toInt()]
                    processCycle(
                        cycleIdx = entry.key,
                        cycleFrames = entry.value,
                        session = session,
                        frameLoader = frameLoader,
                        approxTreeDepthMeters = approxTreeDepthMeters,
                        fastLiveMode = false,
                        blobExtractor = blobExtractor,
                        tuning = pilotTuning,
                        scratch = pilotScratch,
                        residualSink = residuals
                    )
                }
                if (residuals.size >= 20) {
                    residuals.sort()
                    val limit =
                        maxOf(
                            tuning.selfResidualGateFloorPx,
                            tuning.relativeSelfResidualGate *
                                residuals[
                                    (tuning.selfResidualPilotQuantile * (residuals.size - 1))
                                        .toInt()
                                ]
                        )
                    selfResidualLimit = limit
                    tuning.copy(maxTrackSelfResidualPx = minOf(tuning.maxTrackSelfResidualPx, limit))
                } else {
                    tuning
                }
            } else {
                tuning
            }
        val progressLock = Any()
        var completedCycles = 0
        val reportDone = {
            synchronized(progressLock) {
                completedCycles++
                onCycleProgress(completedCycles, totalCycles)
            }
        }

        fun runCycle(
            entry: Map.Entry<Int, List<SlotFrame>>,
            scratch: CpuScratch?
        ): Pair<CycleData, List<LedObservation>> =
            processCycle(
                cycleIdx = entry.key,
                cycleFrames = entry.value,
                session = session,
                frameLoader = frameLoader,
                approxTreeDepthMeters = approxTreeDepthMeters,
                fastLiveMode = fastLiveMode,
                blobExtractor = blobExtractor,
                tuning = cycleTuning,
                scratch = scratch
            )

        val workers = parallelism.coerceAtMost(totalCycles)
        val results: List<Pair<CycleData, List<LedObservation>>> =
            if (workers <= 1) {
                val scratch = if (blobExtractor == null) CpuScratch(nPixels) else null
                byCycle.map { entry -> runCycle(entry, scratch).also { reportDone() } }
            } else {
                val scratchPool = ThreadLocal<CpuScratch?>()
                val pool =
                    Executors.newFixedThreadPool(workers) { r ->
                        Thread(r, "ShortWindowTracker-decode").apply { isDaemon = true }
                    }
                try {
                    val futures: List<Future<Pair<CycleData, List<LedObservation>>>> =
                        byCycle.map { entry ->
                            pool.submit<Pair<CycleData, List<LedObservation>>> {
                                val scratch =
                                    if (blobExtractor == null) {
                                        scratchPool.get()
                                            ?: CpuScratch(nPixels).also { scratchPool.set(it) }
                                    } else {
                                        null
                                    }
                                runCycle(entry, scratch).also { reportDone() }
                            }
                        }
                    futures.map { f ->
                        try {
                            f.get()
                        } catch (e: ExecutionException) {
                            throw e.cause ?: e
                        }
                    }
                } finally {
                    pool.shutdownNow()
                }
            }

        val allObservations = ArrayList<LedObservation>()
        val cycles = ArrayList<CycleData>(totalCycles)
        for ((cycleData, obs) in results) {
            cycles.add(cycleData)
            allObservations.addAll(obs)
        }
        return ExtractionResult(allObservations, cycles, selfResidualLimit)
    }

    private class CpuScratch(nPixels: Int) {
        val bg = FloatArray(nPixels)
        val fg = FloatArray(nPixels)
        val smooth = FloatArray(nPixels)
    }

    private fun processCycle(
        cycleIdx: Int,
        cycleFrames: List<SlotFrame>,
        session: ScanSession,
        frameLoader: (ScanFrameMeta) -> GrayscaleFrame?,
        approxTreeDepthMeters: Double,
        fastLiveMode: Boolean,
        blobExtractor: FrameBlobExtractor?,
        tuning: DecoderTuning,
        scratch: CpuScratch?,
        residualSink: MutableList<Double>? = null
    ): Pair<CycleData, List<LedObservation>> {
        val groupCount = session.codec.groupCount
        val codeLength = session.codec.codeLength
        val groupIdx = cycleFrames.first().groupIndex
        val cycleLeds = session.cycleLedMap[cycleIdx]?.takeIf { it.isNotEmpty() }?.toIntArray()
        val framesBySlot = cycleFrames.groupBy { it.slotInCycle }

        val selectedBySlot = HashMap<Int, List<SlotFrame>>()
        for ((slot, list) in framesBySlot) {
            val interior = list.filter { it.isInterior }
            val pool = interior.ifEmpty { list }
            selectedBySlot[slot] =
                if (fastLiveMode) {
                    listOfNotNull(pool.minByOrNull { it.offsetFromCenterMs })
                } else {
                    pool
                }
        }

        val blankSlotFrame = selectedBySlot[0]?.firstOrNull()
        val blankImage = blankSlotFrame?.let { frameLoader(it.frameMeta) }

        val loadedImages = HashMap<Int, GrayscaleFrame>()
        val blobsByFrame = HashMap<Int, List<DetectedBlob>>()
        val orderedFrames =
            selectedBySlot.entries
                .sortedBy { it.key }
                .flatMap { it.value }
                .sortedBy { it.frameMeta.timestampMs }

        for (sf in orderedFrames) {
            val img = frameLoader(sf.frameMeta) ?: continue
            loadedImages[sf.frameMeta.frameIndex] = img
            if (sf.slotInCycle != 0) {
                blobsByFrame[sf.frameMeta.frameIndex] =
                    if (blobExtractor != null) {
                        blobExtractor.detect(
                            frame = img,
                            pose = sf.frameMeta.pose,
                            blankFrame = blankImage,
                            blankPose = blankSlotFrame?.frameMeta?.pose,
                            intrinsics = session.intrinsics,
                            depthMeters = approxTreeDepthMeters,
                            minPeakAboveBg = 20.0,
                            maxBlobs = 280
                        )
                    } else {
                        val warpedBg =
                            if (blankImage != null && blankSlotFrame != null) {
                                warpBackground(
                                    blankImage = blankImage,
                                    blankPose = blankSlotFrame.frameMeta.pose,
                                    targetPose = sf.frameMeta.pose,
                                    intrinsics = session.intrinsics,
                                    depthMeters = approxTreeDepthMeters,
                                    currImage = img,
                                    outBuf = scratch?.bg
                                )
                            } else {
                                null
                            }
                        BlobDetector.detect(
                            frame = img,
                            background = warpedBg,
                            minPeakAboveBg = 20.0,
                            fgBuf = scratch?.fg,
                            smoothBuf = scratch?.smooth
                        )
                    }
            }
        }

        val cycleData =
            CycleData(
                cycleIndex = cycleIdx,
                groupIndex = groupIdx,
                orderedFrames = orderedFrames,
                blobsByFrame = blobsByFrame,
                blankFrame = blankSlotFrame?.frameMeta,
                cycleLeds = cycleLeds
            )

        val cycleObs =
            decodeCycle(
                orderedFrames = orderedFrames,
                loadedImages = loadedImages,
                blobsByFrame = blobsByFrame,
                blankFrame = blankSlotFrame?.frameMeta,
                blankImage = blankImage,
                intrinsics = session.intrinsics,
                ledCount = session.ledCount,
                groupIndex = groupIdx,
                groupCount = groupCount,
                codeLength = codeLength,
                approxDepthMeters = approxTreeDepthMeters,
                fastLiveMode = fastLiveMode,
                cycleLeds = cycleLeds,
                tuning = tuning,
                residualSink = residualSink
            )
        return cycleData to cycleObs
    }

    private fun decodeCycle(
        orderedFrames: List<SlotFrame>,
        loadedImages: Map<Int, GrayscaleFrame>,
        blobsByFrame: Map<Int, List<DetectedBlob>>,
        blankFrame: ScanFrameMeta?,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        fastLiveMode: Boolean = false,
        cycleLeds: IntArray? = null,
        tuning: DecoderTuning,
        residualSink: MutableList<Double>? = null
    ): List<LedObservation> {
        val decodedObs = ArrayList<LedObservation>()
        val usedSamples = HashSet<Pair<Int, Int>>() // (ledIndex, frameIndex)
        val claimedEndKeys = HashSet<Pair<Int, Int>>()
        // Live guidance decodes are not covered by the sim retune; keep them first-come.
        val resolve = tuning.bestTrackPerLed && !fastLiveMode
        val pending = ArrayList<CandidateDecode>()

        val minDepth = (approxDepthMeters - 0.95).coerceIn(0.8, 1.35)
        val maxDepth = (approxDepthMeters + 1.25).coerceAtMost(5.0)
        val depthCount =
            if (fastLiveMode) tuning.fallbackDepthCountLive else tuning.fallbackDepthCountFull
        val fallbackDepths =
            DoubleArray(depthCount) { i ->
                minDepth + i * (maxDepth - minDepth) / (depthCount - 1).toDouble()
            }

        val startCandidates =
            listOfNotNull(
                orderedFrames.firstOrNull { it.slotInCycle == 1 },
                orderedFrames.firstOrNull { it.slotInCycle == 2 },
                orderedFrames.firstOrNull { it.slotInCycle == 3 }
            ).distinctBy { it.frameMeta.frameIndex }
        val endCandidates =
            listOfNotNull(
                orderedFrames.lastOrNull { it.slotInCycle == 15 },
                orderedFrames.lastOrNull { it.slotInCycle == 14 },
                orderedFrames.lastOrNull { it.slotInCycle == 13 }
            ).distinctBy { it.frameMeta.frameIndex }
        val anchorTake = if (fastLiveMode) 1 else 2

        val hasBlankPose = blankFrame != null && blankImage != null
        val rBlank = blankFrame?.pose?.orientation()?.toRotationMatrix()
        val blankPos = blankFrame?.pose?.position()
        val cachedOrderedList = ArrayList<CachedFrameProj>(orderedFrames.size)
        val cacheByFrameIndex = HashMap<Int, CachedFrameProj>(orderedFrames.size)
        for (sf in orderedFrames) {
            val fIdx = sf.frameMeta.frameIndex
            val img = loadedImages[fIdx] ?: continue
            val pose = sf.frameMeta.pose
            val rC2W = pose.orientation().toRotationMatrix()
            val pos = pose.position()
            var wr00 = 0.0
            var wr01 = 0.0
            var wr02 = 0.0
            var wr10 = 0.0
            var wr11 = 0.0
            var wr12 = 0.0
            var wr20 = 0.0
            var wr21 = 0.0
            var wr22 = 0.0
            var wtx = 0.0
            var wty = 0.0
            var wtz = 0.0
            if (hasBlankPose && rBlank != null && blankPos != null) {
                wr00 = rBlank[0] * rC2W[0] + rBlank[3] * rC2W[3] + rBlank[6] * rC2W[6]
                wr01 = rBlank[0] * rC2W[1] + rBlank[3] * rC2W[4] + rBlank[6] * rC2W[7]
                wr02 = rBlank[0] * rC2W[2] + rBlank[3] * rC2W[5] + rBlank[6] * rC2W[8]
                wr10 = rBlank[1] * rC2W[0] + rBlank[4] * rC2W[3] + rBlank[7] * rC2W[6]
                wr11 = rBlank[1] * rC2W[1] + rBlank[4] * rC2W[4] + rBlank[7] * rC2W[7]
                wr12 = rBlank[1] * rC2W[2] + rBlank[4] * rC2W[5] + rBlank[7] * rC2W[8]
                wr20 = rBlank[2] * rC2W[0] + rBlank[5] * rC2W[3] + rBlank[8] * rC2W[6]
                wr21 = rBlank[2] * rC2W[1] + rBlank[5] * rC2W[4] + rBlank[8] * rC2W[7]
                wr22 = rBlank[2] * rC2W[2] + rBlank[5] * rC2W[5] + rBlank[8] * rC2W[8]
                val dtX = pos.x - blankPos.x
                val dtY = pos.y - blankPos.y
                val dtZ = pos.z - blankPos.z
                wtx = rBlank[0] * dtX + rBlank[3] * dtY + rBlank[6] * dtZ
                wty = rBlank[1] * dtX + rBlank[4] * dtY + rBlank[7] * dtZ
                wtz = rBlank[2] * dtX + rBlank[5] * dtY + rBlank[8] * dtZ
            }
            val cp =
                CachedFrameProj(
                    frameIndex = fIdx,
                    slotInCycle = sf.slotInCycle,
                    img = img,
                    blobs = blobsByFrame[fIdx].orEmpty(),
                    ox = pos.x,
                    oy = pos.y,
                    oz = pos.z,
                    c00 = rC2W[0],
                    c01 = rC2W[1],
                    c02 = rC2W[2],
                    c10 = rC2W[3],
                    c11 = rC2W[4],
                    c12 = rC2W[5],
                    c20 = rC2W[6],
                    c21 = rC2W[7],
                    c22 = rC2W[8],
                    hasBlankWarp = hasBlankPose,
                    wr00 = wr00,
                    wr01 = wr01,
                    wr02 = wr02,
                    wr10 = wr10,
                    wr11 = wr11,
                    wr12 = wr12,
                    wr20 = wr20,
                    wr21 = wr21,
                    wr22 = wr22,
                    wtx = wtx,
                    wty = wty,
                    wtz = wtz
                )
            cachedOrderedList.add(cp)
            cacheByFrameIndex[fIdx] = cp
        }
        if (cachedOrderedList.isEmpty()) return emptyList()
        val cachedFrames = cachedOrderedList.toTypedArray()
        val scratch = EvalScratch(codeLength = codeLength, maxFrames = cachedFrames.size)

        // Pass 1: Seed from start anchor frames and pair epipolarly with end anchor candidates
        for (startFrame in startCandidates.take(anchorTake)) {
            val startBlobs = blobsByFrame[startFrame.frameMeta.frameIndex].orEmpty()
            for (seedBlob in startBlobs) {
                if (isAlreadyClaimed(
                        startFrame.frameMeta.frameIndex,
                        seedBlob,
                        claimedEndKeys
                    )
                ) {
                    continue
                }
                val cand =
                    solveSeedBlob(
                        seedFrame = startFrame,
                        seedBlob = seedBlob,
                        partnerFrames = endCandidates,
                        fallbackDepths = fallbackDepths,
                        minDepth = minDepth,
                        maxDepth = maxDepth,
                        cachedFrames = cachedFrames,
                        cacheByFrameIndex = cacheByFrameIndex,
                        scratch = scratch,
                        blobsByFrame = blobsByFrame,
                        blankImage = blankImage,
                        intrinsics = intrinsics,
                        ledCount = ledCount,
                        groupIndex = groupIndex,
                        groupCount = groupCount,
                        codeLength = codeLength,
                        approxDepthMeters = approxDepthMeters,
                        fastLiveMode = fastLiveMode,
                        cycleLeds = cycleLeds,
                        tuning = tuning
                    )
                if (cand != null) {
                    if (resolve) pending.add(cand)
                    for (obs in cand.observations) {
                        if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                            if (!resolve) decodedObs.add(obs)
                            if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                            }
                        }
                    }
                    if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                        claimedEndKeys.addAll(cand.claimedEndKeys)
                    }
                }
            }
        }

        // Pass 2: Seed from unclaimed end anchor blobs (recovers LEDs occluded at start)
        for (endFrame in endCandidates.take(anchorTake)) {
            val endBlobs = blobsByFrame[endFrame.frameMeta.frameIndex].orEmpty()
            for (endBlob in endBlobs) {
                if (isAlreadyClaimed(
                        endFrame.frameMeta.frameIndex,
                        endBlob,
                        claimedEndKeys
                    )
                ) {
                    continue
                }
                val cand =
                    solveSeedBlob(
                        seedFrame = endFrame,
                        seedBlob = endBlob,
                        partnerFrames = startCandidates,
                        fallbackDepths = fallbackDepths,
                        minDepth = minDepth,
                        maxDepth = maxDepth,
                        cachedFrames = cachedFrames,
                        cacheByFrameIndex = cacheByFrameIndex,
                        scratch = scratch,
                        blobsByFrame = blobsByFrame,
                        blankImage = blankImage,
                        intrinsics = intrinsics,
                        ledCount = ledCount,
                        groupIndex = groupIndex,
                        groupCount = groupCount,
                        codeLength = codeLength,
                        approxDepthMeters = approxDepthMeters,
                        fastLiveMode = fastLiveMode,
                        cycleLeds = cycleLeds,
                        tuning = tuning
                    )
                if (cand != null) {
                    if (resolve) pending.add(cand)
                    for (obs in cand.observations) {
                        if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                            if (!resolve) decodedObs.add(obs)
                            if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                            }
                        }
                    }
                }
            }
        }

        // Pass 3: Seed from mid-cycle slots (5, 7, 8, 10) for LEDs occluded at both start and end
        if (!fastLiveMode) {
            val midCandidates =
                listOfNotNull(
                    orderedFrames.firstOrNull { it.slotInCycle == 5 },
                    orderedFrames.firstOrNull { it.slotInCycle == 7 },
                    orderedFrames.firstOrNull { it.slotInCycle == 8 },
                    orderedFrames.firstOrNull { it.slotInCycle == 10 }
                ).distinctBy { it.frameMeta.frameIndex }
            val allAnchors =
                (startCandidates + endCandidates + midCandidates)
                    .distinctBy { it.frameMeta.frameIndex }
            for (midFrame in midCandidates) {
                val midBlobs = blobsByFrame[midFrame.frameMeta.frameIndex].orEmpty()
                for (midBlob in midBlobs) {
                    if (isAlreadyClaimed(
                            midFrame.frameMeta.frameIndex,
                            midBlob,
                            claimedEndKeys
                        )
                    ) {
                        continue
                    }
                    val cand =
                        solveSeedBlob(
                            seedFrame = midFrame,
                            seedBlob = midBlob,
                            partnerFrames = allAnchors,
                            fallbackDepths = fallbackDepths,
                            minDepth = minDepth,
                            maxDepth = maxDepth,
                            cachedFrames = cachedFrames,
                            cacheByFrameIndex = cacheByFrameIndex,
                            scratch = scratch,
                            blobsByFrame = blobsByFrame,
                            blankImage = blankImage,
                            intrinsics = intrinsics,
                            ledCount = ledCount,
                            groupIndex = groupIndex,
                            groupCount = groupCount,
                            codeLength = codeLength,
                            approxDepthMeters = approxDepthMeters,
                            minSlotDelta = 4,
                            cycleLeds = cycleLeds,
                            tuning = tuning
                        )
                    if (cand != null) {
                        if (resolve) pending.add(cand)
                        for (obs in cand.observations) {
                            if (usedSamples.add(obs.ledIndex to obs.frameIndex)) {
                                if (!resolve) decodedObs.add(obs)
                                if (cand.hammingDist == 0 && cand.erasureCount == 0) {
                                    claimedEndKeys.add(obs.frameIndex to packCoord(obs.u, obs.v))
                                }
                            }
                        }
                    }
                }
            }
        }

        if (residualSink != null) {
            synchronized(residualSink) { for (c in pending) residualSink.add(c.selfResidualPx) }
        }
        return if (resolve) resolveClaims(pending, tuning) else decodedObs
    }

    /**
     * Global per-cycle claim resolution ([DecoderTuning.bestTrackPerLed]): rank every candidate,
     * keep the best track per LED and optionally make blobs exclusive to the best-ranked LED.
     */
    private fun resolveClaims(
        pending: List<CandidateDecode>,
        tuning: DecoderTuning
    ): List<LedObservation> {
        if (pending.isEmpty()) return emptyList()
        val order =
            pending.indices.sortedWith { a, b ->
                val r = compareCandidateRank(pending[a], pending[b])
                if (r != 0) r else a.compareTo(b)
            }
        val takenLeds = HashSet<Int>()
        val takenBlobs = HashSet<Long>()
        val kept = ArrayList<LedObservation>()
        val accepted = ArrayList<Pair<Int, List<LedObservation>>>()
        for (i in order) {
            val cand = pending[i]
            if (cand.ledIndex in takenLeds) continue
            val obs =
                if (tuning.exclusiveBlobs) {
                    cand.observations.filter { o ->
                        (o.frameIndex.toLong() shl 32 or
                            (packCoord(o.u, o.v).toLong() and 0xFFFFFFFFL)) !in takenBlobs
                    }
                } else {
                    cand.observations
                }
            if (obs.size < 4) continue
            if (obs.size < tuning.exclusiveMinKeepRatio * cand.observations.size) continue
            takenLeds.add(cand.ledIndex)
            if (tuning.exclusiveBlobs) {
                for (o in obs) {
                    takenBlobs.add(
                        o.frameIndex.toLong() shl 32 or (packCoord(o.u, o.v).toLong() and 0xFFFFFFFFL)
                    )
                }
            }
            accepted.add(i to obs)
        }
        accepted.sortBy { it.first }
        for ((_, obs) in accepted) kept.addAll(obs)
        return kept
    }

    /** Negative when [a] ranks better than [b]. */
    private fun compareCandidateRank(a: CandidateDecode, b: CandidateDecode): Int {
        if (a.hammingDist != b.hammingDist) return a.hammingDist.compareTo(b.hammingDist)
        if (a.erasureCount != b.erasureCount) return a.erasureCount.compareTo(b.erasureCount)
        if (a.matchedDistinctOnSlots != b.matchedDistinctOnSlots) {
            return b.matchedDistinctOnSlots.compareTo(a.matchedDistinctOnSlots)
        }
        if (a.unexpectedOffSlots != b.unexpectedOffSlots) {
            return a.unexpectedOffSlots.compareTo(b.unexpectedOffSlots)
        }
        if (a.matchedSlotRatio != b.matchedSlotRatio) {
            return b.matchedSlotRatio.compareTo(a.matchedSlotRatio)
        }
        return b.contrastScore.compareTo(a.contrastScore)
    }

    private fun packCoord(u: Double, v: Double): Int =
        (((u + 0.5).toInt() shl 16) or ((v + 0.5).toInt() and 0xFFFF))

    private fun isAlreadyClaimed(
        frameIndex: Int,
        blob: DetectedBlob,
        claimed: Set<Pair<Int, Int>>
    ): Boolean = (frameIndex to packCoord(blob.u, blob.v)) in claimed

    private fun solveSeedBlob(
        seedFrame: SlotFrame,
        seedBlob: DetectedBlob,
        partnerFrames: List<SlotFrame>,
        fallbackDepths: DoubleArray,
        minDepth: Double,
        maxDepth: Double,
        cachedFrames: Array<CachedFrameProj>,
        cacheByFrameIndex: Map<Int, CachedFrameProj>,
        scratch: EvalScratch,
        blobsByFrame: Map<Int, List<DetectedBlob>>,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        minSlotDelta: Int = 6,
        fastLiveMode: Boolean = false,
        cycleLeds: IntArray? = null,
        tuning: DecoderTuning
    ): CandidateDecode? {
        val seedRay = seedFrame.frameMeta.pose.backProjectRay(seedBlob.u, seedBlob.v, intrinsics)
        val seedCache = cacheByFrameIndex[seedFrame.frameMeta.frameIndex]
        val hypotheses = ArrayList<Vec3>()
        val o1x = seedRay.origin.x
        val o1y = seedRay.origin.y
        val o1z = seedRay.origin.z
        val d1x = seedRay.direction.x
        val d1y = seedRay.direction.y
        val d1z = seedRay.direction.z
        val reprojPx = tuning.epipolarReprojPx

        // 1. Epipolar pairing across candidate partner anchor frames.
        //    Allocation-free scalar form of closestMidpoint + reprojection checks; arithmetic is
        //    kept operation-for-operation identical to the Vec3 version.
        for (partnerFrame in partnerFrames) {
            if (abs(partnerFrame.slotInCycle - seedFrame.slotInCycle) < minSlotDelta) continue
            val partnerPose = partnerFrame.frameMeta.pose
            val pCache = cacheByFrameIndex[partnerFrame.frameMeta.frameIndex]
            val partnerBlobs = blobsByFrame[partnerFrame.frameMeta.frameIndex].orEmpty()
            if (partnerBlobs.isEmpty()) {
                if (hypotheses.size >= tuning.maxEpipolarHypotheses) break
                continue
            }
            if (pCache == null) {
                // Partner image missing from cache (cannot normally happen: blobs imply a loaded
                // image). Keep the original object-based path for exactness.
                for (pb in partnerBlobs) {
                    val pDir = partnerPose.backProjectRay(pb.u, pb.v, intrinsics).direction
                    val mid =
                        closestMidpoint(
                            seedRay.origin,
                            seedRay.direction,
                            Vec3(partnerPose.tx, partnerPose.ty, partnerPose.tz),
                            pDir,
                            minDepth,
                            maxDepth
                        ) ?: continue
                    val sp = seedFrame.frameMeta.pose.projectWorldPoint(mid, intrinsics) ?: continue
                    val pp = partnerPose.projectWorldPoint(mid, intrinsics) ?: continue
                    if (withinRadius(sp.u - seedBlob.u, sp.v - seedBlob.v, reprojPx) &&
                        withinRadius(pp.u - pb.u, pp.v - pb.v, reprojPx)
                    ) {
                        hypotheses.add(mid)
                    }
                }
                if (hypotheses.size >= tuning.maxEpipolarHypotheses) break
                continue
            }

            pCache.ensureBlobDirs(intrinsics)
            val dxs = pCache.blobDirX()
            val dys = pCache.blobDirY()
            val dzs = pCache.blobDirZ()
            val o2x = pCache.ox
            val o2y = pCache.oy
            val o2z = pCache.oz
            val w0x = o1x - o2x
            val w0y = o1y - o2y
            val w0z = o1z - o2z
            val d = d1x * w0x + d1y * w0y + d1z * w0z
            for (k in partnerBlobs.indices) {
                val d2x = dxs[k]
                val d2y = dys[k]
                val d2z = dzs[k]
                // closestMidpoint(o1, d1, o2, d2, minDepth, maxDepth)
                val b = d1x * d2x + d1y * d2y + d1z * d2z
                val denom = 1.0 - b * b
                if (abs(denom) < 1e-6) continue
                val e = d2x * w0x + d2y * w0y + d2z * w0z
                val s = (b * e - d) / denom
                val t = (e - b * d) / denom
                if (s < minDepth || s > maxDepth || t < minDepth || t > maxDepth) continue
                val p1x = o1x + d1x * s
                val p1y = o1y + d1y * s
                val p1z = o1z + d1z * s
                val p2x = o2x + d2x * t
                val p2y = o2y + d2y * t
                val p2z = o2z + d2z * t
                val gx = p1x - p2x
                val gy = p1y - p2y
                val gz = p1z - p2z
                if (sqrt(gx * gx + gy * gy + gz * gz) > 0.14) continue
                val mx = (p1x + p2x) * 0.5
                val my = (p1y + p2y) * 0.5
                val mz = (p1z + p2z) * 0.5

                val sProjU: Double
                val sProjV: Double
                if (seedCache != null) {
                    val dx = mx - seedCache.ox
                    val dy = my - seedCache.oy
                    val dz = mz - seedCache.oz
                    val zc = seedCache.c02 * dx + seedCache.c12 * dy + seedCache.c22 * dz
                    if (zc <= 1e-6) continue
                    val xc = seedCache.c00 * dx + seedCache.c10 * dy + seedCache.c20 * dz
                    val yc = seedCache.c01 * dx + seedCache.c11 * dy + seedCache.c21 * dz
                    sProjU = intrinsics.fx * (xc / zc) + intrinsics.cx
                    sProjV = intrinsics.fy * (yc / zc) + intrinsics.cy
                } else {
                    val p =
                        seedFrame.frameMeta.pose.projectWorldPoint(Vec3(mx, my, mz), intrinsics)
                            ?: continue
                    sProjU = p.u
                    sProjV = p.v
                }
                val pdx = mx - pCache.ox
                val pdy = my - pCache.oy
                val pdz = mz - pCache.oz
                val pzc = pCache.c02 * pdx + pCache.c12 * pdy + pCache.c22 * pdz
                if (pzc <= 1e-6) continue
                val pxc = pCache.c00 * pdx + pCache.c10 * pdy + pCache.c20 * pdz
                val pyc = pCache.c01 * pdx + pCache.c11 * pdy + pCache.c21 * pdz
                val pProjU = intrinsics.fx * (pxc / pzc) + intrinsics.cx
                val pProjV = intrinsics.fy * (pyc / pzc) + intrinsics.cy
                if (withinRadius(sProjU - seedBlob.u, sProjV - seedBlob.v, reprojPx) &&
                    withinRadius(pProjU - pCache.blobsU[k], pProjV - pCache.blobsV[k], reprojPx)
                ) {
                    hypotheses.add(Vec3(mx, my, mz))
                }
            }
            if (hypotheses.size >= tuning.maxEpipolarHypotheses) break
        }

        var best: CandidateDecode? = null
        for (h in hypotheses) {
            val dec =
                evaluate3DHypothesis(
                    wx = h.x,
                    wy = h.y,
                    wz = h.z,
                    cachedFrames = cachedFrames,
                    scratch = scratch,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    ledCount = ledCount,
                    groupIndex = groupIndex,
                    groupCount = groupCount,
                    codeLength = codeLength,
                    approxDepthMeters = approxDepthMeters,
                    matchRadiusPx = tuning.epipolarMatchRadiusPx,
                    cycleLeds = cycleLeds,
                    hammingOneWeight = tuning.hammingOneWeight,
                    measureSelfResidual = !fastLiveMode,
                    maxSelfResidualPx =
                    if (fastLiveMode) Double.POSITIVE_INFINITY else tuning.maxTrackSelfResidualPx
                )
            if (dec != null &&
                (
                    if (fastLiveMode) {
                        dec.hammingDist == 0 &&
                            dec.erasureCount == 0 &&
                            dec.unexpectedOffSlots == 0 &&
                            dec.matchedDistinctOnSlots >= 5 &&
                            dec.matchedSlotRatio >= 0.72
                    } else {
                        fullModeAcceptsEpipolar(dec, tuning)
                    }
                    ) &&
                isBetterCandidate(dec, best)
            ) {
                best = dec
            }
        }

        // If epipolar anchor pair yielded a zero-distance clean decode, return immediately!
        if (best != null && best.hammingDist == 0 && best.matchedOnCount >= 5) {
            return best
        }

        // 2. Fallback depth sweep along seedRay (recovers LEDs when partner anchor was occluded)
        for (d in fallbackDepths) {
            val hx = seedRay.origin.x + seedRay.direction.x * d
            val hy = seedRay.origin.y + seedRay.direction.y * d
            val hz = seedRay.origin.z + seedRay.direction.z * d
            val dec =
                evaluate3DHypothesis(
                    wx = hx,
                    wy = hy,
                    wz = hz,
                    cachedFrames = cachedFrames,
                    scratch = scratch,
                    blankImage = blankImage,
                    intrinsics = intrinsics,
                    ledCount = ledCount,
                    groupIndex = groupIndex,
                    groupCount = groupCount,
                    codeLength = codeLength,
                    approxDepthMeters = approxDepthMeters,
                    matchRadiusPx = tuning.fallbackMatchRadiusPx,
                    cycleLeds = cycleLeds,
                    hammingOneWeight = tuning.hammingOneWeight,
                    measureSelfResidual = !fastLiveMode,
                    maxSelfResidualPx =
                    if (fastLiveMode) Double.POSITIVE_INFINITY else tuning.maxTrackSelfResidualPx
                )
            if (dec != null &&
                dec.hammingDist == 0 &&
                dec.erasureCount == 0 &&
                dec.unexpectedOffSlots == 0 &&
                dec.matchedDistinctOnSlots >= tuning.fallbackMinMatchedSlots &&
                dec.matchedSlotRatio >= tuning.fallbackMinSlotRatio &&
                isBetterCandidate(dec, best)
            ) {
                best = dec
            }
        }

        return best
    }

    /** Full-reconstruction acceptance of an epipolar-hypothesis decode (no-op under LEGACY). */
    private fun fullModeAcceptsEpipolar(dec: CandidateDecode, tuning: DecoderTuning): Boolean {
        if (dec.erasureCount > tuning.maxErasuresFull) return false
        if (dec.hammingDist == 0) return true
        return tuning.allowHammingOneFull &&
            dec.matchedDistinctOnSlots >= tuning.hammingOneMinMatchedSlots &&
            dec.matchedSlotRatio >= tuning.hammingOneMinSlotRatio &&
            dec.unexpectedOffSlots <= tuning.hammingOneMaxUnexpectedOff
    }

    private fun isBetterCandidate(cand: CandidateDecode, currentBest: CandidateDecode?): Boolean {
        if (currentBest == null) return true
        if (cand.hammingDist != currentBest.hammingDist) {
            return cand.hammingDist < currentBest.hammingDist
        }
        if (cand.matchedOnCount != currentBest.matchedOnCount) {
            return cand.matchedOnCount > currentBest.matchedOnCount
        }
        return cand.contrastScore > currentBest.contrastScore
    }

    private fun evaluate3DHypothesis(
        wx: Double,
        wy: Double,
        wz: Double,
        cachedFrames: Array<CachedFrameProj>,
        scratch: EvalScratch,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        ledCount: Int,
        groupIndex: Int,
        groupCount: Int,
        codeLength: Int,
        approxDepthMeters: Double,
        matchRadiusPx: Double,
        cycleLeds: IntArray? = null,
        hammingOneWeight: Double,
        measureSelfResidual: Boolean,
        maxSelfResidualPx: Double
    ): CandidateDecode? {
        scratch.slotCounts.fill(0)
        var sampleCount = 0
        val imgW = intrinsics.width.toDouble()
        val imgH = intrinsics.height.toDouble()
        val fx = intrinsics.fx
        val fy = intrinsics.fy
        val cx = intrinsics.cx
        val cy = intrinsics.cy

        // Pass 1: project into every frame and associate the nearest blob (cheap).
        var matchedSlotMask = 0
        for (cfIdx in cachedFrames.indices) {
            val cf = cachedFrames[cfIdx]
            val dx = wx - cf.ox
            val dy = wy - cf.oy
            val dz = wz - cf.oz
            val zc = cf.c02 * dx + cf.c12 * dy + cf.c22 * dz
            if (zc <= 1e-6) continue
            val xc = cf.c00 * dx + cf.c10 * dy + cf.c20 * dz
            val yc = cf.c01 * dx + cf.c11 * dy + cf.c21 * dz
            val pu = fx * (xc / zc) + cx
            val pv = fy * (yc / zc) + cy
            if (pu < 0.0 || pu >= imgW || pv < 0.0 || pv >= imgH) continue

            val blobIdx = cf.findNearestBlobIdx(pu, pv, matchRadiusPx)
            if (blobIdx >= 0 && cf.slotInCycle != 0) {
                matchedSlotMask = matchedSlotMask or (1 shl cf.slotInCycle)
            }
            scratch.sampleCacheIdx[sampleCount] = cfIdx
            scratch.samplePredU[sampleCount] = pu
            scratch.samplePredV[sampleCount] = pv
            scratch.sampleBlobIdx[sampleCount] = blobIdx
            sampleCount++
        }

        if (sampleCount < 10) return null
        // Exact early reject: acceptance below requires >= 4 distinct non-blank slots with a
        // matched blob (matchedOnSlotCount >= 4), a subset of the slots counted here.
        if (Integer.bitCount(matchedSlotMask) < 4) return null

        // Pass 2: intensity samples (memoized at blob centroids) and per-slot buckets.
        for (k in 0 until sampleCount) {
            val cf = cachedFrames[scratch.sampleCacheIdx[k]]
            val blobIdx = scratch.sampleBlobIdx[k]
            val bgVal: Double
            val peakVal: Double
            if (blobIdx >= 0) {
                // Samples at a blob centroid depend only on (frame, blob): memoize per cycle.
                if (cf.blobPeak[blobIdx].isNaN()) {
                    val su = cf.blobsU[blobIdx]
                    val sv = cf.blobsV[blobIdx]
                    cf.blobBg[blobIdx] =
                        sampleBackgroundCached(
                            cf = cf,
                            u = su,
                            v = sv,
                            blankImage = blankImage,
                            intrinsics = intrinsics,
                            depthMeters = approxDepthMeters
                        )
                    cf.blobPeak[blobIdx] = sampleMaxPatch3x3(cf.img, su, sv)
                }
                bgVal = cf.blobBg[blobIdx]
                peakVal = cf.blobPeak[blobIdx]
            } else {
                val pu = scratch.samplePredU[k]
                val pv = scratch.samplePredV[k]
                bgVal =
                    sampleBackgroundCached(
                        cf = cf,
                        u = pu,
                        v = pv,
                        blankImage = blankImage,
                        intrinsics = intrinsics,
                        depthMeters = approxDepthMeters
                    )
                peakVal = sampleBilinear(cf.img, pu, pv)
            }
            val signal = (peakVal - bgVal).coerceAtLeast(0.0)
            scratch.sampleSig[k] = signal

            val slot = cf.slotInCycle
            val sCnt = scratch.slotCounts[slot]
            if (sCnt < MAX_SAMPLES_PER_SLOT) {
                scratch.slotVals[slot * MAX_SAMPLES_PER_SLOT + sCnt] = signal
                scratch.slotCounts[slot] = sCnt + 1
            }
        }


        val slotSignals = scratch.slotSignals
        for (s in 0 until codeLength) {
            val cnt = scratch.slotCounts[s]
            if (cnt == 0) {
                slotSignals[s] = Double.NaN
            } else {
                val base = s * MAX_SAMPLES_PER_SLOT
                insertionSortSlice(scratch.slotVals, base, cnt)
                slotSignals[s] = scratch.slotVals[base + cnt / 2]
            }
        }

        var codeCount = 0
        for (s in 2..14) {
            val v = slotSignals[s]
            if (!v.isNaN()) {
                scratch.codeVals[codeCount++] = v
            }
        }
        if (codeCount < 10) return null

        insertionSortSlice(scratch.codeVals, 0, codeCount)
        val blankSignal = slotSignals[0].let { if (it.isNaN()) 0.0 else it }
        val robustHigh = scratch.codeVals[codeCount - 2]
        val anchor1 = slotSignals[1].let { if (it.isNaN()) 0.0 else it }
        val anchor15 = slotSignals[15].let { if (it.isNaN()) 0.0 else it }
        val anchorPeak = maxOf(anchor1, anchor15, robustHigh)
        if (anchorPeak < 22.0) return null

        val lowRef = minOf(blankSignal, scratch.codeVals[0])
        val highRef = maxOf(robustHigh, minOf(anchorPeak, robustHigh * 1.35 + 15.0))
        val span = highRef - lowRef
        if (span < 22.0) return null

        scratch.allRefs[0] = lowRef
        for (k in 0 until codeCount) {
            scratch.allRefs[k + 1] = scratch.codeVals[k]
        }
        val refCount = codeCount + 1
        insertionSortSlice(scratch.allRefs, 0, refCount)

        var bestGap = -1.0
        var gapMid = lowRef + 0.38 * span
        for (k in 0 until (refCount - 1)) {
            val a = scratch.allRefs[k]
            val g = scratch.allRefs[k + 1] - a
            if (g > bestGap && a < highRef * 0.7) {
                bestGap = g
                gapMid = 0.5 * (a + scratch.allRefs[k + 1])
            }
        }
        val midThresh =
            if (bestGap > span * 0.24) {
                gapMid
            } else {
                lowRef + 0.38 * span
            }
        val lowThresh = (midThresh - 0.10 * span).coerceAtLeast(lowRef + 0.16 * span)
        val highThresh = (midThresh + 0.10 * span).coerceAtMost(highRef - 0.12 * span)

        var receivedWord = 0
        var erasureMask = 0
        var onSum = 0.0
        var onCount = 0
        var offSum = 0.0
        var offCount = 0

        for (bitIdx in 0 until 13) {
            val slot = bitIdx + 2
            val v = slotSignals[slot]
            if (v.isNaN()) {
                erasureMask = erasureMask or (1 shl bitIdx)
            } else if (v >= highThresh) {
                receivedWord = receivedWord or (1 shl bitIdx)
                onSum += v
                onCount++
            } else if (v <= lowThresh) {
                offSum += v
                offCount++
            } else {
                if (v >= 0.5 * (lowThresh + highThresh)) {
                    receivedWord = receivedWord or (1 shl bitIdx)
                }
                erasureMask = erasureMask or (1 shl bitIdx)
            }
        }

        val erasureCount = Integer.bitCount(erasureMask)
        if (erasureCount > 2) return null
        val dec = SparseEccCodec.decode13x8(receivedWord, erasureMask)
        val localIdx = dec.localIndex ?: return null
        val ledIndex =
            if (cycleLeds != null) {
                if (localIdx in cycleLeds.indices) cycleLeds[localIdx] else return null
            } else {
                localIdx * groupCount + groupIndex
            }
        if (ledIndex !in 0 until ledCount) return null

        val meanOn = if (onCount > 0) onSum / onCount else anchorPeak
        val meanOff = if (offCount > 0) offSum / offCount else blankSignal
        if (meanOn < meanOff * 2.5 + 16.0) return null

        val decodeQuality = if (dec.hammingDistance == 0) 1.0 else hammingOneWeight
        val obsList = ArrayList<LedObservation>(sampleCount)
        val obsFrames = ArrayList<CachedFrameProj>(sampleCount)
        val claimedEnd = HashSet<Pair<Int, Int>>()
        var expectedOnMask = 0
        var matchedOnMask = 0
        var unexpectedOffMask = 0

        for (k in 0 until sampleCount) {
            val cf = cachedFrames[scratch.sampleCacheIdx[k]]
            val slot = cf.slotInCycle
            if (slot == 0) continue
            val expectedOn =
                if (cycleLeds != null) {
                    SparseEccCodec.localSlotState(localIdx, slot)
                } else {
                    SparseEccCodec.ledSlotState(ledIndex, slot, groupIndex, groupCount)
                }
            val bIdx = scratch.sampleBlobIdx[k]
            val pu = scratch.samplePredU[k]
            val pv = scratch.samplePredV[k]
            if (!expectedOn) {
                if (bIdx >= 0 &&
                    withinRadius(cf.blobsU[bIdx] - pu, cf.blobsV[bIdx] - pv, 3.2) &&
                    slotSignals[slot] >= highThresh
                ) {
                    unexpectedOffMask = unexpectedOffMask or (1 shl slot)
                }
                continue
            }
            expectedOnMask = expectedOnMask or (1 shl slot)
            if (bIdx < 0) continue
            val bu = cf.blobsU[bIdx]
            val bv = cf.blobsV[bIdx]
            if (exceedsRadius(bu - pu, bv - pv, matchRadiusPx)) continue
            matchedOnMask = matchedOnMask or (1 shl slot)
            val blob = cf.blobs[bIdx]
            if (slot == 15) {
                claimedEnd.add(blobKey(cf.frameIndex, blob))
            }
            val slotWeight = if (slot == 1 || slot == 15) 1.0 else 0.9
            obsList.add(
                LedObservation(
                    ledIndex = ledIndex,
                    frameIndex = cf.frameIndex,
                    u = bu,
                    v = bv,
                    weight = decodeQuality * slotWeight
                )
            )
            obsFrames.add(cf)
        }

        val expectedOnCount = Integer.bitCount(expectedOnMask)
        val matchedOnSlotCount = Integer.bitCount(matchedOnMask)
        val unexpectedOffCount = Integer.bitCount(unexpectedOffMask)
        if (obsList.size < 4 || expectedOnCount == 0) return null
        if (unexpectedOffCount > 1) return null
        val matchedSlotRatio = matchedOnSlotCount.toDouble() / expectedOnCount.toDouble()
        if (matchedOnSlotCount < 4 || matchedSlotRatio < 0.62) return null
        if (erasureCount >= 1 && dec.hammingDistance >= 1) {
            if (matchedOnSlotCount < 5 || matchedSlotRatio < 0.72 || unexpectedOffCount > 0) {
                return null
            }
        }

        // A real LED's track intersects in one 3D point; a track stitched together from blobs of
        // different LEDs inside the match radius does not (DECISIONS.md 6.20).
        val selfResidual =
            if (measureSelfResidual) trackSelfResidualPx(obsList, obsFrames, intrinsics) else 0.0
        if (selfResidual > maxSelfResidualPx) return null

        return CandidateDecode(
            ledIndex = ledIndex,
            hammingDist = dec.hammingDistance,
            erasureCount = erasureCount,
            matchedOnCount = obsList.size,
            matchedDistinctOnSlots = matchedOnSlotCount,
            matchedSlotRatio = matchedSlotRatio,
            unexpectedOffSlots = unexpectedOffCount,
            contrastScore = meanOn - meanOff,
            observations = obsList,
            claimedEndKeys = claimedEnd,
            selfResidualPx = selfResidual
        )
    }

    /**
     * RMS reprojection error (px) of [obs] against the least-squares intersection of their viewing
     * rays, using the same (unrefined) poses the decoder projects hypotheses with.
     */
    private fun trackSelfResidualPx(
        obs: List<LedObservation>,
        frames: List<CachedFrameProj>,
        intrinsics: CameraIntrinsics
    ): Double {
        val fx = intrinsics.fx
        val fy = intrinsics.fy
        val cx = intrinsics.cx
        val cy = intrinsics.cy
        // Normal equations sum_i (I - d_i d_i^T) X = sum_i (I - d_i d_i^T) o_i (symmetric 3x3).
        var m00 = 0.0
        var m01 = 0.0
        var m02 = 0.0
        var m11 = 0.0
        var m12 = 0.0
        var m22 = 0.0
        var b0 = 0.0
        var b1 = 0.0
        var b2 = 0.0
        for (i in obs.indices) {
            val o = obs[i]
            val cf = frames[i]
            val xn = (o.u - cx) / fx
            val yn = (o.v - cy) / fy
            var dx = cf.c00 * xn + cf.c01 * yn + cf.c02
            var dy = cf.c10 * xn + cf.c11 * yn + cf.c12
            var dz = cf.c20 * xn + cf.c21 * yn + cf.c22
            val n = sqrt(dx * dx + dy * dy + dz * dz)
            dx /= n
            dy /= n
            dz /= n
            val p00 = 1.0 - dx * dx
            val p01 = -dx * dy
            val p02 = -dx * dz
            val p11 = 1.0 - dy * dy
            val p12 = -dy * dz
            val p22 = 1.0 - dz * dz
            m00 += p00
            m01 += p01
            m02 += p02
            m11 += p11
            m12 += p12
            m22 += p22
            b0 += p00 * cf.ox + p01 * cf.oy + p02 * cf.oz
            b1 += p01 * cf.ox + p11 * cf.oy + p12 * cf.oz
            b2 += p02 * cf.ox + p12 * cf.oy + p22 * cf.oz
        }
        val a00 = m11 * m22 - m12 * m12
        val a01 = m02 * m12 - m01 * m22
        val a02 = m01 * m12 - m02 * m11
        val det = m00 * a00 + m01 * a01 + m02 * a02
        if (abs(det) < 1e-12) return Double.POSITIVE_INFINITY
        val a11 = m00 * m22 - m02 * m02
        val a12 = m01 * m02 - m00 * m12
        val a22 = m00 * m11 - m01 * m01
        val x = (a00 * b0 + a01 * b1 + a02 * b2) / det
        val y = (a01 * b0 + a11 * b1 + a12 * b2) / det
        val z = (a02 * b0 + a12 * b1 + a22 * b2) / det
        var sumSq = 0.0
        for (i in obs.indices) {
            val o = obs[i]
            val cf = frames[i]
            val ddx = x - cf.ox
            val ddy = y - cf.oy
            val ddz = z - cf.oz
            val zc = cf.c02 * ddx + cf.c12 * ddy + cf.c22 * ddz
            if (zc <= 1e-6) return Double.POSITIVE_INFINITY
            val xc = cf.c00 * ddx + cf.c10 * ddy + cf.c20 * ddz
            val yc = cf.c01 * ddx + cf.c11 * ddy + cf.c21 * ddz
            val eu = fx * xc / zc + cx - o.u
            val ev = fy * yc / zc + cy - o.v
            sumSq += eu * eu + ev * ev
        }
        return sqrt(sumSq / obs.size)
    }

    private fun insertionSortSlice(arr: DoubleArray, start: Int, count: Int) {
        for (i in 1 until count) {
            val key = arr[start + i]
            var j = i - 1
            while (j >= 0 && arr[start + j] > key) {
                arr[start + j + 1] = arr[start + j]
                j--
            }
            arr[start + j + 1] = key
        }
    }

    private fun sampleBackgroundCached(
        cf: CachedFrameProj,
        u: Double,
        v: Double,
        blankImage: GrayscaleFrame?,
        intrinsics: CameraIntrinsics,
        depthMeters: Double
    ): Double {
        if (cf.hasBlankWarp && blankImage != null) {
            // Warp (u, v) into the blank frame at depthMeters (shared terms computed once).
            val nx = (u - intrinsics.cx) / intrinsics.fx
            val ny = (v - intrinsics.cy) / intrinsics.fy
            val invNorm = depthMeters / sqrt(nx * nx + ny * ny + 1.0)
            val pcx = nx * invNorm
            val pcy = ny * invNorm
            val pcz = invNorm
            val bz = cf.wr20 * pcx + cf.wr21 * pcy + cf.wr22 * pcz + cf.wtz
            val bu: Double
            val bv: Double
            if (bz <= 1e-6) {
                bu = -1.0
                bv = -1.0
            } else {
                val bx = cf.wr00 * pcx + cf.wr01 * pcy + cf.wr02 * pcz + cf.wtx
                val by = cf.wr10 * pcx + cf.wr11 * pcy + cf.wr12 * pcz + cf.wty
                bu = intrinsics.fx * (bx / bz) + intrinsics.cx
                bv = intrinsics.fy * (by / bz) + intrinsics.cy
            }
            if (bu >= 0.0 &&
                bu < intrinsics.width.toDouble() &&
                bv >= 0.0 &&
                bv < intrinsics.height.toDouble()
            ) {
                val bx = (bu + 0.5).toInt().coerceIn(0, blankImage.width - 1)
                val by = (bv + 0.5).toInt().coerceIn(0, blankImage.height - 1)
                return blankImage.getLuma(bx, by).toDouble()
            }
        }
        val maxX = cf.img.width - 1
        val maxY = cf.img.height - 1
        val cx = (u + 0.5).toInt().coerceIn(0, maxX)
        val cy = (v + 0.5).toInt().coerceIn(0, maxY)
        var minVal = 255
        for (dy in -4..4 step 2) {
            val yy = (cy + dy).coerceIn(0, maxY)
            for (dx in -4..4 step 2) {
                if (abs(dx) <= 1 && abs(dy) <= 1) continue
                val xx = (cx + dx).coerceIn(0, maxX)
                val pv = cf.img.getLuma(xx, yy)
                if (pv < minVal) minVal = pv
            }
        }
        return minVal.toDouble()
    }

    private const val MAX_SAMPLES_PER_SLOT = 24
    private const val GRID_CELL_PX = 16.0

    /** Power-of-two reciprocal: `x * 0.0625` is bit-identical to `x / 16.0`. */
    private const val INV_GRID_CELL_PX = 0.0625

    /** Relative band around `r^2` where squared-distance tests defer to the exact `hypot`. */
    private const val RADIUS_EPS = 1e-9

    /** Exactly `hypot(dx, dy) <= r`, using a squared test except within a tiny boundary band. */
    private fun withinRadius(dx: Double, dy: Double, r: Double): Boolean {
        val d2 = dx * dx + dy * dy
        val r2 = r * r
        if (d2 < r2 * (1.0 - RADIUS_EPS)) return true
        if (d2 > r2 * (1.0 + RADIUS_EPS)) return false
        return hypot(dx, dy) <= r
    }

    /** Exactly `hypot(dx, dy) > r` (false for NaN, like the original comparison). */
    private fun exceedsRadius(dx: Double, dy: Double, r: Double): Boolean {
        val d2 = dx * dx + dy * dy
        val r2 = r * r
        if (d2 > r2 * (1.0 + RADIUS_EPS)) return true
        if (d2 < r2 * (1.0 - RADIUS_EPS)) return false
        return hypot(dx, dy) > r
    }

    private fun blobKey(frameIndex: Int, blob: DetectedBlob): Pair<Int, Int> =
        frameIndex to (((blob.u + 0.5).toInt() shl 16) or ((blob.v + 0.5).toInt() and 0xFFFF))

    private fun closestMidpoint(
        o1: Vec3,
        d1: Vec3,
        o2: Vec3,
        d2: Vec3,
        minDist: Double,
        maxDist: Double
    ): Vec3? {
        val w0 = o1 - o2
        val b = d1.dot(d2)
        val denom = 1.0 - b * b
        if (abs(denom) < 1e-6) return null
        val d = d1.dot(w0)
        val e = d2.dot(w0)
        val s = (b * e - d) / denom
        val t = (e - b * d) / denom
        if (s < minDist || s > maxDist || t < minDist || t > maxDist) return null
        val p1 = o1 + d1 * s
        val p2 = o2 + d2 * t
        if ((p1 - p2).norm() > 0.14) return null
        return (p1 + p2) * 0.5
    }

    private fun sampleBilinear(img: GrayscaleFrame, u: Double, v: Double): Double {
        val x0 = u.toInt().coerceIn(0, img.width - 2)
        val y0 = v.toInt().coerceIn(0, img.height - 2)
        val fx = (u - x0).coerceIn(0.0, 1.0)
        val fy = (v - y0).coerceIn(0.0, 1.0)
        val c00 = img.getLuma(x0, y0).toDouble()
        val c10 = img.getLuma(x0 + 1, y0).toDouble()
        val c01 = img.getLuma(x0, y0 + 1).toDouble()
        val c11 = img.getLuma(x0 + 1, y0 + 1).toDouble()
        return (1.0 - fy) * ((1.0 - fx) * c00 + fx * c10) +
            fy * ((1.0 - fx) * c01 + fx * c11)
    }

    private fun sampleMaxPatch3x3(img: GrayscaleFrame, u: Double, v: Double): Double {
        val x0 = (u + 0.5).toInt().coerceIn(0, img.width - 1)
        val y0 = (v + 0.5).toInt().coerceIn(0, img.height - 1)
        var peak = 0
        for (dy in -1..1) {
            val yy = (y0 + dy).coerceIn(0, img.height - 1)
            for (dx in -1..1) {
                val xx = (x0 + dx).coerceIn(0, img.width - 1)
                val valPx = img.getLuma(xx, yy)
                if (valPx > peak) peak = valPx
            }
        }
        return peak.toDouble()
    }

    private fun warpBackground(
        blankImage: GrayscaleFrame,
        blankPose: CameraPose,
        targetPose: CameraPose,
        intrinsics: CameraIntrinsics,
        depthMeters: Double,
        currImage: GrayscaleFrame? = null,
        outBuf: FloatArray? = null
    ): FloatArray {
        val w = intrinsics.width
        val h = intrinsics.height
        val out =
            if (outBuf != null && outBuf.size >= w * h) {
                outBuf.apply { fill(255f, 0, w * h) }
            } else {
                FloatArray(w * h) { 255f }
            }
        val rTarget = targetPose.orientation().toRotationMatrix()
        val rBlank = blankPose.orientation().toRotationMatrix()
        val r00 = rBlank[0] * rTarget[0] + rBlank[3] * rTarget[3] + rBlank[6] * rTarget[6]
        val r01 = rBlank[0] * rTarget[1] + rBlank[3] * rTarget[4] + rBlank[6] * rTarget[7]
        val r02 = rBlank[0] * rTarget[2] + rBlank[3] * rTarget[5] + rBlank[6] * rTarget[8]
        val r10 = rBlank[1] * rTarget[0] + rBlank[4] * rTarget[3] + rBlank[7] * rTarget[6]
        val r11 = rBlank[1] * rTarget[1] + rBlank[4] * rTarget[4] + rBlank[7] * rTarget[7]
        val r12 = rBlank[1] * rTarget[2] + rBlank[4] * rTarget[5] + rBlank[7] * rTarget[8]
        val r20 = rBlank[2] * rTarget[0] + rBlank[5] * rTarget[3] + rBlank[8] * rTarget[6]
        val r21 = rBlank[2] * rTarget[1] + rBlank[5] * rTarget[4] + rBlank[8] * rTarget[7]
        val r22 = rBlank[2] * rTarget[2] + rBlank[5] * rTarget[5] + rBlank[8] * rTarget[8]

        val dt = targetPose.position() - blankPose.position()
        val tx = (rBlank[0] * dt.x + rBlank[3] * dt.y + rBlank[6] * dt.z) / depthMeters
        val ty = (rBlank[1] * dt.x + rBlank[4] * dt.y + rBlank[7] * dt.z) / depthMeters
        val tz = (rBlank[2] * dt.x + rBlank[5] * dt.y + rBlank[8] * dt.z) / depthMeters

        val invFx = 1.0 / intrinsics.fx
        val invFy = 1.0 / intrinsics.fy
        val cx = intrinsics.cx
        val cy = intrinsics.cy
        val fx = intrinsics.fx
        val fy = intrinsics.fy
        val bw = blankImage.width
        val bh = blankImage.height
        val bLuma = blankImage.luma
        val cLuma = currImage?.luma
        val maxX = w - 1
        val maxY = h - 1

        fun oobRing75(px: Int, py: Int): Float {
            if (cLuma == null) return 255f
            val yM4 = (py - 4).coerceIn(0, maxY)
            val yP4 = (py + 4).coerceIn(0, maxY)
            val xM4 = (px - 4).coerceIn(0, maxX)
            val xP4 = (px + 4).coerceIn(0, maxX)
            val yM3 = (py - 3).coerceIn(0, maxY)
            val yP3 = (py + 3).coerceIn(0, maxY)
            val xM3 = (px - 3).coerceIn(0, maxX)
            val xP3 = (px + 3).coerceIn(0, maxX)
            // Find 3rd largest (= 6th smallest of 8) using partial selection without allocation
            var m1 = -1
            var m2 = -1
            var m3 = -1
            fun push(v: Int) {
                if (v >= m1) {
                    m3 = m2
                    m2 = m1
                    m1 = v
                } else if (v >= m2) {
                    m3 = m2
                    m2 = v
                } else if (v > m3) {
                    m3 = v
                }
            }
            push(cLuma[yM4 * w + px].toInt() and 0xFF)
            push(cLuma[yP4 * w + px].toInt() and 0xFF)
            push(cLuma[py * w + xM4].toInt() and 0xFF)
            push(cLuma[py * w + xP4].toInt() and 0xFF)
            push(cLuma[yM3 * w + xM3].toInt() and 0xFF)
            push(cLuma[yM3 * w + xP3].toInt() and 0xFF)
            push(cLuma[yP3 * w + xM3].toInt() and 0xFF)
            push(cLuma[yP3 * w + xP3].toInt() and 0xFF)
            return m3.toFloat()
        }

        for (y in 0 until h) {
            val ny = (y - cy) * invFy
            val rowOff = y * w
            val bxBase = r01 * ny + r02 + tx
            val byBase = r11 * ny + r12 + ty
            val bzBase = r21 * ny + r22 + tz
            for (x in 0 until w) {
                val nx = (x - cx) * invFx
                val bz = r20 * nx + bzBase
                var filled = false
                if (bz > 0.1) {
                    val invZ = 1.0 / bz
                    val bu = (fx * (r00 * nx + bxBase) * invZ + cx + 0.5).toInt()
                    val bv = (fy * (r10 * nx + byBase) * invZ + cy + 0.5).toInt()
                    if (bu in 0 until bw && bv in 0 until bh) {
                        out[rowOff + x] = (bLuma[bv * bw + bu].toInt() and 0xFF).toFloat()
                        filled = true
                    }
                }
                if (!filled) {
                    out[rowOff + x] = oobRing75(x, y)
                }
            }
        }
        return out
    }

    private fun findEventIndex(tLedMs: Double, events: List<WledEvent>): Int? {
        if (events.isEmpty() || tLedMs < events.first().sentTimestampMs) return null
        var lo = 0
        var hi = events.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (events[mid].sentTimestampMs <= tLedMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
