package com.reneclaus.x3dled.app.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import com.reneclaus.x3dled.app.scan.ScanCamera
import com.reneclaus.x3dled.app.util.WorkHint
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings
import com.reneclaus.x3dled.core.colorscan.CsMath
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.phonetrack.CpuPoseScorer
import com.reneclaus.x3dled.core.phonetrack.HybridPoseScorer
import com.reneclaus.x3dled.core.phonetrack.LocalSearch
import com.reneclaus.x3dled.core.phonetrack.PhoneTracking
import com.reneclaus.x3dled.core.phonetrack.PoseFilter
import com.reneclaus.x3dled.core.phonetrack.PoseScorer
import com.reneclaus.x3dled.core.phonetrack.RawSpots
import com.reneclaus.x3dled.core.phonetrack.SentFrames
import com.reneclaus.x3dled.core.phonetrack.SentShownFrames
import com.reneclaus.x3dled.core.phonetrack.SpotFrame
import com.reneclaus.x3dled.core.phonetrack.ThreadSearchRunner
import com.reneclaus.x3dled.core.phonetrack.TrackingEngine
import com.reneclaus.x3dled.core.phonetrack.TrackingRecording
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Follows the phone for any animation that uses its pose (Flashlight, Depth Slice, the projected
 * GIF, the beam games; see `LedAnimation.usesPhonePose`): tracks the phone every camera frame
 * from the LEDs it already knows (see [TrackingEngine]) instead of searching every frame, and
 * publishes the pose in [PhoneTracking] for the animation to read as it renders.
 *
 * - The camera streams at 60 fps (a 4:3 size near 1440x1080 when the phone offers one at that
 *   rate) with manual exposure into [SpotGlPipeline], which finds the spots on the GPU.
 * - Each frame's spots are undistorted with the lens calibration the camera reports for that frame
 *   (the focal length breathes with focus) and paired with the rotation sensor's reading at
 *   mid-exposure.
 * - The tracking thread runs the engine: carried identities, color and rolling-shutter aware
 *   pairing, a full-pose refinement per frame. When it is lost, a search runs on its
 *   own thread ([ThreadSearchRunner]; GPU scorer) and tracking resumes from
 *   its result. Whatever the animation shows works, as long as enough LEDs are lit: each
 *   animation keeps them lit its own way (`TrackingVisibility`).
 * - The pose follows the rotation sensor at sensor rate ([PoseFilter]): fixes correct position
 *   and heading, eased in, and the pose is led by the tree's measured latency.
 * - Android takes the camera away while the app is off screen (or another app claims it); the
 *   pose then runs on the sensor alone, and the camera is reopened as soon as it can be
 *   ([CameraWatchdog]).
 */
class PhoneTracker(private val context: Context) : AimSource {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var sensorThread: HandlerThread? = null
    private var trackThread: HandlerThread? = null
    private var trackHandler: Handler? = null
    private var camera: ScanCamera? = null
    private var gl: SpotGlPipeline? = null
    private var running = false
    private var cloud: LedCloud? = null

    // Sensor-thread state: recent rotations (System.nanoTime clock), the gyro's rate (rad/s,
    // device frame).
    private val rotLock = Any()
    private val rotation = DoubleArray(9)
    private val rotF = FloatArray(9)
    private val history = Array(HISTORY) { DoubleArray(9) }
    private val historyNs = LongArray(HISTORY)
    private var historyNext = 0
    private val gyro = DoubleArray(3)
    @Volatile private var haveRotation = false

    private val filterLock = Any()
    private var filter: PoseFilter? = null
    @Volatile private var leadSec = TrackingEngine.LEAD_EXTRA_SEC + 0.035

    @Volatile private var wantRecording = false
    @Volatile private var listener: ((AimStatus?) -> Unit)? = null

    // Camera facts.
    private var streamW = 0
    private var streamH = 0
    private var fps = 60
    private var sensorOrientation = 90
    private var activeW = 4624.0
    private var activeH = 3472.0
    private var androidDist: DoubleArray? = null
    private var staticIntr: FloatArray? = null
    private var realtimeClock = true

    private class Meta(val ts: Long, val exposureNs: Long, val skewNs: Long, val intr: FloatArray?)

