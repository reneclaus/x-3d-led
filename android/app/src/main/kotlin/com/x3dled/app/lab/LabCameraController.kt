package com.x3dled.app.lab

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import com.x3dled.core.lab.LabCameraMode
import com.x3dled.core.lab.LabExposureMode
import com.x3dled.core.lab.LabFocusMode
import com.x3dled.core.lab.LabSettings
import kotlin.math.roundToInt

/**
 * Camera2 control for the capture lab: a standard session (manual exposure possible) or a
 * constrained high-speed session (120/240 fps, limited controls) with one output surface.
 * Every request setting is best effort; what the camera actually did is in each capture result.
 */
class LabCameraController(context: Context, private val onEvent: (String, String) -> Unit) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("LabCamera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surfaces: List<Surface> = emptyList()
    private var mode: LabCameraMode? = null

    @Volatile var resultListener: ((TotalCaptureResult) -> Unit)? = null

    @Volatile var error: String? = null
        private set

    val cameraId: String = pickBackCamera()

    val characteristics: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    private fun pickBackCamera(): String =
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.first()

    /**
     * Opens the camera (if needed) and (re)creates the capture session for [settings] with
     * [targets] as outputs: the GL preview surface, plus the video encoder's input surface while
     * recording. The encoder must be a direct camera output: in a high-speed session it is the
     * only output type that receives every frame (preview-type outputs are paced to ~90 fps,
     * or 30 fps next to a video output).
     */
    @SuppressLint("MissingPermission")
    fun open(targets: List<Surface>, settings: LabSettings, aeLocked: Boolean, onReady: (String?) -> Unit) {
        handler.post {
            Log.i(TAG, "open ${settings.cameraMode} with ${targets.size} outputs: device=${device != null}")
            closeSessionOnThread()
            error = null
            surfaces = targets
            mode = settings.cameraMode
            val dev = device
            if (dev != null) {
                createSession(dev, targets, settings, aeLocked, onReady)
                return@post
            }
            try {
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            Log.i(TAG, "onOpened")
                            device = camera
                            createSession(camera, targets, settings, aeLocked, onReady)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            device = null
                            fail("Camera disconnected", onReady)
                        }

                        override fun onError(camera: CameraDevice, err: Int) {
                            camera.close()
                            device = null
                            fail("Camera error $err", onReady)
                        }
                    },
                    handler
                )
            } catch (t: Throwable) {
                fail("openCamera: ${t.message}", onReady)
            }
        }
    }

    private fun fail(msg: String, onReady: (String?) -> Unit) {
        error = msg
        Log.e(TAG, msg)
        onReady(msg)
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        dev: CameraDevice,
        targets: List<Surface>,
        settings: LabSettings,
        aeLocked: Boolean,
        onReady: (String?) -> Unit
    ) {
        val cb =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    Log.i(TAG, "onConfigured ${settings.cameraMode}")
                    session = s
                    val err = applyOnThread(settings, aeLocked)
                    Log.i(TAG, "repeating request set: ${err ?: "ok"}")
                    onReady(err)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("Session configuration failed for ${settings.cameraMode.label}", onReady)
                }
            }
        Log.i(TAG, "createSession ${settings.cameraMode}")
        try {
            if (settings.cameraMode.highSpeed) {
                dev.createConstrainedHighSpeedCaptureSession(targets, cb, handler)
            } else {
                dev.createCaptureSession(targets, cb, handler)
            }
        } catch (t: Throwable) {
            fail("createSession: ${t.message}", onReady)
        }
    }

    /** Re-issues the repeating request with new exposure/focus settings. */
    fun apply(settings: LabSettings, aeLocked: Boolean, exposureUs: Int? = null, iso: Int? = null) {
        handler.post { applyOnThread(settings, aeLocked, exposureUs, iso) }
    }

    private fun applyOnThread(
        settings: LabSettings,
        aeLocked: Boolean,
        exposureUs: Int? = null,
        iso: Int? = null
    ): String? {
        val s = session ?: return "No session"
        val dev = device ?: return "No camera"
        val targets = surfaces.ifEmpty { return "No surface" }
        return try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            targets.forEach { b.addTarget(it) }
            fillRequest(b, settings, aeLocked, exposureUs ?: settings.exposureUs, iso ?: settings.iso)
            val cb =
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        resultListener?.invoke(result)
                    }
                }
            if (s is CameraConstrainedHighSpeedCaptureSession) {
                val list =
                    try {
                        s.createHighSpeedRequestList(b.build())
                    } catch (e: IllegalArgumentException) {
                        onEvent("camera", "high-speed request rejected (${e.message}); using minimal request")
                        val m = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        targets.forEach { m.addTarget(it) }
                        val fps = settings.cameraMode.fps
                        m.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
                        m.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps(settings.evCompensation))
                        m.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                        s.createHighSpeedRequestList(m.build())
                    }
                s.setRepeatingBurst(list, cb, handler)
            } else {
                s.setRepeatingRequest(b.build(), cb, handler)
            }
            null
        } catch (t: Throwable) {
            val msg = "Capture request failed: ${t.message}"
            error = msg
            Log.e(TAG, msg, t)
            msg
        }
    }

    private fun evSteps(ev: Double): Int {
        val step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val range = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val perEv = if (step != null && step.toDouble() > 0) 1.0 / step.toDouble() else 6.0
        val v = (ev * perEv).roundToInt()
        return if (range != null) v.coerceIn(range.lower, range.upper) else v
    }

    private fun fillRequest(
        b: CaptureRequest.Builder,
        settings: LabSettings,
        aeLocked: Boolean,
        exposureUs: Int,
        iso: Int
    ) {
        val fps = settings.cameraMode.fps
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        if (settings.exposureMode == LabExposureMode.MANUAL) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureUs * 1000L)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps(settings.evCompensation))
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
        }
        // Fixed white balance so LED colours stay comparable across frames and takes.
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
        if (settings.focusMode == LabFocusMode.FIXED) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                (1.0 / settings.focusDistanceM.coerceAtLeast(0.1)).toFloat()
            )
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        b.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (settings.opticalStabilization) {
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            } else {
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            }
        )
        b.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
    }

    fun close() {
        val latch = java.util.concurrent.CountDownLatch(1)
        handler.post {
            closeSessionOnThread()
            device?.close()
            device = null
            latch.countDown()
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun closeSessionOnThread() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "LabCamera"
    }
}
