package com.x3dled.app.playback

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.util.Range
import com.x3dled.core.phonetrack.CameraModel

/** One camera frame's brightness plane, valid only inside the callback (the buffer is reused). */
class LumaFrame(
    val luma: ByteArray,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    /** When the frame was exposed, on the [System.nanoTime] clock. */
    val timeNs: Long
)

/**
 * The back camera as a stream of brightness images, for the trackers that look at the lit tree:
 * a fixed short exposure keeps LEDs as small bright spots on a dark background, and frames come
 * with a timestamp on the [System.nanoTime] clock so they can be lined up with what the tree was
 * showing.
 */
class LumaCamera(private val context: Context, private val handler: Handler) {
    /** A fixed exposure (auto exposure off), or null for the camera's own. */
    data class Exposure(val timeUs: Long, val iso: Int)

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var buffer = ByteArray(0)

    /** The exposure the repeating request asks for (null: the camera's own). */
    @Volatile var exposure: Exposure? = null
        private set

    /** What the camera sees, for the [width] x [height] stream. */
    fun model(width: Int, height: Int): CameraModel? =
        runCatching {
            val ch = characteristics() ?: return null
            val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
            val focal =
                ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                    ?: return null
            val orientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            var sw = size.width.toDouble()
            var sh = size.height.toDouble()
            val outAspect = width.toDouble() / height
            if (sw / sh > outAspect) sw = sh * outAspect else sh = sw / outAspect
            CameraModel(sw / 2 / focal, sh / 2 / focal, orientation)
        }.getOrNull()

    /** The 4:3 stream size nearest [wantWidth], or 640x480. */
    fun pickSize(wantWidth: Int): Pair<Int, Int> =
        runCatching {
            val map =
                characteristics()?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.filter { it.width * 3 == it.height * 4 }
                ?.minByOrNull { kotlin.math.abs(it.width - wantWidth) }
                ?.let { it.width to it.height }
        }.getOrNull() ?: (640 to 480)

    /**
     * Converts a sensor timestamp to the [System.nanoTime] clock: most phones stamp frames with
     * the boot clock, which runs ahead of it by the time spent asleep.
     */
    private fun toNanoTime(sensorNs: Long, realtime: Boolean): Long =
        if (realtime) sensorNs - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()) else sensorNs

    @SuppressLint("MissingPermission")
    fun open(
        width: Int,
        height: Int,
        exposure: Exposure?,
        minIntervalMs: Long,
        onFrame: (LumaFrame) -> Unit,
        onFail: (String) -> Unit
    ) {
        val cm = manager() ?: return onFail("no camera service")
        val id = backId(cm) ?: return onFail("no back camera")
        val realtime =
            characteristics()?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val r = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
        reader = r
        this.exposure = exposure
        var lastMs = 0L
        r.setOnImageAvailableListener(
            { rd ->
                val image = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMs < minIntervalMs) return@setOnImageAvailableListener
                    lastMs = now
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val n = buf.remaining()
                    if (buffer.size < n) buffer = ByteArray(n)
                    buf.get(buffer, 0, n)
                    onFrame(
                        LumaFrame(
                            buffer,
                            image.width,
                            image.height,
                            plane.rowStride,
                            toNanoTime(image.timestamp, realtime)
                        )
                    )
                } finally {
                    image.close()
                }
            },
            handler
        )
        runCatching {
            cm.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        startSession(device, r, onFail)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        camera = null
                        onFail("camera disconnected")
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        camera = null
                        onFail("camera error $error")
                    }
                },
                handler
            )
        }.onFailure { onFail("openCamera: ${it.message}") }
    }

    @Suppress("DEPRECATION")
    private fun startSession(
        device: CameraDevice,
        r: ImageReader,
        onFail: (String) -> Unit
    ) {
        runCatching {
            device.createCaptureSession(
                listOf(r.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        runCatching { repeat(s, device, r) }
                            .onFailure { onFail("capture request: ${it.message}") }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        onFail("camera session configure failed")
                    }
                },
                handler
            )
        }.onFailure { onFail("createCaptureSession: ${it.message}") }
    }

    private fun repeat(s: CameraCaptureSession, device: CameraDevice, r: ImageReader) {
        val e = exposure
        val req =
            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(r.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                if (e != null) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, e.timeUs * 1000L)
                    set(CaptureRequest.SENSOR_SENSITIVITY, e.iso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }
            }
        s.setRepeatingRequest(req.build(), null, handler)
    }

    /** Changes the fixed exposure of a running stream. */
    fun setExposure(e: Exposure) {
        exposure = e
        val s = session ?: return
        val d = camera ?: return
        val r = reader ?: return
        runCatching { repeat(s, d, r) }.onFailure { Log.w(TAG, "setExposure: ${it.message}") }
    }

    fun close() {
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.close() }
        session = null
        camera = null
        reader = null
    }

    private fun manager() = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private fun backId(cm: CameraManager): String? =
        cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }

    private fun characteristics(): CameraCharacteristics? {
        val cm = manager() ?: return null
        val id = backId(cm) ?: return null
        return cm.getCameraCharacteristics(id)
    }

    private companion object {
        const val TAG = "LumaCamera"
    }
}