    private val metaRing = arrayOfNulls<Meta>(16)
    private var metaNext = 0

    // Tracking-thread state.
    private var engine: TrackingEngine? = null
    private var runner: ThreadSearchRunner? = null
    private var gpu: PoseScorer? = null
    private var gpuTried = false
    private var cpu: PoseScorer? = null
    private var hint: WorkHint? = null
    private var searchHint: WorkHint? = null
    private var writer: TrackingRecording.Writer? = null
    private var expUs = START_EXPOSURE_US
    private var iso = ISO
    private var lastExpChangeMs = 0L
    private var lastStatusMs = 0L
    private var lastLogMs = 0L
    private var framesSinceLog = 0
    private var fixesSinceLog = 0
    private var trackMsSum = 0.0
    private var lastFixNs = 0L
    private var lastEye: DoubleArray? = null
    private var statFrames = 0
    private var statStartNs = 0L
    private var measuredFps = 0.0
    private val latest = AtomicReference<SpotGlPipeline.Candidates?>(null)

    // Camera recovery: reopened when it fails or stops sending frames.
    private val watchdog = CameraWatchdog()
    private var availability: CameraManager.AvailabilityCallback? = null
    private val watchdogTick =
        object : Runnable {
            override fun run() {
                if (!running) return
                if (watchdog.shouldReopen(SystemClock.elapsedRealtime())) reopenCamera()
                trackHandler?.postDelayed(this, WATCHDOG_PERIOD_MS)
            }
        }

