package com.x3dled.app.playback

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.FlashlightPose
import com.x3dled.core.flashlight.TreeBlob
import com.x3dled.core.flashlight.TreeBlobDetector
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus

/** Supplies the flashlight animation with the phone's pose while it is playing. */
interface AimSource {
    fun start(cloud: LedCloud)

    fun stop()

    /** Pins the phone at [eye] with the sensor frame turned [yawRad] from the tree's (a lock). */
    fun calibrate(eye: DoubleArray, yawRad: Double) = Unit
}

/**
 * Tracks where the phone points: the rotation sensor gives its orientation and the back camera
 * finds the glowing tree in view to pin down where the phone stands (see [FlashlightPose]). The
 * result goes to [FlashlightAnimation.aim]. Without a camera permission or a rotation sensor it
 * degrades gracefully: orientation only, or (with no sensor) the animation's own demo sweep.
 */
class FlashlightTracker(private val context: Context) : AimSource {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var pose: FlashlightPose? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var running = false

    @Volatile private var blob: TreeBlob? = null

    /** The last lock's eye and yaw: applied whenever tracking (re)starts. */
    private var calibration: Pair<DoubleArray, Double>? = null

    @Volatile private var blobAtMs = 0L

    private val rotation = DoubleArray(9)
    private val rotF = FloatArray(9)

    private val sensorListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotF, event.values)
                for (i in 0 until 9) rotation[i] = rotF[i].toDouble()
                val fresh =
                    if (System.currentTimeMillis() - blobAtMs < BLOB_MAX_AGE_MS) blob else null
                val p = pose ?: return
                FlashlightAnimation.aim = p.update(rotation, fresh)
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
        val height =
            cloud.leds.filter { it.status != LedStatus.UNSEEN }.maxOfOrNull { it.z }
                ?: return
        running = true
        val t = HandlerThread("FlashlightTracker").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        val model = cameraModel()
        pose =
            FlashlightPose(height, model ?: CameraModel(0.62, 0.47, 90)).also { p ->
                calibration?.let { (eye, yaw) -> p.calibrate(eye, yaw) }
            }
        sm.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME, h)
        // A lock has fixed the phone's position: the camera is not needed to find the tree.
        if (calibration == null &&
            model != null &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            openCamera(h)
        }
    }

    @Synchronized
    override fun calibrate(eye: DoubleArray, yawRad: Double) {
        calibration = eye to yawRad
        pose?.calibrate(eye, yawRad)
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(sensorListener)
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        session = null
        camera = null
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
        pose = null
        blob = null
        FlashlightAnimation.aim = null
    }

    private fun cameraManager() = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private fun backCameraId(cm: CameraManager): String? =
        cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }

    /** Field of view of the 640x480 stream, from the sensor size and focal length. */
    private fun cameraModel(): CameraModel? =
        runCatching {
            val cm = cameraManager() ?: return null
            val id = backCameraId(cm) ?: return null
            val ch = cm.getCameraCharacteristics(id)
            val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            val focal =
                ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                    ?: return null
            val orientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            var sw = size.width.toDouble()
            var sh = size.height.toDouble()
            val outAspect = STREAM_W.toDouble() / STREAM_H
            if (sw / sh > outAspect) sw = sh * outAspect else sh = sw / outAspect
            CameraModel(sw / 2 / focal, sh / 2 / focal, orientation)
        }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun openCamera(h: Handler) {
        val cm = cameraManager() ?: return
        val id = backCameraId(cm) ?: return
        val r = ImageReader.newInstance(STREAM_W, STREAM_H, ImageFormat.YUV_420_888, 2)
        reader = r
        var lastMs = 0L
        r.setOnImageAvailableListener(
            { rd ->
                val image = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastMs < FRAME_INTERVAL_MS) return@setOnImageAvailableListener
                    lastMs = now
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    val found =
                        TreeBlobDetector.detect(bytes, image.width, image.height, plane.rowStride)
                    blob = found
                    if (found != null) blobAtMs = now
                } finally {
                    image.close()
                }
            },
            h
        )
        runCatching {
            cm.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        startSession(device, r, h)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        camera = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        Log.w(TAG, "camera error $error; continuing on orientation only")
                        device.close()
                        camera = null
                    }
                },
                h
            )
        }.onFailure { Log.w(TAG, "openCamera failed: ${it.message}") }
    }

    @Suppress("DEPRECATION")
    private fun startSession(device: CameraDevice, r: ImageReader, h: Handler) {
        runCatching {
            device.createCaptureSession(
                listOf(r.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val req =
                            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(r.surface)
                                set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                )
                            }
                        runCatching { s.setRepeatingRequest(req.build(), null, h) }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.w(TAG, "camera session configure failed")
                    }
                },
                h
            )
        }.onFailure { Log.w(TAG, "createCaptureSession failed: ${it.message}") }
    }

    private companion object {
        const val TAG = "FlashlightTracker"
        const val STREAM_W = 640
        const val STREAM_H = 480
        const val FRAME_INTERVAL_MS = 100L
        const val BLOB_MAX_AGE_MS = 600L
    }
}
