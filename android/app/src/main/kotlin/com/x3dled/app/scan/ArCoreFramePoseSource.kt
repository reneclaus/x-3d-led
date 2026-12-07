package com.x3dled.app.scan

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.SurfaceKind
import com.x3dled.core.model.Vec3
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Minimal 1x1 PBuffer OpenGL ES 2.0 context providing the `GL_TEXTURE_EXTERNAL_OES` camera texture
 * required by ARCore's `Session.update()` even without a GLSurfaceView.
 */
private class HeadlessEglContext {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    var oesTextureId: Int = 0
        private set

    fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "Unable to obtain EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "Unable to initialize EGL" }

        val configAttribs =
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE,
                8,
                EGL14.EGL_GREEN_SIZE,
                8,
                EGL14.EGL_BLUE_SIZE,
                8,
                EGL14.EGL_ALPHA_SIZE,
                8,
                EGL14.EGL_NONE
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)) {
            "Unable to choose EGL config"
        }
        val eglConfig = configs[0] ?: error("No matching EGL config")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "Unable to create EGL context" }

        val surfAttribs =
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        surface = EGL14.eglCreatePbufferSurface(display, eglConfig, surfAttribs, 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "Unable to create EGL pbuffer surface" }

        check(EGL14.eglMakeCurrent(display, surface, surface, context)) {
            "Unable to make headless EGL context current"
        }

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
    }

    fun release() {
        if (oesTextureId != 0 && display != EGL14.EGL_NO_DISPLAY) {
            val tex = intArrayOf(oesTextureId)
            runCatching { GLES20.glDeleteTextures(1, tex, 0) }
            oesTextureId = 0
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        surface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }
}

/**
 * Live [FramePoseSource] backed by Google ARCore `Session`, running on a dedicated headless
 * OpenGL ES thread and capturing CPU Y-plane grayscale frames + 6-DoF Z-up OpenCV poses.
 */
