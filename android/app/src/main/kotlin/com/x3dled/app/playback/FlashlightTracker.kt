package com.x3dled.app.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.CpuPoseScorer
import com.x3dled.core.flashlight.FlashlightPose
import com.x3dled.core.flashlight.FlashlightRecording
import com.x3dled.core.flashlight.GlowBoost
import com.x3dled.core.flashlight.HybridPoseScorer
import com.x3dled.core.flashlight.PassiveTracker
import com.x3dled.core.flashlight.PoseScorer
import com.x3dled.core.flashlight.SentFrames
import com.x3dled.core.flashlight.SpotFinder
import com.x3dled.core.flashlight.Spots
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** What the phone tracker is doing, for the Flashlight page. */
data class AimStatus(
    val cameraOn: Boolean,
    /** A fix in the last couple of seconds. */
    val located: Boolean,
    val message: String,
    /** Horizontal distance from the trunk at the last fix. */
    val distanceM: Double? = null,
    val recording: Boolean = false,
    val recordedFrames: Int = 0,
    /** The last frame's localizer time and the scorer it used. */
    val lastMs: Double = 0.0,
    val scorer: String = ""
)

/** Supplies the flashlight animation with the phone's pose while it is playing. */
interface AimSource {
    fun start(cloud: LedCloud)

    fun stop()

    /** Pins the phone at [eye] with the sensor frame turned [yawRad] from the tree's (a lock). */
    fun calibrate(eye: DoubleArray, yawRad: Double) = Unit

    /** Records camera frames, sent frames and the localizer's results while tracking (for testing). */
    fun setRecording(on: Boolean) = Unit

    /** Scores the localizer's big searches on the GPU (debug comparison). */
    fun setUseGpu(on: Boolean) = Unit

    fun setStatusListener(listener: ((AimStatus?) -> Unit)?) = Unit
}

/**
 * Tracks where the phone is and where it points while the flashlight plays. The rotation sensor
 * gives the orientation at sensor rate; the back camera watches the tree and [PassiveTracker]
 * finds the phone's position and the sensor's heading from whatever LEDs are lit (no lock sweep):
 * the flashlight lights the whole tree dimly, so as soon as the camera sees the tree it can place
 * the phone. When the camera is not on the tree the last position holds and the orientation keeps
 * tracking, so the beam simply points away from the tree. Before the first fix the old estimate
 * applies ([FlashlightPose]: 2.2 m in front, refined by the lit tree's outline).
 *
 * The beam follows the rotation sensor at its own rate, led by the gyro ([LEAD_SEC]) to make up for
 * the time a frame takes to reach the tree; the camera's fixes only correct the position and
 * heading, eased in ([FlashlightPose.easeSec]). Each camera frame is paired with the rotation at
 * the moment it was exposed (a short history), not the latest one, so a waved phone still lines
 * up. Each fix also measures how far the sensor's tilt is off (walking throws it off by a few
 * degrees), which corrects the searches and the beam. Until the camera first finds the tree the
 * glow rises ([GlowBoost]).
 *
 * Sensors, camera frames and localizing each have their own thread; frames that arrive while the
 * localizer is busy are dropped.
 */
class FlashlightTracker(private val context: Context) : AimSource {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var thread: HandlerThread? = null
    private var sensorThread: HandlerThread? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var camera: LumaCamera? = null
    private var pose: FlashlightPose? = null
    private val poseLock = Any()
    private var running = false
    private var cloud: LedCloud? = null

    private val rotation = DoubleArray(9)
    private val rotF = FloatArray(9)
    @Volatile private var haveRotation = false

    // Sensor-thread state: recent rotations (System.nanoTime clock) and the gyro's rate (rad/s,
    // device frame).
    private val history = Array(HISTORY) { DoubleArray(9) }
    private val historyNs = LongArray(HISTORY)
    private var historyNext = 0
    private val gyro = DoubleArray(3)
    private val predicted = DoubleArray(9)

    @Volatile private var busy = false
    @Volatile private var wantRecording = false
    @Volatile private var useGpu = false
    @Volatile private var listener: ((AimStatus?) -> Unit)? = null

