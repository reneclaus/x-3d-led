package com.x3dled.app.scan

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.ImageMetadata
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.RoomPlane
import com.x3dled.core.model.SurfaceKind
import com.x3dled.core.model.Vec3
import java.util.EnumSet
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
 * Live [FramePoseSource] backed by Google ARCore `Session` in shared-camera mode
 * (`Session.Feature.SHARED_CAMERA`): the app opens the Camera2 device and capture session, and
 * ARCore drives the repeating request (and its auto-exposure) once resumed. ARCore runs on a
 * dedicated headless OpenGL ES thread and yields CPU Y-plane grayscale frames + 6-DoF Z-up
 * OpenCV poses. Owning the capture session lets the short-exposure experiment add its own
 * one-off requests ([ShortExposureCapturer]).
 */
class ArCoreFramePoseSource(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sessionStartMonoNsProvider: () -> Long = { System.nanoTime() },
    private val experiments: ScanExperimentOptions = ScanExperimentOptions()
) : FramePoseSource {
    private val _frames = MutableSharedFlow<CapturedFrame>(extraBufferCapacity = 8)
    override val frames: Flow<CapturedFrame> = _frames.asSharedFlow()

    private val shortFramesFlow = MutableSharedFlow<ShortExposureCapture>(extraBufferCapacity = 32)
    override val shortExposureFrames: Flow<ShortExposureCapture> = shortFramesFlow.asSharedFlow()

    override val usesSharedCamera: Boolean = true

    private var session: Session? = null
    private var eglContext: HeadlessEglContext? = null
    private var glDispatcher: ExecutorCoroutineDispatcher? = null
    private var captureJob: Job? = null

    private var cameraThread: HandlerThread? = null
    private var cameraDevice: CameraDevice? = null
    private var cameraClosed: CompletableDeferred<Unit>? = null
    private var captureSession: CameraCaptureSession? = null
    private var shortCapturer: ShortExposureCapturer? = null
    private var shortCaptureJob: Job? = null

    /** Offset from the camera's sensor clock (usually CLOCK_BOOTTIME) to CLOCK_MONOTONIC. */
    @Volatile
    private var bootToMonoOffsetNs: Long? = null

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

        try {
            openSharedCameraSession()
        } catch (e: Throwable) {
            // Release whatever was opened (GL thread, ARCore session, camera) before rethrowing.
            withContext(NonCancellable) { runCatching { stop() } }
            throw e
        }
    }

    private suspend fun openSharedCameraSession() {
        val dispatcher =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "ARCore-GL-Thread").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        glDispatcher = dispatcher
        val camThread = HandlerThread("ARCore-Camera").apply { start() }
        cameraThread = camThread
        val handler = Handler(camThread.looper)
        bootToMonoOffsetNs = null

        val cameraId =
            withContext(dispatcher) {
                val egl = HeadlessEglContext().also { it.init() }
                eglContext = egl

                val arSession = Session(context, EnumSet.of(Session.Feature.SHARED_CAMERA))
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
                session = arSession

                val camId = arSession.cameraConfig.cameraId
                if (experiments.shortExposureCapture) {
                    val capturer =
                        ShortExposureCapturer(
                            width = selectedSize.width,
                            height = selectedSize.height,
                            intervalMs = experiments.shortExposureIntervalMs,
                            evStops = experiments.shortExposureEvStops,
                            handler = handler,
                            toSessionMs = ::sensorToSessionMs,
                            onFrame = { shortFramesFlow.tryEmit(it) }
                        )
                    shortCapturer = capturer
                    arSession.sharedCamera.setAppSurfaces(camId, listOf(capturer.surface))
                }
                Log.i(
                    TAG,
                    "ARCore shared-camera session configured (camera=$camId, " +
                        "${selectedSize.width}x${selectedSize.height}, tex=${egl.oesTextureId}, " +
                        "shortExposure=${experiments.shortExposureCapture})"
                )
                camId
            }

        val arSession = session ?: error("ARCore session missing")
        val sharedCamera = arSession.sharedCamera
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val device = openCamera(manager, cameraId, sharedCamera, handler)
        cameraDevice = device

        val arSurfaces = sharedCamera.arCoreSurfaces
        val sessionSurfaces = ArrayList<Surface>(arSurfaces)
        shortCapturer?.let { sessionSurfaces.add(it.surface) }
        val active = CompletableDeferred<Unit>()
        val capSession =
            createCaptureSession(device, sessionSurfaces, sharedCamera, handler, active)
        captureSession = capSession

        // As in ARCore's shared-camera sample: a repeating request to ARCore's surfaces starts
        // the stream, and ARCore replaces it with its own request once the session resumes.
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        for (s in arSurfaces) builder.addTarget(s)
        capSession.setRepeatingRequest(builder.build(), null, handler)
        withTimeoutOrNull(3_000L) { active.await() }

        withContext(dispatcher) {
            shortCapturer?.let {
                sharedCamera.setCaptureCallback(it.arCoreCaptureCallback, handler)
            }
            arSession.resume()
        }
        Log.i(TAG, "ARCore session resumed on shared camera $cameraId")

        shortCapturer?.let { capturer ->
            shortCaptureJob =
                capturer.start(
                    session = capSession,
                    device = device,
                    characteristics = manager.getCameraCharacteristics(cameraId),
                    scope = scope
                )
        }

        captureJob =
            scope.launch(dispatcher) {
                _frames.subscriptionCount.first { it > 0 }
                var frameIndex = 0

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
                        val luma = copyLumaPlane(cpuImage)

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

                        val metadata = runCatching { frame.imageMetadata }.getOrNull()
                        val exposureNs =
                            metadata?.let {
                                runCatching { it.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) }
                                    .getOrNull()
                            }
                        val iso =
                            metadata?.let {
                                runCatching { it.getInt(ImageMetadata.SENSOR_SENSITIVITY) }
                                    .getOrNull()
                            }

                        val tsMs = sensorToSessionMs(frame.timestamp)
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
                                trackingHealth = health,
                                exposureTimeNs = exposureNs,
                                sensitivityIso = iso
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
        shortCaptureJob?.cancel()
        shortCaptureJob = null

        val dispatcher = glDispatcher
        if (dispatcher != null) {
            runCatching {
                withContext(dispatcher) {
                    session?.let { s ->
                        runCatching { latestPlanes = extractPlanes(s) }
                        runCatching { s.pause() }
                    }
                }
            }
        } else {
            session?.let { runCatching { it.pause() } }
        }

        // ARCore is paused; now release the camera we opened for it.
        runCatching { captureSession?.close() }
        captureSession = null
        val closed = cameraClosed
        cameraDevice?.let { runCatching { it.close() } }
        cameraDevice = null
        if (closed != null) withTimeoutOrNull(2_000L) { closed.await() }
        cameraClosed = null
        shortCapturer?.close()
        shortCapturer = null

        if (dispatcher != null) {
            runCatching {
                withContext(dispatcher) {
                    session?.let { runCatching { it.close() } }
                    session = null
                    eglContext?.release()
                    eglContext = null
                }
            }
            glDispatcher = null
            runCatching { dispatcher.close() }
        } else {
            session?.let { runCatching { it.close() } }
            session = null
        }
        cameraThread?.quitSafely()
        cameraThread = null
    }

    /** Maps a camera sensor timestamp to milliseconds since the scan session started. */
    private fun sensorToSessionMs(sensorTimestampNs: Long): Double {
        val offset =
            bootToMonoOffsetNs ?: run {
                val nowMono = System.nanoTime()
                val nowBoot = SystemClock.elapsedRealtimeNanos()
                val dBoot = abs(sensorTimestampNs - nowBoot)
                val dMono = abs(sensorTimestampNs - nowMono)
                (if (dBoot < dMono) nowMono - nowBoot else 0L).also { bootToMonoOffsetNs = it }
            }
        return (sensorTimestampNs + offset - sessionStartMonoNsProvider()) / 1_000_000.0
    }

    private suspend fun openCamera(
        manager: CameraManager,
        cameraId: String,
        sharedCamera: SharedCamera,
        handler: Handler
    ): CameraDevice {
        val closed = CompletableDeferred<Unit>()
        cameraClosed = closed
        return suspendCancellableCoroutine { cont ->
            val callback =
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (cont.isActive) cont.resume(camera) else camera.close()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera $cameraId disconnected")
                        camera.close()
                        if (cont.isActive) {
                            cont.resumeWithException(
                                IllegalStateException("Camera disconnected while opening")
                            )
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera $cameraId error $error")
                        camera.close()
                        if (cont.isActive) {
                            cont.resumeWithException(
                                IllegalStateException("Camera open failed (error $error)")
                            )
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        closed.complete(Unit)
                    }
                }
            try {
                manager.openCamera(
                    cameraId,
                    sharedCamera.createARDeviceStateCallback(callback, handler),
                    handler
                )
            } catch (e: SecurityException) {
                cont.resumeWithException(e)
            } catch (e: CameraAccessException) {
                cont.resumeWithException(e)
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun createCaptureSession(
        device: CameraDevice,
        surfaces: List<Surface>,
        sharedCamera: SharedCamera,
        handler: Handler,
        active: CompletableDeferred<Unit>
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("Camera capture session configuration failed")
                        )
                    }
                }

                override fun onActive(session: CameraCaptureSession) {
                    active.complete(Unit)
                }
            }
        try {
            device.createCaptureSession(
                surfaces,
                sharedCamera.createARSessionStateCallback(callback, handler),
                handler
            )
        } catch (e: CameraAccessException) {
            cont.resumeWithException(e)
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
