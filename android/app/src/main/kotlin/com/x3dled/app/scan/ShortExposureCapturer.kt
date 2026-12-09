package com.x3dled.app.scan

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.x3dled.core.model.GrayscaleFrame
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Short-exposure capture experiment (DECISIONS.md 6.19).
 *
 * ARCore owns the repeating request and its auto-exposure in shared-camera mode, so this class
 * only adds one-off `captureBurst()` requests with manual exposure, targeting its own
 * [ImageReader] (never ARCore's surfaces, so ARCore never sees a dark frame). Exposures are set
 * relative to what ARCore's auto-exposure chose most recently, read from ARCore's capture results.
 *
 * ARCore may also route its own repeating frames into [surface]; images are matched to our
 * requests by sensor timestamp and everything else is dropped. All camera callbacks and the image
 * listener run on [handler], so the matching state needs no locking.
 */
class ShortExposureCapturer(
    private val width: Int,
    private val height: Int,
    private val intervalMs: Long,
    private val evStops: List<Double>,
    private val handler: Handler,
    private val toSessionMs: (sensorTimestampNs: Long) -> Double,
    private val onFrame: (ShortExposureCapture) -> Unit
) {
    private data class ArCoreExposure(
        val exposureTimeNs: Long,
        val sensitivityIso: Int,
        val frameDurationNs: Long?,
        val focusDistance: Float?,
        val cropRegion: Rect?,
        val oisMode: Int?,
        val videoStabilizationMode: Int?,
        val distortionCorrectionMode: Int?
    )

    private data class RequestInfo(
        val burstId: Int,
        val burstIndex: Int,
        val evStops: Double,
        val requestedExposureTimeNs: Long,
        val requestedSensitivityIso: Int,
        val referenceExposureTimeNs: Long,
        val referenceSensitivityIso: Int
    )

    private class Pending(val createdMs: Long) {
        var info: RequestInfo? = null
        var luma: ByteArray? = null
        var completed = false
        var exposureTimeNs: Long? = null
        var sensitivityIso: Int? = null
        var frameDurationNs: Long? = null
    }

    private val reader: ImageReader =
        ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 4)
    val surface: Surface get() = reader.surface

    @Volatile
    private var latestArCore: ArCoreExposure? = null
    private val inFlight = AtomicInteger(0)
    private val pendingByTs = HashMap<Long, Pending>()
    private val unmatchedImages = ArrayDeque<Pair<Long, ByteArray>>()
    private var emittedCount = 0
    private var failedCount = 0

    init {
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
    }

    /** Register with `SharedCamera.setCaptureCallback` to follow ARCore's auto-exposure. */
    val arCoreCaptureCallback: CameraCaptureSession.CaptureCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                if (request.tag is RequestInfo) return
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                latestArCore =
                    ArCoreExposure(
                        exposureTimeNs = exp,
                        sensitivityIso = iso,
                        frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                        focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                        cropRegion = result.get(CaptureResult.SCALER_CROP_REGION),
                        oisMode = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
                        videoStabilizationMode =
                        result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE),
                        distortionCorrectionMode =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            result.get(CaptureResult.DISTORTION_CORRECTION_MODE)
                        } else {
                            null
                        }
                    )
            }
        }

    private val shortCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                timestamp: Long,
                frameNumber: Long
            ) {
                val info = request.tag as? RequestInfo ?: return
                pendingFor(timestamp).info = info
                tryEmit(timestamp)
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val info = request.tag as? RequestInfo ?: return
                inFlight.decrementAndGet()
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val p = pendingFor(ts)
                p.info = info
                p.completed = true
                p.exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                p.sensitivityIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                p.frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION)
                tryEmit(ts)
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure
            ) {
                if (request.tag !is RequestInfo) return
                inFlight.decrementAndGet()
                failedCount++
                Log.w(TAG, "Short-exposure capture failed (reason=${failure.reason})")
            }
        }

    /**
     * Starts the periodic bursts on [session]. Returns `null` (and captures nothing) if the
     * camera lacks manual sensor control.
     */
    fun start(
        session: CameraCaptureSession,
        device: CameraDevice,
        characteristics: CameraCharacteristics,
        scope: CoroutineScope
    ): Job? {
        val capabilities =
            characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in capabilities) {
            Log.w(TAG, "Camera lacks MANUAL_SENSOR; short-exposure captures disabled")
            return null
        }
        val expRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        if (expRange == null || isoRange == null || evStops.isEmpty()) return null
        Log.i(
            TAG,
            "Short-exposure captures every ${intervalMs}ms at EV -$evStops " +
                "(exposure ${expRange.lower}..${expRange.upper} ns, ISO $isoRange)"
        )

        return scope.launch(Dispatchers.Default) {
            // Let ARCore initialize tracking before we start taking frames away from it.
            delay(START_DELAY_MS)
            var burstId = 0
            while (isActive) {
                val ref = latestArCore
                if (ref != null) {
                    val requests =
                        evStops.mapIndexed { idx, ev ->
                            val factor = 2.0.pow(ev)
                            val product =
                                ref.exposureTimeNs.toDouble() * ref.sensitivityIso / factor
                            val maxExp =
                                minOf(expRange.upper, ref.frameDurationNs ?: expRange.upper)
                            val exp =
                                (ref.exposureTimeNs / factor).toLong()
                                    .coerceIn(expRange.lower, maxOf(expRange.lower, maxExp))
                            val iso =
                                (product / exp).roundToInt().coerceIn(
                                    isoRange.lower,
                                    isoRange.upper
                                )
                            buildRequest(
                                device,
                                ref,
                                RequestInfo(
                                    burstId = burstId,
                                    burstIndex = idx,
                                    evStops = ev,
                                    requestedExposureTimeNs = exp,
                                    requestedSensitivityIso = iso,
                                    referenceExposureTimeNs = ref.exposureTimeNs,
                                    referenceSensitivityIso = ref.sensitivityIso
                                )
                            )
                        }
                    inFlight.addAndGet(requests.size)
                    try {
                        session.captureBurst(requests, shortCallback, handler)
                        burstId++
                    } catch (e: Exception) {
                        inFlight.addAndGet(-requests.size)
                        Log.w(TAG, "captureBurst failed: ${e.message}")
                        if (e is IllegalStateException) break
                    }
                }
                delay(intervalMs)
            }
        }
    }

    fun close() {
        handler.post {
            pendingByTs.clear()
            unmatchedImages.clear()
            Log.i(TAG, "Short-exposure frames: emitted=$emittedCount failed=$failedCount")
        }
        runCatching { reader.close() }
    }

    private fun buildRequest(
        device: CameraDevice,
        ref: ArCoreExposure,
        info: RequestInfo
    ): CaptureRequest {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(reader.surface)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, info.requestedExposureTimeNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, info.requestedSensitivityIso)
        ref.frameDurationNs?.let { b.set(CaptureRequest.SENSOR_FRAME_DURATION, it) }
        // Keep the geometry identical to ARCore's frames so ARCore's intrinsics still apply.
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        ref.focusDistance?.let { b.set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
        ref.cropRegion?.let { b.set(CaptureRequest.SCALER_CROP_REGION, it) }
        ref.oisMode?.let { b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, it) }
        ref.videoStabilizationMode?.let {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, it)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ref.distortionCorrectionMode?.let {
                b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, it)
            }
        }
        b.setTag(info)
        return b.build()
    }

    private fun pendingFor(ts: Long): Pending {
        val nowMs = SystemClock.elapsedRealtime()
        pendingByTs.entries.removeAll { nowMs - it.value.createdMs > STALE_MS }
        val p = pendingByTs.getOrPut(ts) { Pending(nowMs) }
        if (p.luma == null) {
            val match = unmatchedImages.firstOrNull { it.first == ts }
            if (match != null) {
                p.luma = match.second
                unmatchedImages.remove(match)
            }
        }
        return p
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = runCatching { r.acquireNextImage() }.getOrNull() ?: return
        try {
            val ts = image.timestamp
            val p = pendingByTs[ts]
            if (p != null) {
                p.luma = copyLumaPlane(image)
                tryEmit(ts)
            } else if (inFlight.get() > 0) {
                // The image may beat onCaptureStarted; keep a few until a request claims them.
                unmatchedImages.addLast(ts to copyLumaPlane(image))
                while (unmatchedImages.size > MAX_UNMATCHED) unmatchedImages.removeFirst()
            }
        } finally {
            image.close()
        }
    }

    private fun tryEmit(ts: Long) {
        val p = pendingByTs[ts] ?: return
        val info = p.info ?: return
        val luma = p.luma ?: return
        if (!p.completed) return
        pendingByTs.remove(ts)
        emittedCount++
        onFrame(
            ShortExposureCapture(
                timestampMs = toSessionMs(ts),
                sensorTimestampNs = ts,
                image = GrayscaleFrame(width, height, luma),
                burstId = info.burstId,
                burstIndex = info.burstIndex,
                evStops = info.evStops,
                requestedExposureTimeNs = info.requestedExposureTimeNs,
                requestedSensitivityIso = info.requestedSensitivityIso,
                referenceExposureTimeNs = info.referenceExposureTimeNs,
                referenceSensitivityIso = info.referenceSensitivityIso,
                exposureTimeNs = p.exposureTimeNs,
                sensitivityIso = p.sensitivityIso,
                frameDurationNs = p.frameDurationNs
            )
        )
    }

    companion object {
        private const val TAG = "ShortExposureCapturer"
        private const val START_DELAY_MS = 1_500L
        private const val STALE_MS = 3_000L
        private const val MAX_UNMATCHED = 4
    }
}

/** Copies the Y plane of a YUV image into a tightly packed `width * height` array. */
internal fun copyLumaPlane(image: Image): ByteArray {
    val width = image.width
    val height = image.height
    val plane = image.planes[0]
    val buffer = plane.buffer
    buffer.rewind()
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val luma = ByteArray(width * height)
    if (pixelStride == 1 && rowStride == width) {
        buffer.get(luma)
    } else if (pixelStride == 1) {
        for (row in 0 until height) {
            buffer.position(row * rowStride)
            buffer.get(luma, row * width, width)
        }
    } else {
        for (row in 0 until height) {
            val rowStart = row * rowStride
            val dstStart = row * width
            for (col in 0 until width) {
                luma[dstStart + col] = buffer.get(rowStart + col * pixelStride)
            }
        }
    }
    return luma
}
