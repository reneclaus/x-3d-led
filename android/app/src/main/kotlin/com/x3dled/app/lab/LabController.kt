package com.x3dled.app.lab

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.ConnectionState
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.lab.LabExposureMode
import com.x3dled.core.lab.LabLedPattern
import com.x3dled.core.lab.LabRecordIo
import com.x3dled.core.lab.LabSettings
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A detected blob mapped to the portrait preview (0..1 coordinates) for the overlay. */
data class LabBlobDot(val x: Float, val y: Float, val r: Float, val g: Float, val b: Float, val size: Float)

data class LabRecordingInfo(val name: String, val sizeBytes: Long, val durationSec: Double?)

data class LabUiState(
    val status: String = "Camera closed",
    val error: String? = null,
    val previewing: Boolean = false,
    val recording: Boolean = false,
    val saving: Boolean = false,
    val recordingName: String? = null,
    val elapsedSec: Double = 0.0,
    val camFps: Double = 0.0,
    val procFps: Double = 0.0,
    val procMs: Float = 0f,
    val blobs: Int = 0,
    val blobsDetected: Int = 0,
    val exposureUs: Double = 0.0,
    val iso: Int = 0,
    val focusM: Double? = null,
    val encodedFrames: Long = 0,
    val ledSteps: Long = 0,
    val ledHz: Double = 0.0,
    val ledPattern: String = "",
    val ledMaxLateMs: Double = 0.0,
    val wledLabel: String? = null,
    val dots: List<LabBlobDot> = emptyList(),
    val recordings: List<LabRecordingInfo> = emptyList(),
    val message: String? = null,
    val distanceTag: String? = null,
    /** Live colour-scan numbers while a colour-scan take records (null otherwise). */
    val scan: LiveColorScan.Snapshot? = null,
    /** Latest frame's identified blobs, portrait 0..1 coordinates. */
    val scanDots: List<LabBlobDot> = emptyList(),
    /** Where not-yet-captured LEDs should be (portrait 0..1; size = radius in sensor px). */
    val scanHints: List<LabBlobDot> = emptyList(),
    /** The 3D solve of the last colour-scan take is running. */
    val solving: Boolean = false,
    /** Take whose solved tree cloud can be saved as a tree profile. */
    val solvedTake: String? = null
)

/**
 * Orchestrates the capture lab: Camera2 -> [LabGlPipeline] (blobs, video, preview), IMU logging,
 * the WLED pattern driver, and the on-disk recording (see tools/lab/README.md).
 */