    private val sensorListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                    synchronized(gyro) { for (i in 0 until 3) gyro[i] = event.values[i].toDouble() }
                    return
                }
                SensorManager.getRotationMatrixFromVector(rotF, event.values)
                // Sensor events are stamped on the elapsedRealtimeNanos clock.
                val tNs = event.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime())
                val rot = DoubleArray(9) { rotF[it].toDouble() }
                synchronized(rotLock) {
                    System.arraycopy(rot, 0, rotation, 0, 9)
                    System.arraycopy(rot, 0, history[historyNext], 0, 9)
                    historyNs[historyNext] = tNs
                    historyNext = (historyNext + 1) % HISTORY
                }
                haveRotation = true
                val w = synchronized(gyro) { gyro.copyOf() }
                val b = filter ?: return
                // No pose until the camera has found the tree: a guessed one is anywhere.
                synchronized(filterLock) { b.pose(rot, w, leadSec, System.nanoTime()) }?.let { PhoneTracking.publish(it) }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

    /** The rotation at [timeNs] (System.nanoTime clock), interpolated between the readings around it. */
    private fun rotationAt(timeNs: Long): DoubleArray =
        synchronized(rotLock) {
            var before = -1
            var after = -1
            for (k in 0 until HISTORY) {
                val t = historyNs[k]
                if (t == 0L) continue
                if (t <= timeNs && (before < 0 || t > historyNs[before])) before = k
                if (t > timeNs && (after < 0 || t < historyNs[after])) after = k
            }
            when {
                before < 0 && after < 0 -> rotation.copyOf()
                before < 0 -> history[after].copyOf()
                after < 0 -> history[before].copyOf()
                else -> {
                    val a = (timeNs - historyNs[before]).toDouble() / (historyNs[after] - historyNs[before]).coerceAtLeast(1)
                    val r0 = history[before]
                    val d = rotLog(CsMath.mul3(CsMath.transpose3(r0), history[after]))
                    CsMath.mul3(r0, CsMath.rodrigues(doubleArrayOf(d[0] * a, d[1] * a, d[2] * a)))
                }
            }
        }

    @Synchronized
    override fun start(cloud: LedCloud) {
        if (running) return
        val sm = sensorManager ?: return
        val sensor =
            sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: return
        running = true
        this.cloud = cloud
        PhoneTracking.begin()
        java.util.Arrays.fill(historyNs, 0L)
        java.util.Arrays.fill(gyro, 0.0)
        synchronized(filterLock) { filter = PoseFilter() }
        val st = HandlerThread("PhoneTrackSensors", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        sensorThread = st
        val sh = Handler(st.looper)
        sm.registerListener(sensorListener, sensor, SENSOR_PERIOD_US, sh)
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(sensorListener, it, SENSOR_PERIOD_US, sh) }

        val permitted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!permitted) {
            publish(AimStatus(cameraOn = false, located = false, message = "Allow camera access so the phone can find the tree."))
            return
        }
        val tt = HandlerThread("PhoneTrack", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        trackThread = tt
        val th = Handler(tt.looper)
        trackHandler = th
        try {
            val cam = ScanCamera(context)
            camera = cam
            readCameraFacts(cam.characteristics)
            val pipe = SpotGlPipeline(streamW, streamH)
            pipe.start()
            gl = pipe
            th.post { setUpTracking(cloud) }
            pipe.sink = { c ->
                watchdog.frame(SystemClock.elapsedRealtime())
                // Only the newest frame waits: a frame that arrives while tracking is busy replaces it.
                if (latest.getAndSet(c) == null) th.post { latest.getAndSet(null)?.let { process(it) } }
            }
            cam.resultListener = { r -> onCaptureResult(r) }
            expUs = START_EXPOSURE_US
            iso = ISO
            openCamera(cam, pipe)
            watchAvailability(cam, th)
            th.postDelayed(watchdogTick, WATCHDOG_PERIOD_MS)
            Log.i(TAG, "camera ${streamW}x$streamH at $fps fps, orientation $sensorOrientation")
        } catch (t: Throwable) {
            Log.w(TAG, "camera setup failed", t)
            publish(AimStatus(cameraOn = false, located = false, message = "Camera problem: ${t.message}"))
            return
        }
        publish(AimStatus(cameraOn = true, located = false, message = SEARCHING))
    }

    private fun openCamera(cam: ScanCamera, pipe: SpotGlPipeline) {
        watchdog.opened(SystemClock.elapsedRealtime())
        val settings = ColorScanSettings(fps = fps, streamWidth = streamW, streamHeight = streamH, exposureUs = expUs, iso = iso)
        cam.open(pipe.cameraSurface, settings) { err ->
            if (err != null) {
                watchdog.failed()
                Log.w(TAG, "camera lost: $err")
                publish(AimStatus(cameraOn = false, located = false, message = "Camera unavailable ($err), reconnecting..."))
            }
        }
    }

    /**
     * Tracking thread: closes and reopens the camera on the same GPU pipeline, keeping the
     * engine (and its last fix) and the exposure. In the background this fails, and the watchdog
     * tries again later.
     */
    @Synchronized
    private fun reopenCamera() {
        if (!running) return
        val cam = camera ?: return
        val pipe = gl ?: return
        Log.i(TAG, "reopening the camera (attempt ${watchdog.attempts})")
        runCatching { cam.close() }
        openCamera(cam, pipe)
    }

    /** The camera manager says when the camera may be free again: retry at once then. */
    private fun watchAvailability(cam: ScanCamera, th: Handler) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cb =
            object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(cameraId: String) {
                    if (cameraId == cam.cameraId) watchdog.nudge()
                }

                override fun onCameraAccessPrioritiesChanged() {
                    watchdog.nudge()
                }
            }
        runCatching { manager.registerAvailabilityCallback(cb, th) }.onSuccess { availability = cb }
    }

    private fun readCameraFacts(ch: CameraCharacteristics) {
        sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
            activeW = it.width().toDouble()
            activeH = it.height().toDouble()
        }
        androidDist = if (Build.VERSION.SDK_INT >= 28) ch.get(CameraCharacteristics.LENS_DISTORTION)?.map { it.toDouble() }?.toDoubleArray() else null
        staticIntr = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        realtimeClock = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        fun minFrameNs(s: Size) = runCatching { map!!.getOutputMinFrameDuration(SurfaceTexture::class.java, s) }.getOrDefault(Long.MAX_VALUE)
        fun at60(s: Size) = minFrameNs(s) in 1..FRAME_60_NS
        val fourThree = sizes.filter { abs(it.width * 3 - it.height * 4) <= 8 && it.width in 1200..1700 }
        val pick =
            fourThree.filter { at60(it) }.minByOrNull { abs(it.width - 1440) }
                ?: sizes.firstOrNull { it.width == 1920 && it.height == 1080 && at60(it) }
                ?: fourThree.minByOrNull { abs(it.width - 1440) }
                ?: Size(1920, 1080)
        streamW = pick.width
        streamH = pick.height
        fps = if (at60(pick)) 60 else 30
    }

    private fun onCaptureResult(r: android.hardware.camera2.TotalCaptureResult) {
        val ts = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val m = Meta(ts, r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L, r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L, r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION))
        synchronized(metaRing) {
            metaRing[metaNext] = m
            metaNext = (metaNext + 1) % metaRing.size
        }
    }

    private fun metaFor(ts: Long): Meta? =
        synchronized(metaRing) {
            var best: Meta? = null
            for (m in metaRing) {
                if (m == null) continue
                if (best == null || abs(m.ts - ts) < abs(best.ts - ts)) best = m
            }
            best?.takeIf { abs(it.ts - ts) < 2_000_000L }
        }

    private fun intrinsics(intr: FloatArray?): ColorScanSession.Intrinsics {
        val i = intr ?: staticIntr
        return if (i != null && i.size >= 4) {
            ColorScanSession.Intrinsics.fromActiveArray(
                i[0].toDouble(), i[1].toDouble(), i[2].toDouble(), i[3].toDouble(), activeW, activeH, streamW, streamH, androidDist
            )
        } else {
            // No calibration: a nominal 70 degree horizontal field of view.
            ColorScanSession.Intrinsics(1.43 * streamW / 2, 1.43 * streamW / 2, streamW / 2.0, streamH / 2.0)
        }
    }

    /** Tracking thread: the engine, the search's thread and scorers, the recording if asked for. */
    private fun setUpTracking(cloud: LedCloud) {
        hint = WorkHint.forThisThread(context, HINT_TARGET_NS)
        cpu = CpuPoseScorer(1)
        val search = LocalSearch(cloud, sensorOrientation) { scorer() }
        val r = ThreadSearchRunner(search)
        r.onSearchThread { searchHint = WorkHint.forThisThread(context, HINT_TARGET_NS) }
        r.afterSearch = { ns -> searchHint?.report(ns) }
        runner = r
        engine = TrackingEngine(cloud, sensorOrientation, r)
        statStartNs = System.nanoTime()
        if (wantRecording) openWriter()
    }

    /**
     * Search thread: the search's scorer, the GPU one (made there, on first use; big batches on
     * the GPU, small ones on the CPU), or the CPU's if the GPU one cannot be made.
     */
    private fun scorer(): PoseScorer {
        val c = cpu ?: CpuPoseScorer(1).also { cpu = it }
        if (!gpuTried) {
            gpuTried = true
            gpu = GlPoseScorer.create()?.let { HybridPoseScorer(it, CpuPoseScorer(1)) }
        }
        return gpu ?: c
    }

    private fun process(c: SpotGlPipeline.Candidates) {
        val eng = engine ?: return
        if (!haveRotation) return
        val t0 = System.nanoTime()
        val meta = metaFor(c.timestampNs)
        val expNs = meta?.exposureNs?.takeIf { it > 0 } ?: (expUs * 1000L)
        val skewNs = meta?.skewNs ?: 0L
        val k = intrinsics(meta?.intr)
        // SENSOR_TIMESTAMP is the start of the first row's exposure; the frame's middle row is
        // exposed half the readout and half the exposure later.
        val startNs = if (realtimeClock) c.timestampNs - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()) else c.timestampNs
        val midNs = startNs + expNs / 2 + skewNs / 2
        // The rotation at the first row's mid-exposure, shifted by ROT_DELAY_NS. With this camera
        // (the scan's) the scan take replayed best unshifted (DECISIONS.md P8, HISTORY.md 6.43).
        val rot = rotationAt(startNs + expNs / 2 + ROT_DELAY_NS)
        val raw = SpotGlPipeline.toSpots(c)
        val f = SpotFrame.of(midNs, expNs, skewNs, rot, raw, k, streamW, streamH)
        val out =
            try {
                eng.onFrame(f, SentShownFrames)
            } catch (t: Throwable) {
                Log.w(TAG, "tracking failed", t)
                return
            }
        leadSec = eng.leadSec
        val eye = out.eye
        val corr = out.corr
        if (eye != null && corr != null) {
            val b = filter
            val fixNs = if (out.track?.accepted == true) f.timeNs else out.adopted?.frame?.timeNs ?: f.timeNs
            val vel = if (out.track?.accepted == true) eng.tracker.velocity else null
            if (b != null) synchronized(filterLock) { b.onFix(eye, corr, fixNs, vel) }
            lastFixNs = System.nanoTime()
            PhoneTracking.onFix(lastFixNs)
            lastEye = eye
            fixesSinceLog++
        }
        val now = System.nanoTime()
        val lost = now - lastFixNs > 1_000_000_000L
        adjustExposure(raw, lost)
        writer?.let { w ->
            w.addFrame(TrackingRecording.Frame(f.timeNs, expNs, skewNs, rot, streamW, streamH, k, raw))
            val tr = out.track
            w.addOutcome(
                "%d,%s,%d,%d,%.2f,%d,%.2f,%.1f,%s,%s".format(
                    f.timeNs, out.mode, tr?.inliers ?: 0, tr?.carried ?: 0, tr?.rmsPx ?: 0.0, f.n, out.ms,
                    eng.latency.latencyNs / 1e6, eng.gate.active, (tr?.reason ?: "").replace(',', ';')
                )
            )
        }
        val workNs = System.nanoTime() - t0
        hint?.report(workNs)
        trackMsSum += workNs / 1e6
        framesSinceLog++
        statFrames++
        val ms = SystemClock.elapsedRealtime()
        if (ms - lastLogMs > 2000) {
            val secs = (now - statStartNs) / 1e9
            if (secs > 0) measuredFps = statFrames / secs
            statFrames = 0
            statStartNs = now
            Log.i(
                TAG,
                "frames=$framesSinceLog fixes=$fixesSinceLog fps=%.1f track=%.1fms gpu=%.1fms dropped=%d exp=%dus iso=%d latency=%.0fms gate=%s mode=%s searches=%d search=%.0fms".format(
                    measuredFps, trackMsSum / framesSinceLog.coerceAtLeast(1), c.gpuMs, gl?.droppedFrames ?: 0, expUs, iso,
                    eng.latency.latencyNs / 1e6, eng.gate.active, out.mode, runner?.searches ?: 0, runner?.lastMs ?: 0.0
                )
            )
            lastLogMs = ms
            framesSinceLog = 0
            fixesSinceLog = 0
            trackMsSum = 0.0
        }
        if (ms - lastStatusMs > 250) {
            lastStatusMs = ms
            val e = lastEye
            val located = e != null && now - lastFixNs < 2_000_000_000L
            publish(
                AimStatus(
                    cameraOn = true,
                    located = located,
                    message =
                    when {
                        located -> "Found you: %.1f m from the tree.".format(hypot(e!![0], e[1]))
                        PhoneTracking.findLevel > 0.05 -> "Brightening the tree to find it (%d%%)...".format((PhoneTracking.findLevel * 100).toInt())
                        e != null -> "Tree out of view: holding the last position."
                        else -> SEARCHING
                    },
                    distanceM = e?.let { hypot(it[0], it[1]) },
                    recording = writer != null,
                    recordedFrames = writer?.framesWritten ?: 0,
                    lastMs = out.ms,
                    scorer = "%s %.0f fps, %d inl, latency %.0f ms%s".format(
                        out.mode.name.lowercase(), measuredFps, out.track?.inliers ?: 0, eng.latency.latencyNs / 1e6,
                        if (eng.gate.active) ", color" else ""
                    )
                )
            )
        }
    }

    /**
     * Keeps the typical spot between [LOW] and [HIGH]: the median peak of
     * the strongest spots, which is the glow when the beam is on. Exposure stops at
     * [BLUR_EXPOSURE_US]; past that the gain goes up. While lost it aims brighter and adjusts faster.
     */
    private fun adjustExposure(spots: RawSpots, lost: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastExpChangeMs < (if (lost) 250 else 400)) return
        val low = if (lost) LOW_LOST else LOW
        var factor = 1.0
        if (spots.n >= 15) {
            val k = minOf(spots.n, 300)
            val peaks = spots.peak.copyOf(k).also { it.sort() }
            val p = peaks[k / 2]
            if (p > HIGH) factor = 0.7 else if (p < low) factor = 1.4
        } else {
            factor = 1.4
        }
        val light = (expUs.toDouble() * iso / ISO * factor).coerceIn(MIN_EXPOSURE_US.toDouble(), MAX_LIGHT_US)
        val nextExp = minOf(light, BLUR_EXPOSURE_US.toDouble()).toInt()
        val nextIso = (ISO * light / nextExp).toInt().coerceIn(ISO, MAX_ISO)
        if (nextExp == expUs && nextIso == iso) return
        expUs = nextExp
        iso = nextIso
        lastExpChangeMs = now
        camera?.setExposure(nextExp, nextIso)
    }

    private fun openWriter() {
        val c = cloud ?: return
        if (writer != null) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(File(context.filesDir, "flashlight"), "track_$stamp")
        val wr = TrackingRecording.Writer(dir, c)
        writer = wr
        SentFrames.listener = { t, rgb -> wr.addSent(t, rgb) }
        Log.i(TAG, "recording to $dir")
    }

    private fun closeWriter() {
        val wr = writer ?: return
        SentFrames.listener = null
        writer = null
        wr.close()
        Log.i(TAG, "recording closed: ${wr.framesWritten} frames (${wr.framesDropped} dropped) in ${wr.dir}")
    }

    override fun setRecording(on: Boolean) {
        wantRecording = on
        trackHandler?.post { if (on) openWriter() else closeWriter() }
    }

    override fun setStatusListener(listener: ((AimStatus?) -> Unit)?) {
        this.listener = listener
    }

    private fun publish(s: AimStatus?) {
        listener?.invoke(s)
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(sensorListener)
        availability?.let { cb ->
            (context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)?.let { runCatching { it.unregisterAvailabilityCallback(cb) } }
        }
        availability = null
        trackHandler?.removeCallbacks(watchdogTick)
        runCatching { camera?.release() }
        camera = null
        runCatching { gl?.release() }
        gl = null
        sensorThread?.quitSafely()
        sensorThread = null
        trackHandler?.post {
            closeWriter()
            val r = runner
            r?.onSearchThread {
                runCatching { gpu?.close() }
                gpu = null
                gpuTried = false
                searchHint?.close()
                searchHint = null
            }
            engine?.close()
            engine = null
            runner = null
            runCatching { cpu?.close() }
            cpu = null
            hint?.close()
            hint = null
        }
        trackThread?.quitSafely()
        trackThread = null
        trackHandler = null
        latest.set(null)
        haveRotation = false
        synchronized(filterLock) { filter = null }
        PhoneTracking.end()
        publish(null)
    }

    private companion object {
        const val TAG = "PhoneTracker"
        const val SENSOR_PERIOD_US = 10_000
        const val ROT_DELAY_NS = 0L
        const val HINT_TARGET_NS = 12_000_000L
        const val HISTORY = 64
        const val FRAME_60_NS = 16_700_000L
        const val ISO = 800
        const val START_EXPOSURE_US = 6000
        const val MIN_EXPOSURE_US = 500
        const val BLUR_EXPOSURE_US = 8000
        const val MAX_ISO = 3200
        const val MAX_LIGHT_US = BLUR_EXPOSURE_US * MAX_ISO / ISO.toDouble()
        const val LOW = 70f
        const val LOW_LOST = 120f
        const val HIGH = 200f
        const val SEARCHING = "Looking for the tree..."
        const val WATCHDOG_PERIOD_MS = 250L

        /** Axis-angle vector of a rotation matrix. */
        fun rotLog(r: DoubleArray): DoubleArray {
            val c = ((r[0] + r[4] + r[8] - 1) / 2).coerceIn(-1.0, 1.0)
            val th = kotlin.math.acos(c)
            if (th < 1e-9) return DoubleArray(3)
            val k = th / (2 * kotlin.math.sin(th))
            return doubleArrayOf((r[7] - r[5]) * k, (r[2] - r[6]) * k, (r[3] - r[1]) * k)
        }
    }
}