    // Worker-thread state.
    private var hint: Any? = null
    private var tracker: PassiveTracker? = null
    private var gpu: PoseScorer? = null
    private var gpuTried = false
    private var cpu: PoseScorer? = null
    private var writer: FlashlightRecording.Writer? = null
    private var meta: FlashlightRecording.Meta? = null
    private var expUs = START_EXPOSURE_US
    private var iso = ISO
    private var lastExpChangeMs = 0L
    private var lastStatusMs = 0L
    private val boost = GlowBoost()
    private var lastLogMs = 0L
    private var framesSinceLog = 0
    private var fixesSinceLog = 0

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
                synchronized(rotation) {
                    for (i in 0 until 9) rotation[i] = rotF[i].toDouble()
                    System.arraycopy(rotation, 0, history[historyNext], 0, 9)
                    historyNs[historyNext] = tNs
                    historyNext = (historyNext + 1) % HISTORY
                }
                haveRotation = true
                val p = pose ?: return
                val w = synchronized(gyro) { gyro.copyOf() }
                lead(rotation, w, LEAD_SEC, predicted)
                // No beam until the camera has found the tree: a guessed one points anywhere.
                FlashlightAnimation.aim = synchronized(poseLock) { if (p.calibrated) p.update(predicted, null) else null }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

    /** The rotation reading closest to [timeNs] (System.nanoTime clock). */
    private fun rotationAt(timeNs: Long): DoubleArray =
        synchronized(rotation) {
            var best = -1
            var bestGap = Long.MAX_VALUE
            for (k in 0 until HISTORY) {
                if (historyNs[k] == 0L) continue
                val gap = kotlin.math.abs(historyNs[k] - timeNs)
                if (gap < bestGap) {
                    bestGap = gap
                    best = k
                }
            }
            if (best < 0) rotation.copyOf() else history[best].copyOf()
        }

