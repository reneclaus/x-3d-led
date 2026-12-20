package com.reneclaus.x3dled.app.scan

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.reneclaus.x3dled.core.colorscan.TakeIo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * GPU frame pipeline for the color scan. Camera frames arrive in an external OES texture and, on
 * one GL thread, are (1) copied to an RGBA8 texture in sensor orientation (row 0 = image top),
 * (2) reduced to a 5x5-blurred max(R,G,B) brightness image, (3) scanned for local maxima that
 * become color blobs in an SSBO (read back a few frames later to avoid stalls) and (4) drawn
 * rotated to portrait into the on-screen preview.
 */
class ScanGlPipeline(val width: Int, val height: Int) {
    /** One processed frame's blobs; [blobs] holds `nWritten * FLOATS_PER_BLOB` floats. */
    class FrameBlobs(
        val timestampNs: Long,
        val frameSeq: Int,
        val nWritten: Int,
        val nDetected: Int,
        val procMs: Float,
        val blobs: FloatArray
    )

    private val thread = HandlerThread("ScanGl").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0

    private var oesTex = 0
    private var rgbaTex = 0
    private var blurTex = 0
    private var fbo = 0
    private var drawProg = 0
    private var blurProg = 0
    private var detectProg = 0
    private val ssbo = IntArray(SLOTS)
    private var quad: FloatBuffer? = null
    private lateinit var surfaceTexture: SurfaceTexture
    lateinit var cameraSurface: Surface
        private set

    private val texMatrix = FloatArray(16)

    /** Maps sensor-buffer coordinates (s right, t down from the image top) into the texture's crop. */
    private val cropMatrix = UV_IDENTITY.copyOf()
    private var loggedTexMatrix = false
    private var frameSeq = 0
    private var lastPreviewNs = 0L

    @Volatile var blobThreshold: Int = 40

    @Volatile var previewGain: Float = 3f

    /** Camera SENSOR_ORIENTATION (90 or 270 on phones); picks the portrait preview rotation. */
    @Volatile var sensorOrientation: Int = 90

    @Volatile var blobSink: ((FrameBlobs) -> Unit)? = null

    /** Added to frame timestamps: puts a camera clock that is not REALTIME on elapsedRealtimeNanos. */
    @Volatile var clockOffsetNs = 0L

    /** Latest frame's blobs for the on-screen overlay (any thread may read). */
    @Volatile var latest: FrameBlobs? = null
        private set

    @Volatile var processedFrames = 0L
        private set

    @Volatile var lastProcMs = 0f
        private set

    @Volatile var error: String? = null
        private set

    // Previous frame awaiting readback (double-buffered SSBOs).
    private class Pending(
        val slot: Int,
        val ts: Long,
        val seq: Int,
        val procMs: Float,
        val fence: Long
    )

    // Frames whose blob SSBO is still in flight; read back READ_LAG frames late so mapping never
    // waits for the GPU (a wait holds the camera buffer and makes the camera drop frames).
    private val pending = ArrayDeque<Pending>()

