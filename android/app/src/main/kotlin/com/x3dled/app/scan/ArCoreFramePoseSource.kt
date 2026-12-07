package com.x3dled.app.scan

import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.GrayscaleFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Live [FramePoseSource] backed by Google ARCore `Session`, capturing CPU Y-plane grayscale frames
 * and 6-DoF poses transformed into Z-up OpenCV coordinates via [ArCorePoseConverter].
 */
class ArCoreFramePoseSource(private val context: Context, private val scope: CoroutineScope) :
    FramePoseSource {
    private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 4)
    override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()

    private var session: Session? = null
    private var captureJob: Job? = null

    fun isAvailable(): Boolean = runCatching {
        val avail = ArCoreApk.getInstance().checkAvailability(context)
        avail.isSupported && !avail.isTransient
    }.getOrDefault(false)

    override suspend fun start() {
        stop()
        if (!isAvailable()) {
            throw IllegalStateException(
                "ARCore is not available on this device. Use Demo / Replay Scan instead."
            )
        }
        val arSession = Session(context)
        val filter =
            CameraConfigFilter(arSession).apply {
                facingDirection = CameraConfig.FacingDirection.BACK
            }
        val configs = arSession.getSupportedCameraConfigs(filter)
        val preferred =
            configs.firstOrNull {
                val sz = it.imageSize
                sz.width == 640 && sz.height == 480
            } ?: configs.firstOrNull()
        if (preferred != null) {
            arSession.cameraConfig = preferred
        }

        val config =
            Config(arSession).apply {
                focusMode = Config.FocusMode.FIXED
                updateMode = Config.UpdateMode.BLOCKING
            }
        arSession.configure(config)
        arSession.resume()
        session = arSession

        captureJob =
            scope.launch(Dispatchers.Default) {
                var frameIndex = 0
                val tStartNs = System.nanoTime()
                while (isActive) {
                    val frame =
                        runCatching { arSession.update() }.getOrNull() ?: continue
                    val camera = frame.camera
                    val health =
                        when (camera.trackingState) {
                            TrackingState.TRACKING -> TrackingHealth.TRACKING
                            TrackingState.PAUSED ->
                                when (camera.trackingFailureReason) {
                                    TrackingFailureReason.INSUFFICIENT_LIGHT,
                                    TrackingFailureReason.INSUFFICIENT_FEATURES ->
                                        TrackingHealth.INSUFFICIENT_FEATURES
                                    TrackingFailureReason.EXCESSIVE_MOTION ->
                                        TrackingHealth.EXCESSIVE_MOTION
                                    else -> TrackingHealth.PAUSED
                                }
                            else -> TrackingHealth.PAUSED
                        }

                    val cpuImage = runCatching { frame.acquireCameraImage() }.getOrNull()
                    if (cpuImage == null) {
                        delay(10L)
                        continue
                    }

                    try {
                        val width = cpuImage.width
                        val height = cpuImage.height
                        val yPlane = cpuImage.planes[0]
                        val yBuffer = yPlane.buffer
                        val rowStride = yPlane.rowStride
                        val pixelStride = yPlane.pixelStride
                        val luma = ByteArray(width * height)
                        if (pixelStride == 1 && rowStride == width) {
                            yBuffer.get(luma)
                        } else {
                            for (row in 0 until height) {
                                val rowStart = row * rowStride
                                val dstStart = row * width
                                for (col in 0 until width) {
                                    luma[dstStart + col] =
                                        yBuffer.get(rowStart + col * pixelStride)
                                }
                            }
                        }

                        val arIntr = camera.imageIntrinsics
                        val focal = arIntr.focalLength
                        val pp = arIntr.principalPoint
                        val intrinsics =
                            CameraIntrinsics(
                                width = width,
                                height = height,
                                fx = focal[0].toDouble(),
                                fy = focal[1].toDouble(),
                                cx = pp[0].toDouble(),
                                cy = pp[1].toDouble()
                            )

                        val arPose = camera.pose
                        val convertedPose =
                            ArCorePoseConverter.convert(
                                arTx = arPose.tx().toDouble(),
                                arTy = arPose.ty().toDouble(),
                                arTz = arPose.tz().toDouble(),
                                arQx = arPose.qx().toDouble(),
                                arQy = arPose.qy().toDouble(),
                                arQz = arPose.qz().toDouble(),
                                arQw = arPose.qw().toDouble()
                            )

                        val tsMs = (frame.timestamp - tStartNs).coerceAtLeast(0L) / 1_000_000.0
                        _frames.emit(
                            CapturedFrame(
                                frameIndex = frameIndex++,
                                timestampMs = tsMs,
                                pose = convertedPose,
                                intrinsics = intrinsics,
                                image = GrayscaleFrame(width, height, luma),
                                trackingHealth = health
                            )
                        )
                    } finally {
                        cpuImage.close()
                    }
                }
            }
    }

    override suspend fun stop() {
        captureJob?.cancel()
        captureJob = null
        session?.let {
            runCatching { it.pause() }
            runCatching { it.close() }
        }
        session = null
    }
}