    @Synchronized
    override fun start(cloud: LedCloud) {
        if (running) return
        val sm = sensorManager ?: return
        val sensor =
            sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: return
        val height = cloud.leds.filter { it.status != LedStatus.UNSEEN }.maxOfOrNull { it.z } ?: return
        running = true
        this.cloud = cloud
        val t = HandlerThread("FlashlightTracker").apply { start() }
        thread = t
        val h = Handler(t.looper)
        val st = HandlerThread("FlashlightSensors", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        sensorThread = st
        val sh = Handler(st.looper)
        val cam = LumaCamera(context, h)
        val (w, hgt) = cam.pickSize(STREAM_WIDTH)
        val model = cam.model(w, hgt)
        // A fresh start: the rotation sensor's heading starts from a new, arbitrary reference, so
        // no earlier position or heading carries over.
        pose = FlashlightPose(height, model ?: CameraModel(0.62, 0.47, 90)).apply { easeSec = EASE_SEC }
        FlashlightAnimation.aim = null
        FlashlightAnimation.searching = true
        boost.reset()
        FlashlightAnimation.findBoost = boost
        java.util.Arrays.fill(historyNs, 0L)
        java.util.Arrays.fill(gyro, 0.0)
        sm.registerListener(sensorListener, sensor, SENSOR_PERIOD_US, sh)
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(sensorListener, it, SENSOR_PERIOD_US, sh) }
        val permitted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (model == null || !permitted) {
            publish(
                AimStatus(
                    cameraOn = false,
                    located = false,
                    message = if (!permitted) "Allow camera access so the phone can find the tree." else "The camera's field of view is unknown."
                )
            )
            return
        }
        val wk = HandlerThread("FlashlightLoc", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        worker = wk
        val wh = Handler(wk.looper)
        workerHandler = wh
        wh.post { setUpWorker(cloud, model, w, hgt) }
        camera = cam
        expUs = START_EXPOSURE_US
        iso = ISO
        var bufIndex = 0
        val bufs = arrayOf(ByteArray(0), ByteArray(0))
        var floats = FloatArray(0)
        cam.open(
            w,
            hgt,
            LumaCamera.Exposure(expUs.toLong(), iso),
            minIntervalMs = 30,
            onFrame = { f ->
                if (busy || !haveRotation) return@open
                busy = true
                val sw = f.width / STEP
                val sh = f.height / STEP
                if (floats.size < sw * sh) floats = FloatArray(sw * sh)
                SpotFinder.downsample(f.luma, f.width, f.height, f.rowStride, STEP, floats)
                bufIndex = 1 - bufIndex
                if (bufs[bufIndex].size != sw * sh) bufs[bufIndex] = ByteArray(sw * sh)
                val img = bufs[bufIndex]
                for (i in 0 until sw * sh) img[i] = (floats[i] + 0.5f).toInt().coerceAtMost(255).toByte()
                val timeNs = f.timeNs
                val exposure = cam.exposure?.timeUs?.toInt() ?: 0
                // The orientation halfway through the exposure, shifted by [ROT_DELAY_NS]: replays
                // of recorded takes fit the camera best with the rotation read 35 ms before that.
                val rot = rotationAt(timeNs + exposure * 500L + ROT_DELAY_NS)
                wh.post {
                    val t0 = System.nanoTime()
                    try {
                        process(img, sw, sh, timeNs, rot, exposure)
                    } catch (e: Throwable) {
                        Log.w(TAG, "localizer failed", e)
                    } finally {
                        reportWork(System.nanoTime() - t0)
                        busy = false
                    }
                }
            },
            onFail = { why ->
                Log.w(TAG, "camera: $why; continuing on orientation only")
                publish(AimStatus(cameraOn = false, located = false, message = "Camera problem: $why"))
            }
        )
        publish(AimStatus(cameraOn = true, located = false, message = SEARCHING))
    }

    /** Worker thread: the tracker, its scorers and (if asked for) the recording. */
    private fun setUpWorker(cloud: LedCloud, model: CameraModel, w: Int, h: Int) {
        hint = createHint()
        cpu = CpuPoseScorer(1)
        boost.reset()
        tracker = PassiveTracker(cloud, model, w, h, STEP, scorerFor(useGpu))
        meta =
            FlashlightRecording.Meta(
                w, h, STEP, model.tanHalfX, model.tanHalfY, model.sensorOrientation, cloud.treeId,
                System.currentTimeMillis(), note = "flashlight"
            )
        if (wantRecording) openWriter()
    }

    /**
     * A performance hint session for the localizer's thread (Android 12+). Without one, the
     * scheduler sees a thread that works in bursts and keeps it on the small cores: replays on the
     * phone searched in about 140 ms on its own, but the same searches took about 670 ms in the
     * app (and about 600 ms pinned to the small cores). Reporting each frame's time against a
     * short target moves it to the faster cores.
     */
    private fun createHint(): Any? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return null
        return runCatching {
            val m = context.getSystemService(android.os.PerformanceHintManager::class.java) ?: return null
            m.createHintSession(intArrayOf(android.os.Process.myTid()), HINT_TARGET_NS)?.also {
                if (android.os.Build.VERSION.SDK_INT >= 35) it.setPreferPowerEfficiency(false)
            }
        }.onFailure { Log.w(TAG, "no performance hint session", it) }.getOrNull()
    }