    fun start() {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                initGl()
            } catch (t: Throwable) {
                error = "GL init failed: ${t.message}"
                Log.e(TAG, "GL init failed", t)
            }
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        error?.let { throw IllegalStateException(it) }
    }

    fun setPreviewSurface(surface: Surface?, w: Int, h: Int) {
        runOnGl {
            if (previewEgl != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                EGL14.eglDestroySurface(display, previewEgl)
                previewEgl = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                previewEgl =
                    EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
                previewW = w
                previewH = h
                if (previewEgl != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(display, previewEgl, previewEgl, context)
                    EGL14.eglSwapInterval(display, 0)
                    EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                }
            }
        }
    }

    /** Delivers every in-flight frame to [blobSink], then detaches it; no call follows the return. */
    fun detachSink() =
        runOnGl {
            readPending()
            blobSink = null
        }

    fun release() {
        runOnGl {
            runCatching { surfaceTexture.release() }
            runCatching { cameraSurface.release() }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (previewEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewEgl)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
        }
        thread.quitSafely()
    }

    private fun runOnGl(block: () -> Unit) {
        if (Thread.currentThread() === thread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val posted =
            handler.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
        if (posted) latch.await(3, TimeUnit.SECONDS)
    }

    // ---------------------------------------------------------------- GL setup

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = cfgs[0]
        context =
            EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer =
            EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }

        val ids = IntArray(3)
        GLES20.glGenTextures(3, ids, 0)
        oesTex = ids[0]
        rgbaTex = ids[1]
        blurTex = ids[2]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        allocTex(rgbaTex, GLES30.GL_RGBA8)
        allocTex(blurTex, GLES30.GL_R32F)

        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, rgbaTex, 0
        )
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "fbo" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        GLES20.glGenBuffers(SLOTS, ssbo, 0)
        for (b in ssbo) {
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, b)
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, SSBO_BYTES, null, GLES31.GL_DYNAMIC_READ)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        drawProg = linkProgram(DRAW_VS, DRAW_FS)
        blurProg = linkCompute(BLUR_CS)
        detectProg = linkCompute(DETECT_CS)
        quad =
            ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        surfaceTexture = SurfaceTexture(oesTex)
        surfaceTexture.setDefaultBufferSize(width, height)
        surfaceTexture.setOnFrameAvailableListener({
            callbacks++
            onFrame()
        }, handler)
        cameraSurface = Surface(surfaceTexture)
    }

    private fun allocTex(id: Int, fmt: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, fmt, width, height)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    // ---------------------------------------------------------------- per frame

    private fun onFrame() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        try {
            processFrame()
        } catch (t: Throwable) {
            error = "Frame processing failed: ${t.message}"
            Log.e(TAG, "frame", t)
        }
    }

    private fun processFrame() {
        val t0 = SystemClock.elapsedRealtimeNanos()
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        surfaceTexture.updateTexImage()
        val ts = surfaceTexture.timestamp
        stage(0, t0)
        surfaceTexture.getTransformMatrix(texMatrix)
        updateCropMatrix()
        val seq = frameSeq++
        val slot = seq % SLOTS

        // 1. OES -> RGBA8 in sensor orientation, row 0 = image top.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, width, height)
        drawOes(UV_IDENTITY, 1f)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // 2. 5x5 blurred brightness.
        GLES20.glUseProgram(blurProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbaTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProg, "uRgba"), 0)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(blurProg, "uSize"), width, height)
        GLES31.glBindImageTexture(1, blurTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES31.glDispatchCompute((width + 15) / 16, (height + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)

        // 3. Local maxima -> blobs.
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo[slot])
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, ZERO16)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssbo[slot])
        GLES20.glUseProgram(detectProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbaTex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(detectProg, "uRgba"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(detectProg, "uBlur"), 1)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(detectProg, "uSize"), width, height)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(detectProg, "uThresh"), blobThreshold / 255f)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(detectProg, "uMaxBlobs"), MAX_BLOBS)
        GLES31.glDispatchCompute((width + 15) / 16, (height + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES20.glFlush()
        stage(1, t0)

        // 4. Preview (~30 fps), rotated to portrait.
        if (previewEgl != EGL14.EGL_NO_SURFACE && t0 - lastPreviewNs > 30_000_000L) {
            lastPreviewNs = t0
            EGL14.eglMakeCurrent(display, previewEgl, previewEgl, context)
            GLES20.glViewport(0, 0, previewW, previewH)
            drawOes(if (sensorOrientation == 270) UV_PORTRAIT_270 else UV_PORTRAIT_90, previewGain)
            EGL14.eglSwapBuffers(display, previewEgl)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        stage(2, t0)

        // 5. Read back the frame READ_LAG behind (its compute finished long ago).
        val procMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
        pending.addLast(Pending(slot, ts, seq, procMs, fence))
        while (pending.size > READ_LAG) readOldest()
        lastProcMs = procMs
        processedFrames++
        stage(3, t0)
        if (lastTs > 0 && ts > lastTs) {
            frameGapsNs += ts - lastTs
            gapHist[((ts - lastTs) / 8_333_333.0).roundToInt().coerceIn(0, 5)]++
        }
        lastTs = ts
        if (++statFrames == STAT_FRAMES) {
            val ms = stageNs.map { "%.2f".format(it / 1e6 / statFrames) }
            val fps = if (frameGapsNs > 0) 1e9 * (statFrames - 1) / frameGapsNs else 0.0
            Log.i(
                TAG,
                "stage ms (cumulative) update/gpu/preview/readback=$ms; processed sensor fps %.1f; gap hist %s; pending callbacks %d"
                    .format(fps, gapHist.joinToString(","), callbacks - processedFrames)
            )
            gapHist.fill(0)
            stageNs.fill(0)
            statFrames = 0
            frameGapsNs = 0
        }
    }

    private val stageNs = LongArray(4)
    private val gapHist = IntArray(6)
    @Volatile private var callbacks = 0L
    private var statFrames = 0
    private var lastTs = 0L
    private var frameGapsNs = 0L

    private fun stage(i: Int, t0: Long) {
        stageNs[i] += SystemClock.elapsedRealtimeNanos() - t0
    }

    /** Reads every frame still in flight (used before detaching the sink). */
    private fun readPending() {
        while (pending.isNotEmpty()) readOldest()
    }

    private fun readOldest() {
        val pf = pending.removeFirst()
        val slot = pf.slot
        GLES30.glClientWaitSync(pf.fence, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 50_000_000L)
        GLES30.glDeleteSync(pf.fence)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo[slot])
        val head =
            GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, GLES31.GL_MAP_READ_BIT) as ByteBuffer?
        val detected = head?.order(ByteOrder.nativeOrder())?.getInt(0) ?: 0
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        val n = detected.coerceIn(0, MAX_BLOBS)
        val floats = FloatArray(n * FPB)
        if (n > 0) {
            val body =
                GLES31.glMapBufferRange(
                    GLES31.GL_SHADER_STORAGE_BUFFER, 16, n * FPB * 4, GLES31.GL_MAP_READ_BIT
                ) as ByteBuffer?
            body?.order(ByteOrder.nativeOrder())?.asFloatBuffer()?.get(floats)
            GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
        val fb = FrameBlobs(pf.ts + clockOffsetNs, pf.seq, n, detected, pf.procMs, floats)
        latest = fb
        blobSink?.invoke(fb)
    }

    /**
     * SurfaceTexture's transform also rotates camera buffers to the display's natural (portrait)
     * orientation. The pipeline wants sensor orientation, so only the crop of that transform is
     * kept: its corners give the sampled s/t range of the buffer (texture t = 0 is the image top).
     */
    private fun updateCropMatrix() {
        val m = texMatrix
        var s0 = Float.MAX_VALUE
        var s1 = -Float.MAX_VALUE
        var t0 = Float.MAX_VALUE
        var t1 = -Float.MAX_VALUE
        for (u in 0..1) {
            for (v in 0..1) {
                val s = m[0] * u + m[4] * v + m[12]
                val t = m[1] * u + m[5] * v + m[13]
                s0 = minOf(s0, s)
                s1 = maxOf(s1, s)
                t0 = minOf(t0, t)
                t1 = maxOf(t1, t)
            }
        }
        cropMatrix[0] = s1 - s0
        cropMatrix[5] = t1 - t0
        cropMatrix[12] = s0
        cropMatrix[13] = t0
        if (!loggedTexMatrix) {
            loggedTexMatrix = true
            Log.i(TAG, "SurfaceTexture transform ${m.joinToString(",")} -> crop s[$s0,$s1] t[$t0,$t1]")
        }
    }

    private fun drawOes(uvMatrix: FloatArray, gain: Float) {
        GLES20.glUseProgram(drawProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(drawProg, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(drawProg, "uTexMatrix"), 1, false, cropMatrix, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(drawProg, "uUvMatrix"), 1, false, uvMatrix, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(drawProg, "uGain"), gain)
        val loc = GLES20.glGetAttribLocation(drawProg, "aPos")
        GLES20.glEnableVertexAttribArray(loc)
        GLES20.glVertexAttribPointer(loc, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(loc)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader compile: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }

    private fun link(vararg shaders: Int): Int {
        val p = GLES20.glCreateProgram()
        for (s in shaders) GLES20.glAttachShader(p, s)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program link: ${GLES20.glGetProgramInfoLog(p)}" }
        return p
    }

    private fun linkProgram(vs: String, fs: String) =
        link(compile(GLES20.GL_VERTEX_SHADER, vs), compile(GLES20.GL_FRAGMENT_SHADER, fs))

    private fun linkCompute(cs: String) = link(compile(GLES31.GL_COMPUTE_SHADER, cs))

    companion object {
        private const val TAG = "ScanGlPipeline"
        const val MAX_BLOBS = 4096
        private const val READ_LAG = 2
        private const val STAT_FRAMES = 1200
        private const val SLOTS = READ_LAG + 1
        private val FPB = TakeIo.FLOATS_PER_BLOB.also { check(it == 13) { "DETECT_CS writes 13 floats per blob" } }
        private val SSBO_BYTES = 16 + MAX_BLOBS * FPB * 4
        private val ZERO16 = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())

        // Column-major 4x4 matrices taking quad coordinates (x, y, origin bottom-left) to sensor-buffer
        // coordinates (s right, t down from the image top). FBO row 0 is drawn at y = 0, so identity
        // puts the image top in row 0; window surfaces show y = 1 at the top.
        private val UV_IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        /** Portrait (x, y) -> (1 - y, 1 - x): sensor rotated 90 degrees clockwise (orientation 90). */
        private val UV_PORTRAIT_90 = floatArrayOf(0f, -1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

        /** Portrait (x, y) -> (y, x): sensor rotated 90 degrees counter-clockwise (orientation 270). */
        private val UV_PORTRAIT_270 = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        private const val DRAW_VS = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
uniform mat4 uUvMatrix;
out vec2 vTex;
void main() {
  vec2 uv = aPos * 0.5 + 0.5;
  vTex = (uTexMatrix * (uUvMatrix * vec4(uv, 0.0, 1.0))).xy;
  gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val DRAW_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform float uGain;
in vec2 vTex;
out vec4 fragColor;
void main() {
  vec3 c = texture(uTex, vTex).rgb;
  fragColor = vec4(min(c * uGain, vec3(1.0)), 1.0);
}"""

        private const val BLUR_CS = """#version 310 es
precision highp float;
precision highp image2D;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uRgba;
layout(r32f, binding = 1) writeonly uniform image2D uBlur;
uniform ivec2 uSize;
shared float tile[20][20];
void main() {
  ivec2 g0 = ivec2(gl_WorkGroupID.xy) * 16 - 2;
  int lid = int(gl_LocalInvocationIndex);
  for (int k = lid; k < 400; k += 256) {
    ivec2 t = ivec2(k % 20, k / 20);
    ivec2 p = clamp(g0 + t, ivec2(0), uSize - 1);
    vec3 c = texelFetch(uRgba, p, 0).rgb;
    tile[t.y][t.x] = max(c.r, max(c.g, c.b));
  }
  barrier();
  ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
  if (gid.x >= uSize.x || gid.y >= uSize.y) return;
  ivec2 l = ivec2(gl_LocalInvocationID.xy) + 2;
  float s = 0.0;
  for (int dy = -2; dy <= 2; dy++) {
    for (int dx = -2; dx <= 2; dx++) s += tile[l.y + dy][l.x + dx];
  }
  imageStore(uBlur, gid, vec4(s / 25.0, 0.0, 0.0, 0.0));
}"""

        private const val DETECT_CS = """#version 310 es
precision highp float;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uRgba;
uniform highp sampler2D uBlur;
uniform ivec2 uSize;
uniform float uThresh;
uniform int uMaxBlobs;
layout(std430, binding = 0) buffer Out { uint count; uint pad0; uint pad1; uint pad2; float data[]; };
float bl(ivec2 p) { return texelFetch(uBlur, clamp(p, ivec2(0), uSize - 1), 0).r; }
vec3 rgb(ivec2 p) { return texelFetch(uRgba, clamp(p, ivec2(0), uSize - 1), 0).rgb; }
float mx(vec3 c) { return max(c.r, max(c.g, c.b)); }
void main() {
  ivec2 p = ivec2(gl_GlobalInvocationID.xy);
  if (p.x >= uSize.x || p.y >= uSize.y) return;
  float s = bl(p);
  if (s < uThresh) return;
  // Contrast gate: the blurred peak must stand uThresh above its blurred ring (radius 8), so
  // bright walls, sky and lit foliage do not produce maxima.
  float ringB = 0.0;
  for (int k = 0; k < 16; k++) {
    float a = float(k) * 0.39269908;
    ringB += bl(p + ivec2(int(round(8.0 * cos(a))), int(round(8.0 * sin(a)))));
  }
  if (s - ringB / 16.0 < uThresh) return;
  for (int dy = -3; dy <= 3; dy++) {
    for (int dx = -3; dx <= 3; dx++) {
      if (dx == 0 && dy == 0) continue;
      float n = bl(p + ivec2(dx, dy));
      if (n > s) return;
      if (n == s && (dy < 0 || (dy == 0 && dx < 0))) return;
    }
  }
  float peak = 0.0;
  for (int dy = -1; dy <= 1; dy++) {
    for (int dx = -1; dx <= 1; dx++) peak = max(peak, mx(rgb(p + ivec2(dx, dy))));
  }
  float bg = 0.0;
  for (int k = 0; k < 16; k++) {
    float a = float(k) * 0.39269908;
    bg += mx(rgb(p + ivec2(int(round(8.0 * cos(a))), int(round(8.0 * sin(a))))));
  }
  bg /= 16.0;
  float halfLevel = bg + 0.5 * max(peak - bg, 0.0);
  float sw = 0.0; float su = 0.0; float sv = 0.0; vec3 sc = vec3(0.0);
  float area = 0.0; float sat = 0.0;
  vec3 hc = vec3(0.0); float hn = 0.0;
  for (int dy = -5; dy <= 5; dy++) {
    for (int dx = -5; dx <= 5; dx++) {
      ivec2 q = p + ivec2(dx, dy);
      vec3 c = rgb(q);
      float m = mx(c);
      float w = max(m - halfLevel, 0.0);
      if (m >= halfLevel) area += 1.0;
      if (m >= 0.98) sat += 1.0;
      else if (m >= halfLevel) { hc += c; hn += 1.0; }
      sw += w; su += w * float(q.x); sv += w * float(q.y); sc += c * w;
    }
  }
  if (sw > 0.0) { su /= sw; sv /= sw; sc /= sw; }
  else { su = float(p.x); sv = float(p.y); sc = rgb(p); }
  uint idx = atomicAdd(count, 1u);
  if (int(idx) >= uMaxBlobs) return;
  if (hn > 0.0) hc /= hn;
  int b = int(idx) * 13;
  data[b + 0] = su + 0.5;
  data[b + 1] = sv + 0.5;
  data[b + 2] = peak * 255.0;
  data[b + 3] = s * 255.0;
  data[b + 4] = bg * 255.0;
  data[b + 5] = sc.r * 255.0;
  data[b + 6] = sc.g * 255.0;
  data[b + 7] = sc.b * 255.0;
  data[b + 8] = area;
  data[b + 9] = sat;
  // Halo color: mean of the unsaturated above-half-level pixels (0 when all are saturated);
  // its chromaticity classifies the LED color (DECISIONS.md S4).
  data[b + 10] = hc.r * 255.0;
  data[b + 11] = hc.g * 255.0;
  data[b + 12] = hc.b * 255.0;
}"""
    }
}
