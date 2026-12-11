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
import kotlin.math.hypot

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
 * Camera frames arrive on one thread and are localised on another; frames that arrive while the
 * localizer is busy are dropped.
 */
class FlashlightTracker(private val context: Context) : AimSource {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var thread: HandlerThread? = null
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

    @Volatile private var busy = false
    @Volatile private var wantRecording = false
    @Volatile private var useGpu = false
    @Volatile private var listener: ((AimStatus?) -> Unit)? = null

    // Worker-thread state.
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
    private var lastLogMs = 0L
    private var framesSinceLog = 0
    private var fixesSinceLog = 0

    private val sensorListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotF, event.values)
                synchronized(rotation) { for (i in 0 until 9) rotation[i] = rotF[i].toDouble() }
                haveRotation = true
                val p = pose ?: return
                // No beam until the camera has found the tree: a guessed one points anywhere.
                FlashlightAnimation.aim = synchronized(poseLock) { if (p.calibrated) p.update(rotation, null) else null }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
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
        val cam = LumaCamera(context, h)
        val (w, hgt) = cam.pickSize(STREAM_WIDTH)
        val model = cam.model(w, hgt)
        // A fresh start: the rotation sensor's heading starts from a new, arbitrary reference, so
        // no earlier position or heading carries over.
        pose = FlashlightPose(height, model ?: CameraModel(0.62, 0.47, 90))
        FlashlightAnimation.aim = null
        FlashlightAnimation.searching = true
        sm.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME, h)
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
        val wk = HandlerThread("FlashlightLoc").apply { start() }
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
                val rot = synchronized(rotation) { rotation.copyOf() }
                val timeNs = f.timeNs
                val exposure = cam.exposure?.timeUs?.toInt() ?: 0
                wh.post {
                    try {
                        process(img, sw, sh, timeNs, rot, exposure)
                    } catch (e: Throwable) {
                        Log.w(TAG, "localizer failed", e)
                    } finally {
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
        cpu = CpuPoseScorer(1)
        tracker = PassiveTracker(cloud, model, w, h, STEP, scorerFor(useGpu))
        meta =
            FlashlightRecording.Meta(
                w, h, STEP, model.tanHalfX, model.tanHalfY, model.sensorOrientation, cloud.treeId,
                System.currentTimeMillis(), note = "flashlight"
            )
        if (wantRecording) openWriter()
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
        adjustExposure(tr.lastSpots, img)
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
     * Keeps the LEDs bright but unsaturated: the median strong spot between [LOW] and [HIGH].
     * Exposure time stops at [BLUR_EXPOSURE_US] (a waved phone smears longer exposures); past
     * that the gain goes up instead.
     */
    private fun adjustExposure(spots: Spots, img: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastExpChangeMs < 400) return
        var factor = 1.0
        if (spots.count >= 15) {
            val k = minOf(spots.count, 60)
            val peaks = spots.peak.copyOf(k).also { it.sort() }
            val p = peaks[k / 2]
            if (p > HIGH) factor = 0.7 else if (p < LOW) factor = 1.4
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
        workerHandler?.post {
            closeWriter()
            runCatching { gpu?.close() }
            runCatching { cpu?.close() }
            gpu = null
            gpuTried = false
            cpu = null
            tracker = null
        }
        worker?.quitSafely()
        worker = null
        workerHandler = null
        pose = null
        busy = false
        haveRotation = false
        FlashlightAnimation.aim = null
        FlashlightAnimation.searching = false
        publish(null)
    }

    private companion object {
        const val TAG = "FlashlightTracker"
        const val STREAM_WIDTH = 1280
        const val STEP = 2
        const val ISO = 800
        const val START_EXPOSURE_US = 6000
        const val MIN_EXPOSURE_US = 500
        const val BLUR_EXPOSURE_US = 8000
        const val MAX_ISO = 3200
        const val MAX_LIGHT_US = BLUR_EXPOSURE_US * MAX_ISO / ISO.toDouble()
        const val LOW = 100f
        const val HIGH = 230f
        const val SEARCHING = "Point the phone at the tree to find where you are."
    }
}