    private fun reportWork(ns: Long) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S || ns <= 0) return
        (hint as? android.os.PerformanceHintManager.Session)?.let { runCatching { it.reportActualWorkDuration(ns) } }
    }

    private fun closeHint() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            (hint as? android.os.PerformanceHintManager.Session)?.let { runCatching { it.close() } }
        }
        hint = null
    }

    private fun scorerFor(gpuWanted: Boolean): PoseScorer {
        val c = cpu ?: CpuPoseScorer(1).also { cpu = it }
        if (!gpuWanted) return c
        if (!gpuTried) {
            gpuTried = true
            gpu = GlPoseScorer.create()?.let { HybridPoseScorer(it, CpuPoseScorer(1)) }
        }
        return gpu ?: c
    }

    private fun process(img: ByteArray, w: Int, h: Int, timeNs: Long, rot: DoubleArray, exposureUs: Int) {
        val tr = tracker ?: return
        val c = cloud ?: return
        val wanted = scorerFor(useGpu)
        if (tr.scorer !== wanted) tr.scorer = wanted
        val step = tr.process(img, w, h, timeNs, rot) { from, to -> SentFrames.levels(from, to, c.ledCount) }
        val eye = tr.eye
        if (step.accepted && eye != null) {
            pose?.let { p -> synchronized(poseLock) { p.calibrate(eye, tr.yawRad) } }
            fixesSinceLog++
        }
        if (eye != null) {
            val t = tr.tiltAt(timeNs)
            pose?.let { p -> synchronized(poseLock) { p.setTilt(t) } }
        }
        // Now, not the frame's time: the glow is drawn at System.nanoTime, and a search can take
        // most of a second, during which it kept rising; updating at the frame's time would set
        // it back to where it was then (a visible drop on a fix).
        boost.update(System.nanoTime(), step.accepted)
        adjustExposure(tr.lastSpots, img, lost = (System.nanoTime() - tr.lastFixNs) > 1_000_000_000L)
        writer?.let {
            it.addFrame(FlashlightRecording.Frame(timeNs, exposureUs, iso, rot, w, h, img.copyOf()))
            it.addOutcome(timeNs, tr.csv(step, exposureUs))
        }
        framesSinceLog++
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogMs > 2000) {
            Log.i(TAG, "frames=$framesSinceLog fixes=$fixesSinceLog exp=${expUs}us iso=$iso scorer=${tr.scorer.name} last=${step.outcome}")
            lastLogMs = now
            framesSinceLog = 0
            fixesSinceLog = 0
        }
        if (now - lastStatusMs > 250 || step.accepted != (lastStatus?.located ?: false)) {
            lastStatusMs = now
            val located = eye != null && (System.nanoTime() - tr.lastFixNs) < 2_000_000_000L
            publish(
                AimStatus(
                    cameraOn = true,
                    located = located,
                    message =
                    when {
                        located -> "Found you: %.1f m from the tree.".format(hypot(eye!![0], eye[1]))
                        boost.level > 0.05 -> "Brightening the tree to find it (%d%%)...".format((boost.level * 100).toInt())
                        eye != null -> "Tree out of view: holding the last position."
                        else -> SEARCHING
                    },
                    distanceM = eye?.let { hypot(it[0], it[1]) },
                    recording = writer != null,
                    recordedFrames = writer?.framesWritten ?: 0,
                    lastMs = step.outcome.ms,
                    scorer = tr.scorer.name
                )
            )
        }
    }

    /**
     * Keeps the typical spot between [LOW] and [HIGH]: the median of all of them, which is the glow
     * when the beam is on (the beam's few LEDs may saturate; the glow's many are what place the
     * phone). Exposure time stops at [BLUR_EXPOSURE_US] (a waved phone smears longer exposures);
     * past that the gain goes up instead. While the tree is [lost] (close up the camera sees only
     * the faint glow, the beam points elsewhere) it aims brighter, at [LOW_LOST], and adjusts faster.
     */
    private fun adjustExposure(spots: Spots, img: ByteArray, lost: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastExpChangeMs < (if (lost) 250 else 400)) return
        val low = if (lost) LOW_LOST else LOW
        var factor = 1.0
        if (spots.count >= 15) {
            val k = minOf(spots.count, 300)
            val peaks = spots.peak.copyOf(k).also { it.sort() }
            val p = peaks[k / 2]
            if (p > HIGH) factor = 0.7 else if (p < low) factor = 1.4
        } else {
            var max = 0
            for (b in img) max = maxOf(max, b.toInt() and 0xFF)
            if (max < 120) factor = 1.4
        }
        if (factor == 1.0) return
        // Total light as exposure at ISO 800.
        val light = (expUs.toDouble() * iso / ISO * factor).coerceIn(MIN_EXPOSURE_US.toDouble(), MAX_LIGHT_US)
        val nextExp = minOf(light, BLUR_EXPOSURE_US.toDouble()).toInt()
        val nextIso = (ISO * light / nextExp).toInt().coerceIn(ISO, MAX_ISO)
        if (nextExp == expUs && nextIso == iso) return
        expUs = nextExp
        iso = nextIso
        lastExpChangeMs = now
        camera?.setExposure(LumaCamera.Exposure(nextExp.toLong(), nextIso))
    }

    private fun openWriter() {
        val m = meta ?: return
        val c = cloud ?: return
        if (writer != null) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(File(context.filesDir, "flashlight"), "rec_$stamp")
        val wr = FlashlightRecording.Writer(dir, m.copy(startedAtEpochMs = System.currentTimeMillis()), c)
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
        workerHandler?.post { if (on) openWriter() else closeWriter() }
    }

    override fun setUseGpu(on: Boolean) {
        useGpu = on
    }

    override fun setStatusListener(listener: ((AimStatus?) -> Unit)?) {
        this.listener = listener
    }

    private var lastStatus: AimStatus? = null

    private fun publish(s: AimStatus?) {
        lastStatus = s
        listener?.invoke(s)
    }

    @Synchronized
    override fun calibrate(eye: DoubleArray, yawRad: Double) {
        // Only meaningful for the running sensor session (its heading reference resets on restart).
        pose?.let { p -> synchronized(poseLock) { p.calibrate(eye, yawRad) } }
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(sensorListener)
        camera?.close()
        camera = null
        thread?.quitSafely()
        thread = null
        sensorThread?.quitSafely()
        sensorThread = null
        workerHandler?.post {
            closeWriter()
            runCatching { gpu?.close() }
            runCatching { cpu?.close() }
            gpu = null
            gpuTried = false
            cpu = null
            tracker?.close()
            tracker = null
            closeHint()
        }
        worker?.quitSafely()
        worker = null
        workerHandler = null
        pose = null
        busy = false
        haveRotation = false
        FlashlightAnimation.aim = null
        FlashlightAnimation.searching = false
        FlashlightAnimation.findBoost = null
        publish(null)
    }

    private companion object {
        const val TAG = "FlashlightTracker"
        const val SENSOR_PERIOD_US = 10_000
        const val ROT_DELAY_NS = -35_000_000L
        /** The time a frame should take on the localizer's thread, for the performance hint. */
        const val HINT_TARGET_NS = 30_000_000L

        /** Fixes are eased in over about this long: long enough to hide their jitter, short enough not to be seen sliding. */
        const val EASE_SEC = 0.1
        const val HISTORY = 64

        /**
         * How far ahead the beam is aimed: from a sensor reading to the LEDs showing it (the next
         * rendered frame, the network, the controller) is about this long.
         */
        const val LEAD_SEC = 0.05

        /** [out] = [r] turned on by the device-frame rate [w] (rad/s) for [dt] s: r * exp([w]x dt). */
        fun lead(r: DoubleArray, w: DoubleArray, dt: Double, out: DoubleArray) {
            val ax = w[0] * dt
            val ay = w[1] * dt
            val az = w[2] * dt
            val th = sqrt(ax * ax + ay * ay + az * az)
            if (th < 1e-9) {
                System.arraycopy(r, 0, out, 0, 9)
                return
            }
            val kx = ax / th
            val ky = ay / th
            val kz = az / th
            val c = cos(th)
            val s = sin(th)
            val v = 1 - c
            val q =
                doubleArrayOf(
                    c + kx * kx * v, kx * ky * v - kz * s, kx * kz * v + ky * s,
                    ky * kx * v + kz * s, c + ky * ky * v, ky * kz * v - kx * s,
                    kz * kx * v - ky * s, kz * ky * v + kx * s, c + kz * kz * v
                )
            for (i in 0 until 3) for (j in 0 until 3) {
                out[3 * i + j] = r[3 * i] * q[j] + r[3 * i + 1] * q[3 + j] + r[3 * i + 2] * q[6 + j]
            }
        }
        const val STREAM_WIDTH = 1280
        const val STEP = 2
        const val ISO = 800
        const val START_EXPOSURE_US = 6000
        const val MIN_EXPOSURE_US = 500
        const val BLUR_EXPOSURE_US = 8000
        const val MAX_ISO = 3200
        const val MAX_LIGHT_US = BLUR_EXPOSURE_US * MAX_ISO / ISO.toDouble()
        const val LOW = 70f
        const val LOW_LOST = 120f
        const val HIGH = 200f
        const val SEARCHING = "Point the phone at the tree to find where you are."
    }
}