class ArCoreFramePoseSource(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sessionStartMonoNsProvider: () -> Long = { System.nanoTime() }
) : FramePoseSource {
    private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 8)
    override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()

    private var session: Session? = null
    private var eglContext: HeadlessEglContext? = null
    private var glDispatcher: ExecutorCoroutineDispatcher? = null
    private var captureJob: Job? = null

    @Volatile
    private var latestPlanes: List<RoomPlane> = emptyList()

    override fun snapshotRoomPlanes(): List<RoomPlane> = latestPlanes

    suspend fun awaitAvailability(): Boolean {
        repeat(10) {
            val avail = runCatching {
                ArCoreApk.getInstance().checkAvailability(context)
            }.getOrNull()
            if (avail != null && !avail.isTransient) {
                return avail.isSupported
            }
            delay(150L)
        }
        return runCatching {
            ArCoreApk.getInstance().checkAvailability(context).isSupported
        }.getOrDefault(false)
    }

    override suspend fun start() {
        stop()
        if (!awaitAvailability()) {
            throw IllegalStateException(
                "ARCore is not available on this device. Use Demo / Replay Scan instead."
            )
        }

        val dispatcher =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "ARCore-GL-Thread").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        glDispatcher = dispatcher

        withContext(dispatcher) {
            val egl = HeadlessEglContext().also { it.init() }
            eglContext = egl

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
                } ?: configs
                    .filter { it.imageSize.width >= 480 && it.imageSize.height >= 360 }
                    .minByOrNull { it.imageSize.width * it.imageSize.height }
                    ?: configs.firstOrNull()
            if (preferred != null) {
                arSession.cameraConfig = preferred
            }
            val selectedSize = arSession.cameraConfig.imageSize

            val config =
                Config(arSession).apply {
                    focusMode = Config.FocusMode.FIXED
                    updateMode = Config.UpdateMode.BLOCKING
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                }
            latestPlanes = emptyList()
            arSession.configure(config)
            arSession.setCameraTextureName(egl.oesTextureId)
            arSession.setDisplayGeometry(0, selectedSize.width, selectedSize.height)
            arSession.resume()
            session = arSession
            Log.i(
                TAG,
                "ARCore session started (${selectedSize.width}x${selectedSize.height}, " +
                    "tex=${egl.oesTextureId})"
            )
        }

        val activeDispatcher = dispatcher
        captureJob =
            scope.launch(activeDispatcher) {
                _frames.subscriptionCount.first { it > 0 }
                val arSession = session ?: return@launch
                var frameIndex = 0
                var detectedBootToMonoOffsetNs: Long? = null

                while (isActive) {
                    val frame =
                        try {
                            arSession.update()
                        } catch (e: Exception) {
                            Log.w(TAG, "arSession.update() failed: ${e.message}", e)
                            delay(20L)
                            continue
                        }

                    val cpuImage =
                        try {
                            frame.acquireCameraImage()
                        } catch (_: NotYetAvailableException) {
                            delay(10L)
                            continue
                        } catch (e: Exception) {
                            Log.w(TAG, "acquireCameraImage() failed: ${e.message}", e)
                            delay(10L)
                            continue
                        }

                    try {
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

                        val width = cpuImage.width
                        val height = cpuImage.height
                        val yPlane = cpuImage.planes[0]
                        val yBuffer = yPlane.buffer
                        yBuffer.rewind()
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

                        // Map ARCore timestamp (usually CLOCK_BOOTTIME) to CLOCK_MONOTONIC
                        if (detectedBootToMonoOffsetNs == null) {
                            val nowMono = System.nanoTime()
                            val nowBoot = SystemClock.elapsedRealtimeNanos()
                            val dBoot = abs(frame.timestamp - nowBoot)
                            val dMono = abs(frame.timestamp - nowMono)
                            detectedBootToMonoOffsetNs =
                                if (dBoot < dMono) nowMono - nowBoot else 0L
                        }
                        val frameMonoNs = frame.timestamp + (detectedBootToMonoOffsetNs ?: 0L)
                        val tsMs = (frameMonoNs - sessionStartMonoNsProvider()) / 1_000_000.0
                        if (frameIndex % 20 == 0) {
                            latestPlanes = extractPlanes(arSession)
                        }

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
        val job = captureJob
        captureJob = null
        job?.cancel()

        val dispatcher = glDispatcher
        if (dispatcher != null) {
            runCatching {
                withContext(dispatcher) {
                    session?.let { s ->
                        runCatching { latestPlanes = extractPlanes(s) }
                        runCatching { s.pause() }
                        runCatching { s.close() }
                    }
                    session = null
                    eglContext?.release()
                    eglContext = null
                }
            }
            glDispatcher = null
            runCatching { dispatcher.close() }
        } else {
            session?.let {
                runCatching { it.pause() }
                runCatching { it.close() }
            }
            session = null
        }
    }

    private fun extractPlanes(arSession: Session): List<RoomPlane> {
        val result = ArrayList<RoomPlane>()
        val worldTmp = FloatArray(3)
        val localTmp = FloatArray(3)
        for (plane in arSession.getAllTrackables(Plane::class.java)) {
            if (plane.subsumedBy != null || plane.trackingState != TrackingState.TRACKING) continue
            val area = plane.extentX * plane.extentZ
            if (area < 0.12f) continue
            val kind =
                when (plane.type) {
                    Plane.Type.HORIZONTAL_UPWARD_FACING -> SurfaceKind.FLOOR
                    Plane.Type.VERTICAL -> SurfaceKind.WALL
                    else -> continue
                }
            val poly = plane.polygon ?: continue
            poly.rewind()
            val numVerts = poly.remaining() / 2
            if (numVerts < 3) continue
            val centerPose = plane.centerPose
            val verts = ArrayList<Vec3>(numVerts)
            for (v in 0 until numVerts) {
                localTmp[0] = poly.get()
                localTmp[1] = 0f
                localTmp[2] = poly.get()
                centerPose.transformPoint(localTmp, 0, worldTmp, 0)
                verts.add(
                    ArCorePoseConverter.convertPoint(
                        worldTmp[0].toDouble(),
                        worldTmp[1].toDouble(),
                        worldTmp[2].toDouble()
                    )
                )
            }
            result.add(RoomPlane(kind = kind, polygon = verts))
        }
        return result
    }

    companion object {
        private const val TAG: String = "ArCoreFramePoseSource"
    }
}