class LabController(
    private val appContext: Context,
    private val wledRepository: WledRepository,
    private val treeProfileStore: TreeProfileStore? = null
) {
    /** Own scope so [release] still runs after the owning ViewModel's scope is cancelled. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(LabUiState())
    val state: StateFlow<LabUiState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private var pipeline: LabGlPipeline? = null
    private var camera: LabCameraController? = null
    private var driver: LabLedDriver? = null
    private val imu = LabImuRecorder(appContext)
    private var statsJob: Job? = null
    private var sweepJob: Job? = null

    @Volatile private var settings = LabSettings()

    // Recording state.
    private var recDir: File? = null
    private var recStartNs = 0L
    private var writer: ExecutorService? = null
    private var blobWriter: LabRecordIo.BlobWriter? = null
    private var wledWriter: LabRecordIo.WledWriter? = null
    private var captureOut: BufferedWriter? = null
    private var eventsOut: BufferedWriter? = null
    @Volatile private var encoder: LabVideoEncoder? = null
    private var meta: JsonObject? = null

    @Volatile private var recording = false

    @Volatile private var scan: LiveColorScan? = null

    @Volatile private var captureCount = 0L

    // Live stats from capture results.
    @Volatile private var lastResultNs = 0L

    @Volatile private var camFpsEma = 0.0

    @Volatile private var lastExposureNs = 0L

    @Volatile private var lastIso = 0

    @Volatile private var lastFocusDiopters: Float? = null
    private var lastProcCount = 0L
    private var lastStatsNs = 0L

    val rootDir: File get() = File(appContext.filesDir, "lab").apply { mkdirs() }

    // ------------------------------------------------------------------ preview

    fun startPreview(newSettings: LabSettings) {
        settings = newSettings
        scope.launch(Dispatchers.Default) {
            opMutex.withLock {
                if (_state.value.previewing) return@withLock
                try {
                    val p = pipeline ?: LabGlPipeline(1920, 1080).also {
                        it.start()
                        pipeline = it
                    }
                    p.blobThreshold = settings.blobThreshold
                    p.previewGain = previewGain
                    pendingPreview?.let { (sf, pw, ph) -> p.setPreviewSurface(sf, pw, ph) }
                    val cam = camera ?: newCameraController().also { camera = it }
                    cam.resultListener = { onCaptureResult(it) }
                    p.sensorOrientation = cam.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    _state.update { it.copy(status = "Opening camera…", error = null) }
                    val err = openCamera(cam, p, settings, aeLocked = false)
                    if (err != null) {
                        _state.update { it.copy(status = "Camera error", error = err) }
                        return@withLock
                    }
                    startLedDriver()
                    _state.update { it.copy(previewing = true, status = "Previewing") }
                    startStats()
                    refreshRecordings()
                } catch (t: Throwable) {
                    Log.e(TAG, "startPreview", t)
                    _state.update { it.copy(status = "Error", error = t.message) }
                }
            }
        }
    }

    /** The camera list is briefly empty while the camera service restarts (e.g. after a reinstall). */
    private suspend fun newCameraController(): LabCameraController {
        val mgr = appContext.getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        repeat(20) {
            if (mgr.cameraIdList.isNotEmpty()) return@repeat
            _state.update { it.copy(status = "Waiting for camera service…") }
            kotlinx.coroutines.delay(500)
        }
        return LabCameraController(appContext) { t, d -> event(t, d) }
    }

    private suspend fun openCamera(
        cam: LabCameraController,
        p: LabGlPipeline,
        s: LabSettings,
        aeLocked: Boolean,
        encoderSurface: android.view.Surface? = null
    ): String? {
        val done = kotlinx.coroutines.CompletableDeferred<String?>()
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "openCamera ${s.cameraMode} start")
        // The first capture result also proves the session is running, in case the configure
        // callback is late.
        firstResult = { done.complete(null) }
        cam.open(listOfNotNull(p.cameraSurface, encoderSurface), s, aeLocked) {
            Log.i(TAG, "openCamera onReady(${it ?: "ok"}) after ${SystemClock.elapsedRealtime() - t0} ms")
            done.complete(it)
        }
        // done carries null for success, and withTimeoutOrNull's own null means timeout: map
        // success to "" inside the timeout so the two can't be confused.
        val res = (kotlinx.coroutines.withTimeoutOrNull(15_000) { done.await() ?: "" } ?: "Camera open timed out")
            .ifEmpty { null }
        firstResult = null
        Log.i(TAG, "openCamera ${s.cameraMode} -> ${res ?: "ok"} in ${SystemClock.elapsedRealtime() - t0} ms")
        return res
    }

    fun stopPreview() {
        scope.launch(Dispatchers.Default) {
            if (recording) stopRecordingInternal()
            opMutex.withLock {
                statsJob?.cancel()
                camera?.close()
                stopLedDriver()
                _state.update { it.copy(previewing = false, status = "Camera closed") }
            }
        }
    }

    /** Applies changed settings; reopens the session when the camera mode changed. */
    fun updateSettings(newSettings: LabSettings) {
        val old = settings
        settings = newSettings
        pipeline?.blobThreshold = newSettings.blobThreshold
        driver?.idleSettings = newSettings
        driver?.idlePattern = if (newSettings.aimLights) LabLedPattern.STATIC_WHITE else LabLedPattern.OFF
        if (!_state.value.previewing || recording) return
        scope.launch(Dispatchers.Default) {
            opMutex.withLock {
                val cam = camera ?: return@withLock
                val p = pipeline ?: return@withLock
                if (old.cameraMode != newSettings.cameraMode) {
                    _state.update { it.copy(status = "Switching to ${newSettings.cameraMode.label}…") }
                    val err = openCamera(cam, p, newSettings, aeLocked = false)
                    _state.update { it.copy(status = if (err == null) "Previewing" else "Camera error", error = err) }
                } else {
                    cam.apply(newSettings, aeLocked = false)
                }
            }
        }
    }

    fun setPreviewSurface(surface: android.view.Surface?, w: Int, h: Int) {
        pipeline?.setPreviewSurface(surface, w, h)
        pendingPreview = if (surface != null) Triple(surface, w, h) else null
    }

    private var pendingPreview: Triple<android.view.Surface, Int, Int>? = null

    @Volatile private var previewGain = 4f

    fun setPreviewGain(gain: Float) {
        previewGain = gain
        pipeline?.previewGain = gain
    }

    private fun startLedDriver() {
        val st = wledRepository.connectionState.value
        if (st !is ConnectionState.Connected || st.device.isDemo) {
            _state.update { it.copy(wledLabel = null) }
            return
        }
        if (driver == null) {
            val client = wledRepository.currentClient()
            scope.launch(Dispatchers.IO) { client?.enableLiveStream() }
            driver =
                LabLedDriver(st.device.host, st.device.ddpPort, st.info.ledCount) { t, d -> event(t, d) }.also {
                    it.idleSettings = settings
                    it.idlePattern = if (settings.aimLights) LabLedPattern.STATIC_WHITE else LabLedPattern.OFF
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

    // ------------------------------------------------------------------ recording

    fun startRecording() {
        scope.launch(Dispatchers.Default) {
            opMutex.withLock {
                if (recording || !_state.value.previewing) return@withLock
                try {
                    startRecordingInternal()
                } catch (t: Throwable) {
                    Log.e(TAG, "startRecording", t)
                    _state.update { it.copy(error = "Start failed: ${t.message}") }
                }
            }
        }
    }

    private suspend fun startRecordingInternal() {
        val s = settings
        val p = pipeline ?: return
        val cam = camera ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "lab_${stamp}_${s.presetId}"
        val dir = File(rootDir, name).apply { mkdirs() }
        recDir = dir
        scan = null
        recStartNs = SystemClock.elapsedRealtimeNanos()
        captureCount = 0
        val w = Executors.newSingleThreadExecutor { Thread(it, "LabWriter") }
        writer = w
        eventsOut = File(dir, "events.csv").bufferedWriter().also { it.write("tNs,type,detail\n") }
        captureOut =
            File(dir, "capture.csv").bufferedWriter().also {
                it.write(
                    "tNs,frameNumber,exposureNs,iso,frameDurationNs,rollingShutterSkewNs,focusDiopters," +
                        "oisMode,aeMode,aeState,afState,awbState,evComp,gainR,gainGe,gainGo,gainB," +
                        "fx,fy,cx,cy,skew,cropX,cropY,cropW,cropH\n"
                )
            }
        blobWriter = LabRecordIo.BlobWriter(File(dir, "blobs.bin"), p.width, p.height)

        // Video: the encoder becomes a second camera output, so the session is rebuilt with it.
        var enc: LabVideoEncoder? = null
        if (s.recordVideo) {
            val videoFile = File(dir, "video.mp4")
            enc =
                try {
                    LabVideoEncoder(
                        videoFile, p.width, p.height,
                        fps = s.cameraMode.fps,
                        bitrateMbps = s.videoBitrateMbps,
                        orientationHint = cam.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    )
                } catch (t: Throwable) {
                    event("video", "encoder failed: ${t.message}")
                    null
                }
            if (enc != null) {
                val err = openCamera(cam, p, s, aeLocked = false, encoderSurface = enc.inputSurface)
                if (err != null) {
                    event("video", "camera could not feed the encoder ($err); recording without video")
                    withContext(Dispatchers.IO) { enc.finish() }
                    videoFile.delete()
                    enc = null
                    openCamera(cam, p, s, aeLocked = false)
                }
                delay(VIDEO_SESSION_SETTLE_MS)
            }
        }
        encoder = enc

        // Lock exposure for the take (auto modes settle during the preview).
        if (s.exposureMode == LabExposureMode.AUTO_EV_LOCK) {
            cam.apply(s, aeLocked = true)
            event("camera", "AE locked at exposure ${lastExposureNs / 1000} us iso $lastIso")
        }
        val wledJson = fetchWledJson()
        meta = buildMeta(name, s, cam, wledJson)
        writeMeta(dir, meta!!)

        val st0 = wledRepository.connectionState.value
        if (s.colorScan && driver != null && st0 is ConnectionState.Connected) {
            scan = LiveColorScan(st0.info.ledCount, cam.characteristics, p.width, p.height, s.cameraMode.fps.toDouble())
            event("colorscan", "live decode on")
        } else if (s.colorScan) {
            event("colorscan", "no WLED connected: live decode off")
        }
        p.blobSink = { fb ->
            scan?.onFrame(fb)
            submit {
                blobWriter?.write(
                    fb.timestampNs, fb.frameSeq, fb.nWritten, fb.nDetected,
                    if (encoder != null) LabRecordIo.FLAG_ENCODED else 0, fb.procMs, fb.blobs
                )
            }
        }
        imu.grvListener = scan?.let { sc -> sc::onGameRotationVector }
        imu.start(File(dir, "imu.csv"))
        recording = true

        val d = driver
        val st = wledRepository.connectionState.value
        if (d != null && st is ConnectionState.Connected) {
            val ww = LabRecordIo.WledWriter(File(dir, "wled.bin"), st.info.ledCount)
            wledWriter = ww
            d.stepListener = scan?.let { sc -> sc::onStepSent }
            d.startSchedule(s, ww) {
                scope.launch {
                    delay(400)
                    stopRecording(onlyIf = name)
                }
            }
        } else {
            event("led", "no WLED connected: camera-only take")
            val total = s.ledSegments.takeIf { segs -> segs.all { it.durationSec != null } }?.sumOf { it.durationSec!! }
            if (total != null) {
                scope.launch {
                    delay((total * 1000).toLong() + 400)
                    stopRecording(onlyIf = name)
                }
            }
        }
        if (s.exposureSweep.isNotEmpty() && s.exposureMode == LabExposureMode.MANUAL) {
            sweepJob =
                scope.launch(Dispatchers.Default) {
                    for (stepItem in s.exposureSweep) {
                        cam.apply(s, aeLocked = false, exposureUs = stepItem.exposureUs, iso = stepItem.iso)
                        event("exposure", "${stepItem.exposureUs} us iso ${stepItem.iso}")
                        delay((stepItem.durationSec * 1000).toLong())
                    }
                }
        }
        event("recording", "start $name")
        _state.update {
            it.copy(recording = true, recordingName = name, status = "Recording", message = null, error = null)
        }
    }

    /** Stops the current take; with [onlyIf], only when that take is still the one recording. */
    fun stopRecording(onlyIf: String? = null) {
        scope.launch(Dispatchers.Default) { stopRecordingInternal(onlyIf) }
    }

    /** Runs [task] on the writer thread; drops it once the take is closing. */
    private fun submit(task: () -> Unit) {
        try {
            writer?.execute { runCatching(task).onFailure { Log.w(TAG, "write failed", it) } }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private suspend fun stopRecordingInternal(onlyIf: String? = null) {
        opMutex.withLock {
            if (!recording) return@withLock
            if (onlyIf != null && _state.value.recordingName != onlyIf) return@withLock
            recording = false
            _state.update { it.copy(saving = true, status = "Saving…") }
            sweepJob?.cancel()
            driver?.stopSchedule()
            driver?.stepListener = null
            event("recording", "stop")
            val p = pipeline
            p?.detachSink()
            val sc = scan
            scan = null
            if (sc != null) withContext(Dispatchers.Default) { sc.finish() }
            val enc = encoder
            encoder = null
            if (enc != null) {
                // Drop the encoder from the session before ending its stream.
                val cam = camera
                if (cam != null && p != null) {
                    openCamera(cam, p, settings, aeLocked = false)?.let { event("camera", "preview reopen failed: $it") }
                }
                withContext(Dispatchers.IO) { enc.finish() }
            }
            val imuCounts = imu.stop()
            imu.grvListener = null
            val w = writer
            writer = null
            val dir = recDir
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
            val durationSec = (SystemClock.elapsedRealtimeNanos() - recStartNs) / 1e9
            synchronized(this) {
                runCatching { eventsOut?.close() }
                eventsOut = null
            }
            val m = meta
            if (dir != null && m != null) {
                val summary =
                    buildJsonObject {
                        put("durationSec", durationSec)
                        put("captureResults", captureCount)
                        put("processedFrames", p?.processedFrames ?: 0)
                        put("videoFramesWritten", enc?.writtenFrames ?: 0)
                        put("videoError", enc?.error ?: "")
                        put("ledSteps", driver?.sentSteps ?: 0)
                        put("ledMaxLateMs", driver?.maxLateMs ?: 0.0)
                        put("ledError", driver?.error ?: "")
                        put("cameraError", camera?.error ?: "")
                        put("pipelineError", p?.error ?: "")
                        put("imuSamples", buildJsonObject { imuCounts.forEach { (k, v) -> put(k, v) } })
                    }
                writeMeta(dir, JsonObject(m + ("summary" to summary)))
            }
            if (settings.exposureMode == LabExposureMode.AUTO_EV_LOCK) camera?.apply(settings, aeLocked = false)
            val size = dir?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
            _state.update {
                it.copy(
                    recording = false,
                    saving = false,
                    status = "Previewing",
                    message = "Saved ${dir?.name} (${size / (1024 * 1024)} MB, ${"%.0f".format(durationSec)} s)"
                )
            }
            refreshRecordings()
            if (sc != null && dir != null) solveColorScan(sc, dir)
        }
    }

    @Volatile private var solvedCloud: LedCloud? = null

    /**
     * Runs the 3D solve of a finished colour-scan take: colorscan.json (decode stats, SfM-frame
     * points, tree alignment) and colorscan_cloud.json (tree-frame LedCloud) in the take folder.
     */
    private fun solveColorScan(sc: LiveColorScan, dir: File) {
        scope.launch(Dispatchers.Default) {
            _state.update { it.copy(solving = true, solvedTake = null, message = "Solving 3D…") }
            solvedCloud = null
            var solvedName: String? = null
            val msg =
                try {
                    val stats = sc.stats()
                    val solved = sc.solve()
                    val r = solved.result
                    val al = solved.alignment
                    val extra =
                        buildJsonObject {
                            put("take", dir.name)
                            put(
                                "decode",
                                buildJsonObject {
                                    stats.forEach { (k, v) ->
                                        when (v) {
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
                                        put("scaleMetresPerUnit", al.scale)
                                        put("scaleMethod", al.scaleMethod)
                                    }
                                )
                            }
                        }
                    File(dir, "colorscan.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), r.toJson(extra)))
                    val cloud = solved.cloud
                    var heightText = ""
                    if (cloud != null) {
                        File(dir, "colorscan_cloud.json").writeText(
                            LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), cloud)
                        )
                        solvedCloud = cloud
                        solvedName = dir.name
                        val zs = cloud.leds.filter { it.status == LedStatus.MEASURED }.map { it.z }.sorted()
                        if (zs.isNotEmpty()) heightText = " Tree height ≈ %.2f m.".format(zs[(zs.size * 0.99).toInt().coerceAtMost(zs.size - 1)])
                    }
                    event("colorscan", r.summary() + (al?.let { " up ${it.upMethod}, scale ${it.scaleMethod}" } ?: ""))
                    val missing = (0 until (stats["ledCount"] as Int)).filter { it !in r.points }
                    val missingText =
                        if (missing.isEmpty()) "" else " Not placed: ${missing.size} (${missing.take(20).joinToString(", ")}${if (missing.size > 20) ", …" else ""})."
                    "Identified ${stats["identifiedLeds"]}/${stats["ledCount"]} LEDs. ${r.summary()}.$missingText$heightText"
                } catch (t: Throwable) {
                    Log.e(TAG, "solve", t)
                    "3D solve failed: ${t.message}"
                }
            _state.update { it.copy(solving = false, solvedTake = solvedName, message = msg) }
            refreshRecordings()
        }
    }

    /** Saves the last solved colour scan as a new tree profile (Trees tab). */
    fun saveSolvedAsProfile() {
        val cloud = solvedCloud ?: return
        val store = treeProfileStore ?: return
        val name = "Colour scan " + SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date())
        scope.launch(Dispatchers.IO) {
            val p = store.saveProfile(name, cloud)
            solvedCloud = null
            _state.update {
                it.copy(
                    solvedTake = null,
                    message = "Saved tree profile \"${p.name}\" (${cloud.measuredCount} measured, ${cloud.interpolatedCount} interpolated)"
                )
            }
        }
    }

    fun mark(type: String, detail: String) {
        event(type, detail)
        if (type == "distance") _state.update { it.copy(distanceTag = detail) }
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

    @Volatile private var firstResult: (() -> Unit)? = null

    private fun onCaptureResult(r: TotalCaptureResult) {
        firstResult?.invoke()
        val ts = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        if (lastResultNs > 0 && ts > lastResultNs) {
            val inst = 1e9 / (ts - lastResultNs)
            camFpsEma = if (camFpsEma == 0.0) inst else 0.95 * camFpsEma + 0.05 * inst
        }
        lastResultNs = ts
        lastExposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        lastIso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        lastFocusDiopters = r.get(CaptureResult.LENS_FOCUS_DISTANCE)
        scan?.onCaptureResult(r)
        if (!recording) return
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
            ts, r.frameNumber, f(r.get(CaptureResult.SENSOR_EXPOSURE_TIME)), f(r.get(CaptureResult.SENSOR_SENSITIVITY)),
            f(r.get(CaptureResult.SENSOR_FRAME_DURATION)), f(r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)),
            f(r.get(CaptureResult.LENS_FOCUS_DISTANCE)), f(r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)),
            f(r.get(CaptureResult.CONTROL_AE_MODE)), f(r.get(CaptureResult.CONTROL_AE_STATE)),
            f(r.get(CaptureResult.CONTROL_AF_STATE)), f(r.get(CaptureResult.CONTROL_AWB_STATE)),
            f(r.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)),
            f(gains?.red), f(gains?.greenEven), f(gains?.greenOdd), f(gains?.blue),
            f(intr?.getOrNull(0)), f(intr?.getOrNull(1)), f(intr?.getOrNull(2)), f(intr?.getOrNull(3)), f(intr?.getOrNull(4)),
            f(crop?.left), f(crop?.top), f(crop?.width()), f(crop?.height())
        ).joinToString(",") + "\n"
    }

    // ------------------------------------------------------------------ stats

    private fun startStats() {
        statsJob?.cancel()
        statsJob =
            scope.launch(Dispatchers.Default) {
                while (isActive) {
                    val p = pipeline
                    val now = SystemClock.elapsedRealtimeNanos()
                    val procCount = p?.processedFrames ?: 0L
                    val procFps =
                        if (lastStatsNs > 0) (procCount - lastProcCount) * 1e9 / (now - lastStatsNs) else 0.0
                    lastProcCount = procCount
                    lastStatsNs = now
                    val fb = p?.latest
                    val dots = ArrayList<LabBlobDot>()
                    if (fb != null) {
                        val fpb = LabRecordIo.FLOATS_PER_BLOB
                        val pw = p?.width ?: 1920
                        val ph = p?.height ?: 1080
                        val rot270 = p?.sensorOrientation == 270
                        val n = minOf(fb.nWritten, 800)
                        for (i in 0 until n) {
                            val o = i * fpb
                            val u = fb.blobs[o]
                            val v = fb.blobs[o + 1]
                            val r = fb.blobs[o + 5]
                            val g = fb.blobs[o + 6]
                            val b = fb.blobs[o + 7]
                            val m = maxOf(r, g, b, 1f)
                            dots.add(
                                LabBlobDot(
                                    x = if (rot270) v / ph else 1f - v / ph,
                                    y = if (rot270) 1f - u / pw else u / pw,
                                    r = r / m, g = g / m, b = b / m,
                                    size = fb.blobs[o + 8]
                                )
                            )
                        }
                    }
                    val sc = scan
                    val snap = sc?.snapshot
                    val scanDots = ArrayList<LabBlobDot>()
                    val scanHints = ArrayList<LabBlobDot>()
                    if (snap != null) {
                        val pw = p?.width ?: 1920
                        val ph = p?.height ?: 1080
                        val rot270 = p?.sensorOrientation == 270
                        for (k in 0 until snap.identifiedUv.size / 2) {
                            val u = snap.identifiedUv[2 * k]
                            val v = snap.identifiedUv[2 * k + 1]
                            scanDots.add(
                                LabBlobDot(
                                    x = if (rot270) v / ph else 1f - v / ph,
                                    y = if (rot270) 1f - u / pw else u / pw,
                                    r = 1f, g = 1f, b = 1f, size = 4f
                                )
                            )
                        }
                        for (k in 0 until snap.hints.size / 3) {
                            val u = snap.hints[3 * k]
                            val v = snap.hints[3 * k + 1]
                            if (u < 0 || v < 0 || u > pw || v > ph) continue
                            scanHints.add(
                                LabBlobDot(
                                    x = if (rot270) v / ph else 1f - v / ph,
                                    y = if (rot270) 1f - u / pw else u / pw,
                                    r = 1f, g = 0.85f, b = 0f, size = snap.hints[3 * k + 2]
                                )
                            )
                        }
                    }
                    val d = driver
                    val err = p?.error ?: camera?.error ?: d?.error ?: encoder?.error
                    _state.update {
                        it.copy(
                            elapsedSec = if (recording) (now - recStartNs) / 1e9 else 0.0,
                            camFps = camFpsEma,
                            procFps = procFps,
                            procMs = p?.lastProcMs ?: 0f,
                            blobs = fb?.nWritten ?: 0,
                            blobsDetected = fb?.nDetected ?: 0,
                            exposureUs = lastExposureNs / 1000.0,
                            iso = lastIso,
                            focusM = lastFocusDiopters?.let { f -> if (f > 0f) 1.0 / f else null },
                            encodedFrames = encoder?.writtenFrames ?: 0,
                            ledSteps = d?.sentSteps ?: 0,
                            ledHz = d?.currentStepHz ?: 0.0,
                            ledPattern = d?.currentPattern?.label ?: "no WLED",
                            ledMaxLateMs = d?.maxLateMs ?: 0.0,
                            dots = dots,
                            scan = snap,
                            scanDots = scanDots,
                            scanHints = scanHints,
                            error = it.error ?: err ?: snap?.error
                        )
                    }
                    delay(200)
                }
            }
    }

    // ------------------------------------------------------------------ files

    fun refreshRecordings() {
        scope.launch(Dispatchers.IO) {
            val list =
                rootDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.map { dir ->
                    val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    val dur =
                        runCatching {
                            val j = Json.parseToJsonElement(File(dir, "meta.json").readText()).jsonObject
                            (j["summary"]?.jsonObject?.get("durationSec") as? JsonPrimitive)?.content?.toDouble()
                        }.getOrNull()
                    LabRecordingInfo(dir.name, size, dur)
                }.orEmpty()
            _state.update { it.copy(recordings = list) }
        }
    }

    fun deleteRecording(name: String) {
        scope.launch(Dispatchers.IO) {
            if (_state.value.recordingName == name && recording) return@launch
            File(rootDir, name).deleteRecursively()
            refreshRecordings()
        }
    }

    private suspend fun fetchWledJson(): Map<String, JsonElement> {
        val client = wledRepository.currentClient() ?: return emptyMap()
        val st = wledRepository.connectionState.value
        if (st is ConnectionState.Connected && st.device.isDemo) return emptyMap()
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, path) in listOf("info" to "/json/info", "state" to "/json/state", "cfg" to "/json/cfg")) {
            val raw = withContext(Dispatchers.IO) { client.fetchRawJson(path) }.getOrNull() ?: continue
            out[key] = runCatching { Json.parseToJsonElement(raw) }.getOrElse { JsonPrimitive(raw) }
        }
        return out
    }

    private fun buildMeta(
        name: String,
        s: LabSettings,
        cam: LabCameraController,
        wledJson: Map<String, JsonElement>
    ): JsonObject {
        val ch = cam.characteristics
        val st = wledRepository.connectionState.value
        val intr = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pixel = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        // Output 1920x1080 is a centred 16:9 crop of the active array, uniformly scaled.
        val derived =
            if (intr != null && active != null) {
                val aw = active.width().toDouble()
                val ah = active.height().toDouble()
                val cropH = aw * 1080.0 / 1920.0
                val scale = 1920.0 / aw
                val offY = (ah - cropH) / 2.0
                buildJsonObject {
                    put("width", 1920)
                    put("height", 1080)
                    put("fx", intr[0] * scale)
                    put("fy", intr[1] * scale)
                    put("cx", intr[2] * scale)
                    put("cy", (intr[3] - offY) * scale)
                    put("note", "assumes centred 16:9 crop of the active array; verify against capture.csv crop")
                }
            } else {
                JsonObject(emptyMap())
            }
        return buildJsonObject {
            put("schema", "x3dled-lab-v1")
            put("name", name)
            put("startElapsedNs", recStartNs)
            put("startWallMs", System.currentTimeMillis())
            put(
                "device",
                buildJsonObject {
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("sdk", Build.VERSION.SDK_INT)
                }
            )
            put("settings", Json.encodeToJsonElement(LabSettings.serializer(), s))
            put(
                "camera",
                buildJsonObject {
                    put("id", cam.cameraId)
                    put("streamWidth", 1920)
                    put("streamHeight", 1080)
                    put("fps", s.cameraMode.fps)
                    put("highSpeed", s.cameraMode.highSpeed)
                    put("sensorOrientation", ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: -1)
                    put("timestampSource", ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ?: -1)
                    put("activeArray", "${active?.left},${active?.top},${active?.width()},${active?.height()}")
                    put("pixelArray", "${pixel?.width}x${pixel?.height}")
                    put("intrinsicCalibration", buildJsonArray { intr?.forEach { add(JsonPrimitive(it)) } })
                    put(
                        "distortion",
                        buildJsonArray {
                            if (Build.VERSION.SDK_INT >= 28) {
                                ch.get(CameraCharacteristics.LENS_DISTORTION)?.forEach { add(JsonPrimitive(it)) }
                            }
                        }
                    )
                    put(
                        "focalLengths",
                        buildJsonArray {
                            ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.forEach { add(JsonPrimitive(it)) }
                        }
                    )
                    put("derivedIntrinsics", derived)
                    put("exposureAtStartUs", lastExposureNs / 1000)
                    put("isoAtStart", lastIso)
                }
            )
            put(
                "wled",
                buildJsonObject {
                    if (st is ConnectionState.Connected) {
                        put("host", st.device.host)
                        put("ddpPort", st.device.ddpPort)
                        put("ledCount", st.info.ledCount)
                        put("demo", st.device.isDemo)
                    }
                    wledJson.forEach { (k, v) -> put(k, v) }
                }
            )
            put("imu", buildJsonObject { imu.describe().forEach { (k, v) -> put(k, v) } })
            put(
                "files",
                buildJsonObject {
                    put("blobs", "blobs.bin (LabRecordIo)")
                    put("blobFields", buildJsonArray { LabRecordIo.BLOB_FIELDS.forEach { add(JsonPrimitive(it)) } })
                    put("wled", "wled.bin (LabRecordIo)")
                    put("capture", "capture.csv")
                    put("imu", "imu.csv")
                    put("events", "events.csv")
                    put("video", "video.mp4 (H.264, pts = sensor timestamp us)")
                    if (s.colorScan) put("colorscan", "colorscan.json (live decode stats + 3D solve)")
                }
            )
        }
    }

    private fun writeMeta(dir: File, obj: JsonObject) {
        File(dir, "meta.json").writeText(prettyJson.encodeToString(JsonObject.serializer(), obj))
    }

    fun release() {
        scope.launch(Dispatchers.Default) {
            if (recording) stopRecordingInternal()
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

    private companion object {
        const val TAG = "LabController"
        const val VIDEO_SESSION_SETTLE_MS = 600L
        val prettyJson = Json { prettyPrint = true }
    }
}
