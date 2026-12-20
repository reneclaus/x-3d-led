package com.reneclaus.x3dled.app.scan

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.reneclaus.x3dled.app.BuildConfig
import com.reneclaus.x3dled.app.data.TreeProfile
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.wled.ConnectionState
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.colorscan.ColorCalibration
import com.reneclaus.x3dled.core.colorscan.ColorCodePattern
import com.reneclaus.x3dled.core.colorscan.ColorLevels
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings
import com.reneclaus.x3dled.core.colorscan.ColorScanTreeFrame
import com.reneclaus.x3dled.core.colorscan.ScanColors
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.colorscan.TakeIo
import com.reneclaus.x3dled.core.colorscan.TreeSize
import com.reneclaus.x3dled.core.colorscan.TreeSolve
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.ScanComparison
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * A point on the portrait preview (0..1 coordinates); [size] is a radius in sensor pixels;
 * [state] the LED's [com.reneclaus.x3dled.core.colorscan.ColorScanSession.coverage], or -1 if unknown.
 */
data class ScanDot(val x: Float, val y: Float, val size: Float, val state: Int = -1)

/** A raw recording kept on the phone for desktop replay. */
data class ScanTakeInfo(val name: String, val sizeBytes: Long, val durationSec: Double?)

/** Outcome of the 3D solve after a scan, until it is saved or discarded. */
data class ScanResult(
    val cloud: LedCloud?,
    val summary: String,
    val identified: Int,
    val ledCount: Int,
    /** LEDs without a measured position (they are interpolated in [cloud]). */
    val notPlaced: List<Int>,
    /** Height of the lights ([TreeSize.heightM]) at [neighborSpacingM]. */
    val treeHeightM: Double?,
    /** Every scan's keyframes behind [cloud], stored with the profile for the next rescan. */
    val keyframes: ScanKeyframes? = null,
    /** Set for a rescan: the tree it adds views to. */
    val rescan: RescanTarget? = null,
    /** Per-LED outcome against the tree's map before this scan (a first scan: found / missing). */
    val comparison: ScanComparison? = null,
    /** The LED spacing [cloud] is scaled with; saving with a measured height changes both ([TreeSize]). */
    val neighborSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M,
    /** The scan's color calibration, saved with the tree. */
    val scanColors: ScanColors? = null
)

/** A saved tree the next scan adds views to (Trees page, "Rescan"). */
data class RescanTarget(
    val treeId: String,
    val name: String,
    val ledCount: Int,
    /** Scans already solved into the tree. */
    val scans: Int,
    /** LEDs measured in the tree's current map. */
    val measured: Int,
    /** LEDs that still need views: not placed, or placed with their strand neighbors' help. */
    val needViews: Int,
    /** The tree's map before this scan. */
    val cloud: LedCloud? = null,
    /** The LED spacing the tree's map is scaled with: the rescan solves with it, so the tree keeps its size. */
    val neighborSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M,
    /** The tree's last color calibration: the rescan's calibration starts from its levels. */
    val scanColors: ScanColors? = null
)

data class ScanUiState(
    val status: String = "Camera closed",
    val error: String? = null,
    val previewing: Boolean = false,
    val scanning: Boolean = false,
    /** A scan is under way but paused: no code on the tree, frames ignored. */
    val paused: Boolean = false,
    /** Paused, and the tree shows each LED's progress ([ScanController.setInspecting]). */
    val inspecting: Boolean = false,
    val finishing: Boolean = false,
    val solving: Boolean = false,
    val elapsedSec: Double = 0.0,
    val camFps: Double = 0.0,
    val procFps: Double = 0.0,
    val procMs: Float = 0f,
    val blobs: Int = 0,
    val ledSteps: Long = 0,
    val ledMaxLateMs: Double = 0.0,
    /** Connected WLED controller ("name · N LEDs"), or null: scanning needs one. */
    val wledLabel: String? = null,
    /** Live decode numbers while scanning. */
    val live: LiveColorScan.Snapshot? = null,
    /** Latest frame's identified LEDs. */
    val identifiedDots: List<ScanDot> = emptyList(),
    /** Where not-yet-captured LEDs should be. */
    val hintDots: List<ScanDot> = emptyList(),
    val result: ScanResult? = null,
    val message: String? = null,
    val keepRawRecording: Boolean = true,
    val takes: List<ScanTakeInfo> = emptyList(),
    /** Set when this scan will be solved together with a saved tree's earlier scans. */
    val rescan: RescanTarget? = null,
    /** Where the camera falls short of what the scan asks for ([CameraPlan.warnings]). */
    val cameraWarnings: List<String> = emptyList(),
    /** The tree shows each color in turn while the scan calibrates its colors ([ColorCalibration]). */
    val calibrating: Boolean = false,
    /** Set when the color calibration did not fully work ([ColorCalibration.Result.warning]). */
    val calibrationWarning: String? = null
)

/**
 * Runs the color scan (ALGORITHM_SCAN.md; DECISIONS.md S1-S15): Camera2 -> [ScanGlPipeline] (blobs, preview),
 * the WLED color code from [ScanLedDriver], the game rotation vector from [ScanImuRecorder],
 * all fed to a [LiveColorScan] that decodes while the user walks and solves 3D on stop. With
 * [ScanUiState.keepRawRecording] the take's raw streams are also written under `files/scans`
 * (blobs.bin, wled.bin, capture.csv, imu.csv, events.csv, meta.json) for desktop replay with
 * `ColorScanMain`.
 *
 * A rescan ([TreeProfileStore.rescanTarget], DECISIONS.md S11) loads the tree's stored
 * [ScanKeyframes]: LEDs it already has views of count as captured from the start, and the solve
 * runs on the old and new keyframes together.
 */
