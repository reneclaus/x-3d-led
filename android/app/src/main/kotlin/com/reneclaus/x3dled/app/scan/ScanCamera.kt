package com.reneclaus.x3dled.app.scan

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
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
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings

/**
 * Camera2 control for the color scan: the back camera in a standard session at the scan's
 * frame rate with manual exposure and ISO, continuous autofocus, daylight white balance and no
 * stabilization, feeding one surface (the GPU pipeline); where the camera lacks one of these, the
 * nearest it offers ([CameraPlan]). What the camera actually did is in each capture result.
 */
class ScanCamera(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("ScanCamera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    // What the repeating request streams to, for [setExposure].
    private var target: Surface? = null
    private var settings: ColorScanSettings? = null

    @Volatile var resultListener: ((TotalCaptureResult) -> Unit)? = null

    @Volatile var error: String? = null
        private set

    val cameraId: String = pickBackCamera()

    val characteristics: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    /** What the camera offers; the repeating request only asks for that ([CameraPlan]). */
    val caps: CameraCaps = CameraCaps.of(characteristics)

    // Auto white balance locked ([lockWhiteBalance]); read on the camera thread.
    private var awbLocked = false

    private fun pickBackCamera(): String =
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.first()

    /** Opens the camera (if needed) and starts streaming into [target]; [onReady] gets an error or null. */
    @SuppressLint("MissingPermission")
    fun open(target: Surface, settings: ColorScanSettings, onReady: (String?) -> Unit) {
        handler.post {
            closeSessionOnThread()
            error = null
            val dev = device
            if (dev != null) {
                createSession(dev, target, settings, onReady)
                return@post
            }
            try {
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            device = camera
                            createSession(camera, target, settings, onReady)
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
        target: Surface,
        settings: ColorScanSettings,
        onReady: (String?) -> Unit
    ) {
        val cb =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    this@ScanCamera.target = target
                    this@ScanCamera.settings = settings
                    onReady(startRepeating(s, dev, target, settings))
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("Camera session configuration failed", onReady)
                }
            }
        try {
            dev.createCaptureSession(listOf(target), cb, handler)
        } catch (t: Throwable) {
            fail("createSession: ${t.message}", onReady)
        }
    }

    private fun startRepeating(
        s: CameraCaptureSession,
        dev: CameraDevice,
        target: Surface,
        settings: ColorScanSettings
    ): String? =
        try {
            // Only what the camera offers: the stream size and frame rate were chosen by the
            // caller's plan, exposure and ISO are clamped to the camera's ranges here.
            val plan = CameraPlan.resolve(caps, settings, chooseStream = false)
            val ps = plan.settings
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(target)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            plan.aeFpsRange?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.last)) }
            if (plan.manualExposure) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ps.exposureUs * 1000L)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, ps.iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / ps.fps)
            } else {
                // No manual control: auto exposure as dark as it goes keeps the LEDs smallest.
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, plan.aeCompensation)
            }
            // Fixed white balance so LED colors stay comparable across frames (or auto, locked
            // once the scan starts).
            b.set(CaptureRequest.CONTROL_AWB_MODE, plan.awbMode)
            if (plan.lockAwbAtStart && awbLocked) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            plan.afMode?.let { b.set(CaptureRequest.CONTROL_AF_MODE, it) }
            if (plan.oisOff) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            if (plan.videoStabilizationOff) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            if (plan.edgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            if (plan.noiseReductionFast) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            s.setRepeatingRequest(
                b.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        resultListener?.invoke(result)
                    }
                },
                handler
            )
            null
        } catch (t: Throwable) {
            val msg = "Capture request failed: ${t.message}"
            error = msg
            Log.e(TAG, msg, t)
            msg
        }

    /**
     * Locks (or unlocks) the auto white balance of the running stream, where the plan uses one
     * ([CameraPlan.lockAwbAtStart]); a fixed white balance needs no lock.
     */
    fun lockWhiteBalance(lock: Boolean) {
        handler.post {
            if (awbLocked == lock) return@post
            awbLocked = lock
            val s = session ?: return@post
            val dev = device ?: return@post
            val t = target ?: return@post
            val cur = settings ?: return@post
            startRepeating(s, dev, t, cur)
        }
    }

    /** Changes the manual exposure (time and ISO) of the running stream; ignored when not streaming. */
    fun setExposure(exposureUs: Int, iso: Int) {
        handler.post {
            val s = session ?: return@post
            val dev = device ?: return@post
            val t = target ?: return@post
            val cur = settings ?: return@post
            if (cur.exposureUs == exposureUs && cur.iso == iso) return@post
            val next = cur.copy(exposureUs = exposureUs, iso = iso)
            settings = next
            startRepeating(s, dev, t, next)
        }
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
        target = null
        settings = null
        awbLocked = false
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "ScanCamera"
    }
}