class ScanController(
    private val appContext: Context,
    private val wledRepository: WledRepository,
    private val treeProfileStore: TreeProfileStore,
    private val baseSettings: ColorScanSettings = ColorScanSettings()
) {
    /**
     * The settings in use: [baseSettings] as the camera allows ([CameraPlan], set when the preview
     * starts) with the scan's calibrated colors (set when a scan starts).
     */
    @Volatile private var settings: ColorScanSettings = baseSettings

    /** Added to camera timestamps to put them on elapsedRealtimeNanos (0 for a REALTIME camera clock). */
    @Volatile private var cameraClockOffsetNs = 0L

    /** Own scope so [release] still runs after the owning ViewModel's scope is canceled. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val prefs = appContext.getSharedPreferences("scan", Context.MODE_PRIVATE)

    private val _state =
        MutableStateFlow(ScanUiState(keepRawRecording = BuildConfig.DEBUG && prefs.getBoolean(KEY_KEEP_RAW, true)))
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private var pipeline: ScanGlPipeline? = null
    private var camera: ScanCamera? = null
    private var driver: ScanLedDriver? = null
    private val imu = ScanImuRecorder(appContext)
    private var statsJob: Job? = null

    // Current scan.
    @Volatile private var scanning = false

    @Volatile private var paused = false

    /** Frames before this (sensor time) are ignored: taken while paused, or before the resumed code shows. */
    @Volatile private var framesFromNs = 0L
    private var pauseStartNs = 0L
    private var pausedNs = 0L

    @Volatile private var live: LiveColorScan? = null

    /** The current scan's color calibration (for the take's meta.json). */
    private var calibration: ColorCalibration.Result? = null
    private var scanStartNs = 0L
    private var takeDir: File? = null
    private var writer: ExecutorService? = null
    private var blobWriter: TakeIo.BlobWriter? = null
    private var wledWriter: TakeIo.WledWriter? = null
    private var captureOut: BufferedWriter? = null
    private var eventsOut: BufferedWriter? = null
    private var meta: JsonObject? = null

    @Volatile private var captureCount = 0L

    // Live stats from capture results.
    @Volatile private var lastResultNs = 0L

    @Volatile private var camFpsEma = 0.0

    @Volatile private var firstResult: (() -> Unit)? = null
    private var lastProcCount = 0L
    private var lastStatsNs = 0L

    private var pendingPreview: Triple<android.view.Surface, Int, Int>? = null

    /** The rescan target's stored keyframes, loaded when the target is set. */
    @Volatile private var rescanKeyframes: ScanKeyframes? = null

    /** The rescan target's measured LED positions (the live map starts from them). */
    @Volatile private var rescanPoints: Map<Int, DoubleArray> = emptyMap()

    init {
        scope.launch {
            treeProfileStore.rescanTarget.collect { id -> loadRescanTarget(id) }
        }
        // Connected from this page (the connect panel): drive the tree without reopening the camera.
        scope.launch {
            wledRepository.connectionState.collect { st ->
                if (st !is ConnectionState.Connected) return@collect
                opMutex.withLock { if (_state.value.previewing && driver == null) startLedDriver() }
            }
        }
    }

    private suspend fun loadRescanTarget(id: String?) {
        val profile = id?.let { t -> treeProfileStore.profiles.value.firstOrNull { it.id == t } }
        val kfs = profile?.let {
            withContext(Dispatchers.IO) { treeProfileStore.loadKeyframes(it.id) }
        }
        rescanKeyframes = kfs
        rescanPoints =
            profile?.cloud?.leds
                ?.filter { it.status == LedStatus.MEASURED }
                ?.associate { it.index to doubleArrayOf(it.x, it.y, it.z) }
                .orEmpty()
        val target =
            if (profile != null && kfs != null) {
                RescanTarget(
                    treeId = profile.id,
                    name = profile.name,
                    ledCount = kfs.ledCount,
                    scans = kfs.takes,
                    measured = profile.cloud.measuredCount,
                    needViews = kfs.needViews.size,
                    cloud = profile.cloud,
                    neighborSpacingM = profile.solveSpacingM,
                    scanColors = profile.scanColors
                )
            } else {
                null
            }
        _state.update { it.copy(rescan = target) }
    }

    /** Back to scanning a new tree. */
    fun cancelRescan() {
        treeProfileStore.requestRescan(null)
    }

    val takesDir: File get() = File(appContext.filesDir, "scans").apply { mkdirs() }

    // ------------------------------------------------------------------ preview

    fun startPreview() {
        scope.launch {
            opMutex.withLock {
                if (_state.value.previewing) return@withLock
                try {
                    val cam = camera ?: newCamera().also { camera = it }
                    // What the camera can do decides the stream and the controls (DECISIONS.md S1).
                    val plan = CameraPlan.resolve(cam.caps, baseSettings)
                    settings = plan.settings.copy(colors = settings.colors, colorModel = settings.colorModel)
                    cameraClockOffsetNs =
                        if (cam.caps.realtimeTimestamps) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
                    _state.update { it.copy(cameraWarnings = plan.warnings) }
                    val p =
                        pipeline
                            ?: ScanGlPipeline(settings.streamWidth, settings.streamHeight).also {
                                it.start()
                                pipeline = it
                            }
                    p.blobThreshold = settings.blobThreshold
                    p.clockOffsetNs = cameraClockOffsetNs
                    pendingPreview?.let { (sf, pw, ph) -> p.setPreviewSurface(sf, pw, ph) }
                    cam.resultListener = { onCaptureResult(it) }
                    p.sensorOrientation =
                        cam.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    _state.update { it.copy(status = "Opening camera…", error = null) }
                    val err = openCamera(cam, p)
                    if (err != null) {
                        _state.update { it.copy(status = "Camera error", error = err) }
                        return@withLock
                    }
                    startLedDriver()
                    _state.update { it.copy(previewing = true, status = "Ready") }
                    startStats()
                    refreshTakes()
                } catch (t: Throwable) {
                    Log.e(TAG, "startPreview", t)
                    _state.update { it.copy(status = "Error", error = t.message) }
                }
            }
        }
    }

    /** The camera list is briefly empty while the camera service restarts (e.g. after a reinstall). */
    private suspend fun newCamera(): ScanCamera {
        val mgr = appContext.getSystemService(
            Context.CAMERA_SERVICE
        ) as android.hardware.camera2.CameraManager
        repeat(20) {
            if (mgr.cameraIdList.isNotEmpty()) return@repeat
            _state.update { it.copy(status = "Waiting for camera service…") }
            delay(500)
        }
        return ScanCamera(appContext)
    }

    private suspend fun openCamera(cam: ScanCamera, p: ScanGlPipeline): String? {
        val done = CompletableDeferred<String?>()
        // The first capture result also proves the session is running, in case the configure
        // callback is late.
        firstResult = { done.complete(null) }
        cam.open(p.cameraSurface, settings) { done.complete(it) }
        // done carries null for success, and withTimeoutOrNull's own null means timeout: map
        // success to "" inside the timeout so the two can't be confused.
        val res = (
            withTimeoutOrNull(15_000) {
                done.await() ?: ""
            } ?: "Camera open timed out"
            ).ifEmpty { null }
        firstResult = null
        return res
    }

    fun stopPreview() {
        scope.launch {
            if (scanning) stopScanInternal()
            opMutex.withLock {
                statsJob?.cancel()
                camera?.close()
                stopLedDriver()
                _state.update { it.copy(previewing = false, status = "Camera closed") }
            }
        }
    }

    fun setPreviewSurface(surface: android.view.Surface?, w: Int, h: Int) {
        pipeline?.setPreviewSurface(surface, w, h)
        pendingPreview = if (surface != null) Triple(surface, w, h) else null
    }

    private fun connectedWled(): ConnectionState.Connected? =
        wledRepository.connectionState.value as? ConnectionState.Connected

    private fun startLedDriver() {
        val st = connectedWled()
        if (st == null) {
            _state.update { it.copy(wledLabel = null) }
            return
        }
        if (driver == null) {
            val client = wledRepository.currentClient()
            scope.launch(Dispatchers.IO) { client?.enableLiveStream() }
            driver =
                ScanLedDriver(st.device.host, st.device.ddpPort, st.info.ledCount, settings).also {
                    it.start()
                }
        }
        _state.update { it.copy(wledLabel = "${st.info.name} · ${st.info.ledCount} LEDs") }
    }

    private suspend fun stopLedDriver() {
        val d = driver ?: return
        driver = null
        d.stop()
        withContext(Dispatchers.IO) { wledRepository.currentClient()?.releaseLiveOverride() }
    }

    fun setKeepRawRecording(keep: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_RAW, keep).apply()
        _state.update { it.copy(keepRawRecording = keep) }
    }

    // ------------------------------------------------------------------ scanning

    fun startScan() {
        scope.launch {
            opMutex.withLock {
                if (scanning || !_state.value.previewing) return@withLock
                try {
                    startScanInternal()
                } catch (t: Throwable) {
                    Log.e(TAG, "startScan", t)
                    _state.update { it.copy(error = "Start failed: ${t.message}") }
                }
            }
        }
    }

    private suspend fun startScanInternal() {
        val p = pipeline ?: return
        val cam = camera ?: return
        val d = driver
        val st = connectedWled()
        if (d == null || st == null) {
            _state.update { it.copy(error = "Connect to the tree's WLED controller first.") }
            return
        }
        val ledCount = st.info.ledCount
        val rescan = _state.value.rescan
        val previous = rescanKeyframes?.takeIf { rescan != null }
        if (previous != null && previous.ledCount != ledCount) {
            _state.update {
                it.copy(
                    error =
                    "\"${rescan!!.name}\" was scanned with ${previous.ledCount} LEDs, but the controller " +
                        "has $ledCount. Scan it as a new tree instead."
                )
            }
            return
        }
        // The colors first: drive levels and color model for this string and camera (DECISIONS.md S16).
        val start = rescan?.scanColors ?: lastColors()
        val cal = calibrateColors(p, cam, d, start?.levels ?: baseSettings.colors)
        settings = settings.copy(colors = cal.levels, colorModel = cal.model ?: start?.model)
        d.setColors(cal.levels)
        calibration = cal
        if (cal.model != null) {
            prefs.edit().putString(KEY_LAST_COLORS, Json.encodeToString(ScanColors.serializer(), ScanColors(cal.levels, cal.model))).apply()
        }
        scanStartNs = SystemClock.elapsedRealtimeNanos()
        paused = false
        pausedNs = 0L
        framesFromNs = 0L
        captureCount = 0
        val sc =
            LiveColorScan(
                appContext,
                ledCount,
                cam.characteristics,
                p.width,
                p.height,
                settings.fps.toDouble(),
                previous,
                settings.anchorStride,
                if (previous != null) rescanPoints else emptyMap(),
                ColorCodePattern.schemeFor(settings.code, ledCount),
                // A rescan keeps the tree's size; a new tree starts from the last tree's spacing.
                if (previous != null) rescan!!.neighborSpacingM else treeProfileStore.lastNeighborSpacingM,
                settings.colorModel,
                cameraClockOffsetNs
            )
        live = sc
        val keepRaw = BuildConfig.DEBUG && _state.value.keepRawRecording
        val dir =
            if (keepRaw) {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                File(takesDir, "scan_$stamp").apply { mkdirs() }
            } else {
                null
            }
        takeDir = dir
        if (dir != null) {
            writer = Executors.newSingleThreadExecutor { Thread(it, "ScanWriter") }
            eventsOut =
                File(dir, "events.csv").bufferedWriter().also { it.write("tNs,type,detail\n") }
            captureOut =
                File(dir, "capture.csv").bufferedWriter().also {
                    it.write(
                        "tNs,frameNumber,exposureNs,iso,frameDurationNs,rollingShutterSkewNs,focusDiopters," +
                            "oisMode,aeMode,aeState,afState,awbState,evComp,gainR,gainGe,gainGo,gainB," +
                            "fx,fy,cx,cy,skew,cropX,cropY,cropW,cropH\n"
                    )
                }
            blobWriter = TakeIo.BlobWriter(File(dir, "blobs.bin"), p.width, p.height)
            wledWriter = TakeIo.WledWriter(File(dir, "wled.bin"), ledCount)
            meta = buildMeta(dir.name, cam, st, fetchWledJson(), rescan)
            writeMeta(dir, meta!!)
        }
        p.blobSink = { fb ->
            // Paused: the frames are neither decoded nor recorded (the frame gap ends every track).
            if (!paused && fb.timestampNs >= framesFromNs) {
                sc.onFrame(fb)
                submit {
                    blobWriter?.write(
                        fb.timestampNs,
                        fb.frameSeq,
                        fb.nWritten,
                        fb.nDetected,
                        fb.procMs,
                        fb.blobs
                    )
                }
            }
        }
        imu.grvListener = sc::onGameRotationVector
        imu.start(dir?.let { File(it, "imu.csv") })
        scanning = true
        d.stepListener = sc::onStepSent
        d.ledStates = sc::ledStates
        d.startCode(wledWriter)
        event("scan", "start ${dir?.name ?: "(not recorded)"}")
        _state.update {
            it.copy(
                scanning = true,
                status = "Scanning",
                message = null,
                error = null,
                result = null
            )
        }
    }

    /** The last scan's color calibration (the next one starts from its levels), or null. */
    private fun lastColors(): ScanColors? =
        prefs.getString(KEY_LAST_COLORS, null)?.let { runCatching { Json.decodeFromString(ScanColors.serializer(), it) }.getOrNull() }

    /**
     * Shows each color on the tree in turn and calibrates the drive levels and the color model
     * from the camera's blobs ([ColorCalibration], DECISIONS.md S16): a phase is [CAL_PHASE_NS]
     * long, and frames from its first [CAL_SETTLE_NS] are not used (the tree shows a frame up to
     * about 120 ms after it is sent). Auto white balance, where the camera has no fixed one, is
     * locked first.
     */
    private suspend fun calibrateColors(p: ScanGlPipeline, cam: ScanCamera, d: ScanLedDriver, start: ColorLevels): ColorCalibration.Result {
        _state.update { it.copy(calibrating = true, status = "Calibrating colors", calibrationWarning = null, error = null, message = null) }
        cam.lockWhiteBalance(true)
        val cal = ColorCalibration(start, TakeIo.BLOB_FIELDS)
        var from = Long.MAX_VALUE
        var until = Long.MIN_VALUE
        p.blobSink = { fb ->
            synchronized(cal) { if (fb.timestampNs in from..until) cal.onFrame(fb.blobs, fb.nWritten) }
        }
        try {
            while (true) {
                val ph = synchronized(cal) { cal.phase() } ?: break
                val frame = ByteArray(3 * d.ledCount)
                for (i in 0 until d.ledCount) frame[3 * i + ph.color] = ph.drive.toByte()
                d.idleFrame = frame
                val t = SystemClock.elapsedRealtimeNanos()
                synchronized(cal) {
                    from = t + CAL_SETTLE_NS
                    until = t + CAL_PHASE_NS
                }
                // Blobs reach the sink a few frames after their exposure.
                delay((CAL_PHASE_NS + CAL_READBACK_NS) / 1_000_000L)
                synchronized(cal) { cal.endPhase() }
            }
        } finally {
            p.blobSink = null
            d.idleFrame = null
        }
        val res = cal.result()
        event(
            "calibration",
            "levels ${res.levels} model ${res.model != null} samples ${res.samples.toList()} peaks ${res.medianPeaks.map { "%.0f".format(it) }} rounds ${res.rounds}"
        )
        _state.update { it.copy(calibrating = false, calibrationWarning = res.warning) }
        return res
    }

    fun stopScan() {
        scope.launch { stopScanInternal() }
    }

    /**
     * Pauses the scan: the tree stops playing the code (it shows the idle white, or the progress
     * while [setInspecting]) and frames are ignored until [resumeScan]. What was found so far stays.
     */
    fun pauseScan() {
        scope.launch {
            opMutex.withLock {
                if (!scanning || paused) return@withLock
                paused = true
                pauseStartNs = SystemClock.elapsedRealtimeNanos()
                driver?.pauseCode()
                event("scan", "pause")
                _state.update { it.copy(paused = true, status = "Paused", identifiedDots = emptyList(), hintDots = emptyList()) }
            }
        }
    }

    fun resumeScan() {
        scope.launch {
            opMutex.withLock {
                if (!scanning || !paused) return@withLock
                driver?.idleFrame = null
                val now = SystemClock.elapsedRealtimeNanos()
                pausedNs += now - pauseStartNs
                // The first resumed step goes out 20 ms from now and shows ~25 ms later; a frame
                // before that would credit the idle colors to the last step before the pause.
                framesFromNs = now + RESUME_SETTLE_NS
                paused = false
                driver?.resumeCode()
                event("scan", "resume")
                _state.update { it.copy(paused = false, inspecting = false, status = "Scanning") }
            }
        }
    }

    /**
     * While paused: shows on the tree which LEDs are localized (green), identified but not yet
     * localized (yellow) or not identified (red), so the user can see where to point next.
     */
    fun setInspecting(on: Boolean) {
        scope.launch {
            opMutex.withLock {
                val d = driver
                if (on && (!paused || d == null)) return@withLock
                val cov = live?.snapshot?.coverage
                d?.idleFrame = if (on) inspectFrame(d.ledCount, cov) else null
                _state.update { it.copy(inspecting = on) }
            }
        }
    }

    /** Scan time so far, without pauses. */
    private fun elapsedNs(now: Long): Long =
        now - scanStartNs - pausedNs - (if (paused) now - pauseStartNs else 0L)

    /** Runs [task] on the writer thread; drops it once the take is closing. */
    private fun submit(task: () -> Unit) {
        try {
            writer?.execute { runCatching(task).onFailure { Log.w(TAG, "write failed", it) } }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private suspend fun stopScanInternal() {
        opMutex.withLock {
            if (!scanning) return@withLock
            if (paused) pausedNs += SystemClock.elapsedRealtimeNanos() - pauseStartNs
            scanning = false
            paused = false
            _state.update { it.copy(finishing = true, paused = false, inspecting = false, status = "Finishing…") }
            val d = driver
            d?.idleFrame = null
            d?.stopCode()
            d?.stepListener = null
            d?.ledStates = null
            event("scan", "stop")
            val p = pipeline
            p?.detachSink()
            val sc = live
            live = null
            if (sc != null) withContext(Dispatchers.Default) { sc.finish() }
            val imuCounts = imu.stop()
            imu.grvListener = null
            val w = writer
            writer = null
            w?.execute {
                runCatching { blobWriter?.close() }
                runCatching { captureOut?.close() }
                runCatching { wledWriter?.close() }
            }
            w?.shutdown()
            withContext(Dispatchers.IO) { w?.awaitTermination(10, TimeUnit.SECONDS) }
            blobWriter = null
            captureOut = null
            wledWriter = null
            val durationSec = (SystemClock.elapsedRealtimeNanos() - scanStartNs) / 1e9
            val scanSec = (SystemClock.elapsedRealtimeNanos() - scanStartNs - pausedNs) / 1e9
            synchronized(this) {
                runCatching { eventsOut?.close() }
                eventsOut = null
            }
            val dir = takeDir
            val m = meta
            if (dir != null && m != null) {
                val summary =
                    buildJsonObject {
                        put("durationSec", durationSec)
                        put("scanningSec", scanSec)
                        put("captureResults", captureCount)
                        put("processedFrames", p?.processedFrames ?: 0)
                        put("ledSteps", d?.sentSteps ?: 0)
                        put("ledMaxLateMs", d?.maxLateMs ?: 0.0)
                        put("ledError", d?.error ?: "")
                        put("cameraError", camera?.error ?: "")
                        put("pipelineError", p?.error ?: "")
                        put(
                            "imuSamples",
                            buildJsonObject {
                                imuCounts.forEach { (k, v) -> put(k, v) }
                            }
                        )
                    }
                writeMeta(dir, JsonObject(m + ("summary" to summary)))
            }
            meta = null
            _state.update { it.copy(scanning = false, finishing = false, status = "Ready") }
            refreshTakes()
            if (sc != null) solve(sc, dir, _state.value.rescan)
        }
    }

    /**
     * Runs the 3D solve of a finished scan (together with the tree's earlier scans for a
     * [rescan]). With a raw recording, writes colorscan.json (decode stats, SfM-frame points,
     * tree alignment) and colorscan_cloud.json (tree-frame LedCloud) next to it.
     */
    private fun solve(sc: LiveColorScan, dir: File?, rescan: RescanTarget?) {
        // Keeps the process in the foreground while solving, in case the user switches apps.
        ScanSolveService.start(appContext)
        scope.launch {
            _state.update { it.copy(solving = true, result = null, message = null) }
            val result =
                try {
                    val stats = sc.stats()
                    val solved = sc.solve()
                    val r = solved.result
                    val cloud = solved.cloud
                    // The take's result files are for diagnosis: failing to write them must not
                    // lose the solve.
                    if (dir != null) {
                        runCatching { writeSolve(dir, stats, solved, rescan, sc.neighborSpacingM) }
                            .onFailure { Log.w(TAG, "writing the solve to ${dir.name}", it) }
                    }
                    val ledCount = stats["ledCount"] as Int
                    val height = cloud?.let { TreeSize.heightM(it) }
                    ScanResult(
                        cloud = cloud,
                        summary = r.summary(),
                        identified = stats["identifiedLeds"] as Int,
                        ledCount = ledCount,
                        notPlaced = (0 until ledCount).filter { it !in r.points },
                        treeHeightM = height,
                        keyframes = solved.keyframes,
                        rescan = rescan,
                        comparison = cloud?.let { ScanComparison.compare(rescan?.cloud, it) },
                        neighborSpacingM = sc.neighborSpacingM,
                        scanColors = ScanColors(settings.colors, settings.colorModel)
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "solve", t)
                    ScanResult(null, "3D solve failed: ${t.message}", 0, 0, emptyList(), null)
                } finally {
                    ScanSolveService.stop(appContext)
                }
            _state.update { it.copy(solving = false, result = result) }
            refreshTakes()
        }
    }

    private fun writeSolve(
        dir: File,
        stats: Map<String, Any>,
        solved: TreeSolve,
        rescan: RescanTarget?,
        neighborSpacingM: Double
    ) {
        val al = solved.alignment
        val extra =
            buildJsonObject {
                put("take", dir.name)
                if (rescan != null) {
                    put("rescanOf", rescan.treeId)
                    put("scansSolved", solved.keyframes.takes)
                }
                put(
                    "decode",
                    buildJsonObject {
                        stats.forEach { (k, v) ->
                            when (v) {
                                is Double -> put(k, v.takeIf { it.isFinite() })
                                is Number -> put(k, v)
                                is Boolean -> put(k, v)
                                else -> put(k, v.toString())
                            }
                        }
                    }
                )
                if (al != null) {
                    put(
                        "treeFrame",
                        buildJsonObject {
                            put("up", buildJsonArray { al.up.forEach { add(JsonPrimitive(it)) } })
                            put("upMethod", al.upMethod)
                            put("scaleMetersPerUnit", al.scale)
                            put("scaleMethod", al.scaleMethod)
                            put("neighborSpacingM", neighborSpacingM)
                        }
                    )
                }
                put(
                    "needViews",
                    buildJsonArray {
                        solved.keyframes.needViews.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                )
            }
        val json = prettyJson.encodeToString(JsonObject.serializer(), solved.result.toJson(extra))
        File(dir, "colorscan.json").writeText(json)
        solved.cloud?.let { cloud ->
            File(dir, "colorscan_cloud.json")
                .writeText(LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), cloud))
        }
    }

    /** Saves the solved tree as a new profile and makes it the active tree. */
    fun saveResult(name: String, heightM: Double? = null): TreeProfile? {
        val res = _state.value.result ?: return null
        val sized = TreeSize.resize(res.cloud ?: return null, res.neighborSpacingM, heightM)
        val cloud = sized.cloud
        val profile = treeProfileStore.saveProfile(name, cloud, res.keyframes, sized.neighborSpacingM, res.scanColors)
        if (res.rescan != null) treeProfileStore.requestRescan(null)
        _state.update {
            it.copy(
                result = null,
                message =
                "Saved \"${profile.name}\" (${cloud.measuredCount} measured, " +
                    "${cloud.interpolatedCount} interpolated)"
            )
        }
        return profile
    }

    /** A rescan: replaces the target tree's map with the joint solve. */
    fun updateRescannedTree(heightM: Double? = null): TreeProfile? {
        val res = _state.value.result ?: return null
        val target = res.rescan ?: return null
        val kfs = res.keyframes ?: return null
        val sized = TreeSize.resize(res.cloud ?: return null, res.neighborSpacingM, heightM)
        val cloud = sized.cloud
        val profile = treeProfileStore.updateFromRescan(target.treeId, cloud, kfs, sized.neighborSpacingM, res.scanColors) ?: return null
        treeProfileStore.requestRescan(null)
        _state.update {
            it.copy(
                result = null,
                message =
                "Updated \"${profile.name}\": ${cloud.measuredCount} LEDs measured " +
                    "(was ${target.measured}) from ${kfs.takes} scans"
            )
        }
        return profile
    }

    fun discardResult() {
        _state.update { it.copy(result = null) }
    }

    private fun event(type: String, detail: String) {
        val t = SystemClock.elapsedRealtimeNanos()
        Log.i(TAG, "event $type: $detail")
        synchronized(this) {
            eventsOut?.let {
                runCatching {
                    it.write("$t,$type,\"${detail.replace("\"", "'")}\"\n")
                    it.flush()
                }
            }
        }
    }

    // ------------------------------------------------------------------ capture results

    private fun onCaptureResult(r: TotalCaptureResult) {
        firstResult?.invoke()
        val ts = (r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return) + cameraClockOffsetNs
        if (lastResultNs > 0 && ts > lastResultNs) {
            val inst = 1e9 / (ts - lastResultNs)
            camFpsEma = if (camFpsEma == 0.0) inst else 0.95 * camFpsEma + 0.05 * inst
        }
        lastResultNs = ts
        live?.onCaptureResult(r)
        if (!scanning || captureOut == null) return
        captureCount++
        val line = captureLine(r, ts)
        submit { captureOut?.write(line) }
    }

    private fun captureLine(r: TotalCaptureResult, ts: Long): String {
        val gains = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val intr = r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)
        val crop = r.get(CaptureResult.SCALER_CROP_REGION)
        fun f(x: Any?) = x?.toString() ?: ""
        return listOf(
            ts, r.frameNumber,
            f(
                r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            ),
            f(r.get(CaptureResult.SENSOR_SENSITIVITY)),
            f(
                r.get(CaptureResult.SENSOR_FRAME_DURATION)
            ),
            f(r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)),
            f(
                r.get(CaptureResult.LENS_FOCUS_DISTANCE)
            ),
            f(r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)),
            f(r.get(CaptureResult.CONTROL_AE_MODE)), f(r.get(CaptureResult.CONTROL_AE_STATE)),
            f(r.get(CaptureResult.CONTROL_AF_STATE)), f(r.get(CaptureResult.CONTROL_AWB_STATE)),
            f(r.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)),
            f(gains?.red), f(gains?.greenEven), f(gains?.greenOdd), f(gains?.blue),
            f(
                intr?.getOrNull(0)
            ),
            f(
                intr?.getOrNull(1)
            ),
            f(intr?.getOrNull(2)), f(intr?.getOrNull(3)), f(intr?.getOrNull(4)),
            f(crop?.left), f(crop?.top), f(crop?.width()), f(crop?.height())
        ).joinToString(",") + "\n"
    }

    // ------------------------------------------------------------------ stats

    private fun startStats() {
        statsJob?.cancel()
        statsJob =
            scope.launch {
                while (isActive) {
                    val p = pipeline
                    val now = SystemClock.elapsedRealtimeNanos()
                    val procCount = p?.processedFrames ?: 0L
                    val procFps = if (lastStatsNs >
                        0
                    ) {
                        (procCount - lastProcCount) * 1e9 / (now - lastStatsNs)
                    } else {
                        0.0
                    }
                    lastProcCount = procCount
                    lastStatsNs = now
                    val snap = live?.snapshot
                    val identified = ArrayList<ScanDot>()
                    val hints = ArrayList<ScanDot>()
                    if (snap != null && p != null && !paused) {
                        for (k in 0 until snap.identifiedUv.size / 2) {
                            val led = snap.identifiedLeds.getOrElse(k) { -1 }
                            identified.add(
                                toPortrait(
                                    p,
                                    snap.identifiedUv[2 * k],
                                    snap.identifiedUv[2 * k + 1],
                                    4f,
                                    if (led >= 0) snap.coverage.getOrElse(led) { -1 }.toInt() else -1
                                )
                            )
                        }
                        for (k in 0 until snap.hints.size / 3) {
                            val u = snap.hints[3 * k]
                            val v = snap.hints[3 * k + 1]
                            if (u < 0 || v < 0 || u > p.width || v > p.height) continue
                            hints.add(toPortrait(p, u, v, snap.hints[3 * k + 2]))
                        }
                    }
                    val d = driver
                    val err = p?.error ?: camera?.error ?: d?.error
                    _state.update {
                        it.copy(
                            elapsedSec = if (scanning) elapsedNs(now) / 1e9 else 0.0,
                            camFps = camFpsEma,
                            procFps = procFps,
                            procMs = p?.lastProcMs ?: 0f,
                            blobs = p?.latest?.nWritten ?: 0,
                            ledSteps = d?.sentSteps ?: 0,
                            ledMaxLateMs = d?.maxLateMs ?: 0.0,
                            live = snap,
                            identifiedDots = identified,
                            hintDots = hints,
                            error = it.error ?: err ?: snap?.error
                        )
                    }
                    delay(200)
                }
            }
    }

    /** Sensor pixel -> portrait preview coordinates (the preview is the sensor image rotated). */
    private fun toPortrait(p: ScanGlPipeline, u: Float, v: Float, size: Float, state: Int = -1): ScanDot {
        val rot270 = p.sensorOrientation == 270
        return ScanDot(
            x = if (rot270) v / p.height else 1f - v / p.height,
            y = if (rot270) 1f - u / p.width else u / p.width,
            size = size,
            state = state
        )
    }

    // ------------------------------------------------------------------ files

    fun refreshTakes() {
        scope.launch(Dispatchers.IO) {
            val list =
                takesDir.listFiles()?.filter {
                    it.isDirectory
                }?.sortedByDescending { it.name }?.map { dir ->
                    val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    val dur =
                        runCatching {
                            val j = Json.parseToJsonElement(
                                File(dir, "meta.json").readText()
                            ).jsonObject
                            (
                                j["summary"]?.jsonObject?.get(
                                    "durationSec"
                                ) as? JsonPrimitive
                                )?.content?.toDouble()
                        }.getOrNull()
                    ScanTakeInfo(dir.name, size, dur)
                }.orEmpty()
            _state.update { it.copy(takes = list) }
        }
    }

    fun deleteTake(name: String) {
        scope.launch(Dispatchers.IO) {
            if (scanning && takeDir?.name == name) return@launch
            File(takesDir, name).deleteRecursively()
            refreshTakes()
        }
    }

    private suspend fun fetchWledJson(): Map<String, JsonElement> {
        val client = wledRepository.currentClient() ?: return emptyMap()
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, path) in listOf(
            "info" to "/json/info",
            "state" to "/json/state",
            "cfg" to "/json/cfg"
        )) {
            val raw =
                withContext(Dispatchers.IO) { client.fetchRawJson(path) }.getOrNull() ?: continue
            out[key] = runCatching { Json.parseToJsonElement(raw) }.getOrElse { JsonPrimitive(raw) }
        }
        return out
    }

    private fun buildMeta(
        name: String,
        cam: ScanCamera,
        st: ConnectionState.Connected,
        wledJson: Map<String, JsonElement>,
        rescan: RescanTarget?
    ): JsonObject {
        val ch = cam.characteristics
        val intr = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pixel = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        return buildJsonObject {
            put("schema", "x3dled-take-v1")
            put("name", name)
            if (rescan != null) {
                put(
                    "rescanOf",
                    buildJsonObject {
                        put("treeId", rescan.treeId)
                        put("name", rescan.name)
                        put("scans", rescan.scans)
                    }
                )
            }
            put("startElapsedNs", scanStartNs)
            put("startWallMs", System.currentTimeMillis())
            put(
                "device",
                buildJsonObject {
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("sdk", Build.VERSION.SDK_INT)
                }
            )
            put("settings", Json.encodeToJsonElement(ColorScanSettings.serializer(), settings))
            calibration?.let { c ->
                put(
                    "calibration",
                    buildJsonObject {
                        put("samples", buildJsonArray { c.samples.forEach { add(JsonPrimitive(it)) } })
                        put("medianBlurPeaks", buildJsonArray { c.medianPeaks.forEach { add(JsonPrimitive(it.takeIf { v -> v.isFinite() })) } })
                        put("rounds", c.rounds)
                        put("fittedModel", c.model != null)
                        c.warning?.let { put("warning", it) }
                    }
                )
            }
            // The LED code the take was sent with (replay picks the decoder by it).
            put("code", ColorCodePattern.schemeFor(settings.code, st.info.ledCount))
            put(
                "camera",
                buildJsonObject {
                    put("id", cam.cameraId)
                    put("streamWidth", settings.streamWidth)
                    put("streamHeight", settings.streamHeight)
                    put("fps", settings.fps)
                    put("sensorOrientation", ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: -1)
                    put(
                        "timestampSource",
                        ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ?: -1
                    )
                    // Added to every camera timestamp in the take (0 for a REALTIME clock).
                    put("clockOffsetNs", cameraClockOffsetNs)
                    put("warnings", buildJsonArray { _state.value.cameraWarnings.forEach { add(JsonPrimitive(it)) } })
                    put(
                        "activeArray",
                        "${active?.left},${active?.top},${active?.width()},${active?.height()}"
                    )
                    put("pixelArray", "${pixel?.width}x${pixel?.height}")
                    put(
                        "intrinsicCalibration",
                        buildJsonArray {
                            intr?.forEach { add(JsonPrimitive(it)) }
                        }
                    )
                    put(
                        "distortion",
                        buildJsonArray {
                            if (Build.VERSION.SDK_INT >= 28) {
                                ch.get(CameraCharacteristics.LENS_DISTORTION)?.forEach {
                                    add(JsonPrimitive(it))
                                }
                            }
                        }
                    )
                }
            )
            put(
                "wled",
                buildJsonObject {
                    put("host", st.device.host)
                    put("ddpPort", st.device.ddpPort)
                    put("ledCount", st.info.ledCount)
                    wledJson.forEach { (k, v) -> put(k, v) }
                }
            )
            put("imu", buildJsonObject { imu.describe().forEach { (k, v) -> put(k, v) } })
            put(
                "files",
                buildJsonObject {
                    put("blobs", "blobs.bin (TakeIo)")
                    put(
                        "blobFields",
                        buildJsonArray {
                            TakeIo.BLOB_FIELDS.forEach { add(JsonPrimitive(it)) }
                        }
                    )
                    put("wled", "wled.bin (TakeIo)")
                    put("capture", "capture.csv")
                    put("imu", "imu.csv")
                    put("events", "events.csv")
                    put(
                        "colorscan",
                        "colorscan.json (decode stats + 3D solve), colorscan_cloud.json (tree map)"
                    )
                }
            )
        }
    }

    private fun writeMeta(dir: File, obj: JsonObject) {
        File(dir, "meta.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), obj))
    }

    fun release() {
        scope.launch {
            if (scanning) stopScanInternal()
            opMutex.withLock {
                statsJob?.cancel()
                stopLedDriver()
                camera?.release()
                camera = null
                pipeline?.release()
                pipeline = null
                _state.update { it.copy(previewing = false, status = "Camera closed") }
            }
            scope.cancel()
        }
    }

    companion object {
        /**
         * The tree's progress frame for Inspect: localized LEDs green, identified ones yellow,
         * the rest red (as on the Trees page's "Show on tree": found green, not found red).
         */
        fun inspectFrame(ledCount: Int, coverage: ByteArray?): ByteArray {
            val rgb = ByteArray(3 * ledCount)
            for (i in 0 until ledCount) {
                val c = when (coverage?.getOrNull(i)?.toInt()) {
                    ColorScanSession.CAPTURED -> INSPECT_LOCALIZED
                    ColorScanSession.WEAK -> INSPECT_PARTIAL
                    else -> INSPECT_UNSEEN
                }
                for (k in 0 until 3) rgb[3 * i + k] = c[k].toByte()
            }
            return rgb
        }

        private val INSPECT_LOCALIZED = intArrayOf(0, 200, 30)
        private val INSPECT_PARTIAL = intArrayOf(230, 150, 0)
        private val INSPECT_UNSEEN = intArrayOf(230, 20, 0)

        private const val TAG = "ScanController"
        private const val RESUME_SETTLE_NS = 150_000_000L
        private const val KEY_LAST_COLORS = "last_scan_colors"
        private const val CAL_PHASE_NS = 500_000_000L
        private const val CAL_SETTLE_NS = 200_000_000L
        private const val CAL_READBACK_NS = 120_000_000L
        private const val KEY_KEEP_RAW = "keepRawRecording"
        private val prettyJson = Json { prettyPrint = true }
    }
}
