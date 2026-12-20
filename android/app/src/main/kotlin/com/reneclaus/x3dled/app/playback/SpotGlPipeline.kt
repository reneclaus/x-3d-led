package com.reneclaus.x3dled.app.playback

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
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.reneclaus.x3dled.core.phonetrack.ColorSpotFinder
import com.reneclaus.x3dled.core.phonetrack.SpotFinder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone tracker's spot detector on the GPU: [ColorSpotFinder] (the CPU reference the simulator and
 * replays use) as compute shaders. Camera frames arrive in an external OES texture and, on one GL
 * thread, are (1) copied to an RGBA8 texture in sensor orientation (row 0 = image top, as the
 * scan's pipeline does), (2) reduced to a half-resolution max(R,G,B) image and its binomial blur,
 * (3) tested for round dots (both Hessian eigenvalues strongly negative and alike) and (4) the
 * dots that are local maxima and isolated become candidates with their peak and halo color in an
 * SSBO. The CPU keeps the strong ones ([ColorSpotFinder.select]).
 *
 * The SSBO is read once the GPU's fence has signaled, polled every couple of milliseconds and
 * never waited on: a blocking wait idles the CPU and the phone then lowers its clocks
 * (DECISIONS.md G6). While all slots are in flight a new frame is dropped.
 */
class SpotGlPipeline(val width: Int, val height: Int, private val config: SpotFinder.Config = SpotFinder.Config()) {
    /** One frame's candidates: [n] records of [FLOATS] floats (x, y, peak, strength, r, g, b). */
    class Candidates(val timestampNs: Long, val n: Int, val data: FloatArray, val gpuMs: Float)

    private val thread = HandlerThread("SpotGl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private val hw = width / ColorSpotFinder.STEP
    private val hh = height / ColorSpotFinder.STEP
    private var oesTex = 0
    private var rgbaTex = 0
    private var halfTex = 0
    private var blurTex = 0
    private var curveTex = 0
    private var fbo = 0
    private var drawProg = 0
    private var halfProg = 0
    private var curveProg = 0
    private var detectProg = 0
    private val ssbo = IntArray(SLOTS)
    private val slotBusy = BooleanArray(SLOTS)
    private var quad: FloatBuffer? = null
    private lateinit var surfaceTexture: SurfaceTexture
    lateinit var cameraSurface: Surface
        private set

    private val texMatrix = FloatArray(16)
    private val cropMatrix = UV_IDENTITY.copyOf()

    @Volatile var sink: ((Candidates) -> Unit)? = null

    @Volatile var error: String? = null
        private set

    @Volatile var droppedFrames = 0L
        private set

    @Volatile var processedFrames = 0L
        private set

    private class Pending(val slot: Int, val ts: Long, val fence: Long, val t0: Long)

    private val pending = ArrayDeque<Pending>()
    private val pollRunnable = Runnable { poll() }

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

    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
            sink = null
            handler.removeCallbacks(pollRunnable)
            for (p in pending) runCatching { GLES30.glDeleteSync(p.fence) }
            pending.clear()
            runCatching { surfaceTexture.release() }
            runCatching { cameraSurface.release() }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- GL setup

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        eglConfig = cfgs[0]
        context =
            EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }

        val ids = IntArray(5)
        GLES20.glGenTextures(5, ids, 0)
        oesTex = ids[0]
        rgbaTex = ids[1]
        halfTex = ids[2]
        blurTex = ids[3]
        curveTex = ids[4]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        allocTex(rgbaTex, GLES30.GL_RGBA8, width, height)
        allocTex(halfTex, GLES30.GL_R32F, hw, hh)
        allocTex(blurTex, GLES30.GL_R32F, hw, hh)
        allocTex(curveTex, GLES30.GL_R32F, hw, hh)

        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, rgbaTex, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "fbo" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        GLES20.glGenBuffers(SLOTS, ssbo, 0)
        for (b in ssbo) {
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, b)
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, SSBO_BYTES, null, GLES31.GL_DYNAMIC_READ)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)

        drawProg = linkProgram(DRAW_VS, DRAW_FS)
        halfProg = linkCompute(HALF_CS)
        curveProg = linkCompute(CURVE_CS)
        detectProg = linkCompute(DETECT_CS)
        quad =
            ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        surfaceTexture = SurfaceTexture(oesTex)
        surfaceTexture.setDefaultBufferSize(width, height)
        surfaceTexture.setOnFrameAvailableListener({ onFrame() }, handler)
        cameraSurface = Surface(surfaceTexture)
    }

    private fun allocTex(id: Int, fmt: Int, w: Int, h: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, fmt, w, h)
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
        poll()
        val slot = slotBusy.indexOfFirst { !it }
        if (slot < 0) {
            droppedFrames++
            return
        }
        surfaceTexture.getTransformMatrix(texMatrix)
        updateCropMatrix()

        // 1. OES -> RGBA8 in sensor orientation, row 0 = image top.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, width, height)
        drawOes()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // 2. Half-resolution brightest channel and its binomial blur.
        GLES20.glUseProgram(halfProg)
        bindSampler(halfProg, "uRgba", 0, rgbaTex)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(halfProg, "uSize"), hw, hh)
        GLES31.glBindImageTexture(1, halfTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES31.glBindImageTexture(2, blurTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES31.glDispatchCompute((hw + 15) / 16, (hh + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)

        // 3. Round-dot curvature.
        GLES20.glUseProgram(curveProg)
        bindSampler(curveProg, "uBlur", 0, blurTex)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(curveProg, "uSize"), hw, hh)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(curveProg, "uMinStrength"), config.minStrength)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(curveProg, "uMinRound"), config.minRoundness)
        GLES31.glBindImageTexture(3, curveTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES31.glDispatchCompute((hw + 15) / 16, (hh + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)

        // 4. Isolated local maxima -> candidates.
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo[slot])
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, ZERO16)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssbo[slot])
        GLES20.glUseProgram(detectProg)
        bindSampler(detectProg, "uCurve", 0, curveTex)
        bindSampler(detectProg, "uBlur", 1, blurTex)
        bindSampler(detectProg, "uHalf", 2, halfTex)
        bindSampler(detectProg, "uRgba", 3, rgbaTex)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(detectProg, "uSize"), hw, hh)
        GLES20.glUniform2i(GLES20.glGetUniformLocation(detectProg, "uFull"), width, height)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(detectProg, "uIsolation"), config.isolation)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(detectProg, "uRadius"), config.radius)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(detectProg, "uMax"), MAX_CANDIDATES)
        GLES31.glDispatchCompute((hw + 15) / 16, (hh + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES20.glFlush()
        slotBusy[slot] = true
        pending.addLast(Pending(slot, ts, fence, t0))
        processedFrames++
        schedulePoll()
    }

    private fun schedulePoll() {
        handler.removeCallbacks(pollRunnable)
        if (pending.isNotEmpty()) handler.postDelayed(pollRunnable, POLL_MS)
    }

    /** Reads every frame whose fence has signaled (oldest first); never waits. */
    private fun poll() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        while (pending.isNotEmpty()) {
            val p = pending.first()
            val st = GLES30.glClientWaitSync(p.fence, 0, 0L)
            if (st != GLES30.GL_ALREADY_SIGNALED && st != GLES30.GL_CONDITION_SATISFIED) break
            pending.removeFirst()
            GLES30.glDeleteSync(p.fence)
            read(p)
        }
        schedulePoll()
    }

    private fun read(p: Pending) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo[p.slot])
        val head = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, GLES31.GL_MAP_READ_BIT) as ByteBuffer?
        val count = head?.order(ByteOrder.nativeOrder())?.getInt(0) ?: 0
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        val n = count.coerceIn(0, MAX_CANDIDATES)
        val floats = FloatArray(n * FLOATS)
        if (n > 0) {
            val body = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 16, n * FLOATS * 4, GLES31.GL_MAP_READ_BIT) as ByteBuffer?
            body?.order(ByteOrder.nativeOrder())?.asFloatBuffer()?.get(floats)
            GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
        slotBusy[p.slot] = false
        val ms = (SystemClock.elapsedRealtimeNanos() - p.t0) / 1e6f
        sink?.invoke(Candidates(p.ts, n, floats, ms))
    }

    /** Keeps only the crop of SurfaceTexture's transform (see ScanGlPipeline): sensor orientation, row 0 = top. */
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
    }

    private fun bindSampler(prog: Int, name: String, unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, name), unit)
    }

    private fun drawOes() {
        GLES20.glUseProgram(drawProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(drawProg, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(drawProg, "uTexMatrix"), 1, false, cropMatrix, 0)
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

    private fun linkProgram(vs: String, fs: String) = link(compile(GLES20.GL_VERTEX_SHADER, vs), compile(GLES20.GL_FRAGMENT_SHADER, fs))

    private fun linkCompute(cs: String) = link(compile(GLES31.GL_COMPUTE_SHADER, cs))

    companion object {
        private const val TAG = "SpotGlPipeline"
        const val MAX_CANDIDATES = 4096
        /** Floats per candidate: x, y (buffer pixels), peak, strength, r, g, b (0..255). */
        const val FLOATS = 7
        private const val SLOTS = 3
        private const val POLL_MS = 2L
        private const val SSBO_BYTES = 16 + MAX_CANDIDATES * FLOATS * 4
        private val ZERO16 = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        private val UV_IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        private const val DRAW_VS = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
out vec2 vTex;
void main() {
  vec2 uv = aPos * 0.5 + 0.5;
  vTex = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
  gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val DRAW_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
in vec2 vTex;
out vec4 fragColor;
void main() {
  fragColor = vec4(texture(uTex, vTex).rgb, 1.0);
}"""

        // Half-resolution brightest channel (2x2 box, 0..255) and its [1 4 6 4 1]^2 / 256 blur,
        // edges clamped (as ColorSpotFinder and SpotFinder.blur).
        private const val HALF_CS = """#version 310 es
precision highp float;
precision highp image2D;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uRgba;
layout(r32f, binding = 1) writeonly uniform image2D uHalf;
layout(r32f, binding = 2) writeonly uniform image2D uBlur;
uniform ivec2 uSize;
shared float tile[20][20];
float mx(vec3 c) { return max(c.r, max(c.g, c.b)); }
float halfAt(ivec2 q) {
  ivec2 p = clamp(q, ivec2(0), uSize - 1) * 2;
  float s = mx(texelFetch(uRgba, p, 0).rgb) + mx(texelFetch(uRgba, p + ivec2(1, 0), 0).rgb)
          + mx(texelFetch(uRgba, p + ivec2(0, 1), 0).rgb) + mx(texelFetch(uRgba, p + ivec2(1, 1), 0).rgb);
  return s * (255.0 / 4.0);
}
void main() {
  ivec2 g0 = ivec2(gl_WorkGroupID.xy) * 16 - 2;
  int lid = int(gl_LocalInvocationIndex);
  for (int k = lid; k < 400; k += 256) {
    ivec2 t = ivec2(k % 20, k / 20);
    tile[t.y][t.x] = halfAt(g0 + t);
  }
  barrier();
  ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
  if (gid.x >= uSize.x || gid.y >= uSize.y) return;
  ivec2 l = ivec2(gl_LocalInvocationID.xy) + 2;
  float w[5] = float[5](1.0, 4.0, 6.0, 4.0, 1.0);
  float s = 0.0;
  for (int dy = -2; dy <= 2; dy++) {
    for (int dx = -2; dx <= 2; dx++) s += w[dy + 2] * w[dx + 2] * tile[l.y + dy][l.x + dx];
  }
  imageStore(uBlur, gid, vec4(s / 256.0, 0.0, 0.0, 0.0));
  imageStore(uHalf, gid, vec4(tile[l.y][l.x], 0.0, 0.0, 0.0));
}"""

        // Where the blurred brightness curves down steeply and alike in every direction: the
        // weaker Hessian eigenvalue (SpotFinder's test), else 0.
        private const val CURVE_CS = """#version 310 es
precision highp float;
precision highp image2D;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uBlur;
layout(r32f, binding = 3) writeonly uniform image2D uCurve;
uniform ivec2 uSize;
uniform float uMinStrength;
uniform float uMinRound;
float B(ivec2 p) { return texelFetch(uBlur, p, 0).r; }
void main() {
  ivec2 p = ivec2(gl_GlobalInvocationID.xy);
  if (p.x >= uSize.x || p.y >= uSize.y) return;
  float v = 0.0;
  if (p.x >= 1 && p.y >= 1 && p.x < uSize.x - 1 && p.y < uSize.y - 1) {
    float c = B(p);
    float fxx = B(p + ivec2(-1, 0)) - 2.0 * c + B(p + ivec2(1, 0));
    float fyy = B(p + ivec2(0, -1)) - 2.0 * c + B(p + ivec2(0, 1));
    if (fxx < 0.0 && fyy < 0.0) {
      float fxy = 0.25 * (B(p + ivec2(-1, -1)) + B(p + ivec2(1, 1)) - B(p + ivec2(1, -1)) - B(p + ivec2(-1, 1)));
      float h = 0.5 * (fxx + fyy);
      float disc = sqrt(0.25 * (fxx - fyy) * (fxx - fyy) + fxy * fxy);
      float l1 = h - disc;
      float l2 = h + disc;
      if (!(-l2 < uMinStrength || l2 > uMinRound * l1)) v = -l2;
    }
  }
  imageStore(uCurve, p, vec4(v, 0.0, 0.0, 0.0));
}"""

        // Local maxima of the curvature that stand out from their ring, re-centered on the
        // brightest blurred pixel with a parabola, with their peak and halo color
        // (ColorSpotFinder.spotColor: ring 8, window 11x11, saturation 250).
        private const val DETECT_CS = """#version 310 es
precision highp float;
layout(local_size_x = 16, local_size_y = 16) in;
uniform highp sampler2D uCurve;
uniform highp sampler2D uBlur;
uniform highp sampler2D uHalf;
uniform highp sampler2D uRgba;
uniform ivec2 uSize;
uniform ivec2 uFull;
uniform float uIsolation;
uniform int uRadius;
uniform int uMax;
layout(std430, binding = 0) buffer Out { uint count; uint pad0; uint pad1; uint pad2; float data[]; };
float C(ivec2 p) { return texelFetch(uCurve, p, 0).r; }
float B(ivec2 p) { return texelFetch(uBlur, p, 0).r; }
float H(ivec2 p) { return texelFetch(uHalf, p, 0).r; }
vec3 rgb(ivec2 p) { return texelFetch(uRgba, clamp(p, ivec2(0), uFull - 1), 0).rgb * 255.0; }
float mx(vec3 c) { return max(c.r, max(c.g, c.b)); }
float off(float a, float b, float c) {
  float d = a - 2.0 * b + c;
  return d < 0.0 ? clamp(0.5 * (a - c) / d, -0.5, 0.5) : 0.0;
}
void main() {
  ivec2 p = ivec2(gl_GlobalInvocationID.xy);
  int m = max(uRadius, 3) + 2;
  if (p.x < m || p.y < m || p.x >= uSize.x - m || p.y >= uSize.y - m) return;
  float v = C(p);
  if (v <= 0.0) return;
  for (int dy = -uRadius; dy <= uRadius; dy++) {
    for (int dx = -uRadius; dx <= uRadius; dx++) {
      if (dx == 0 && dy == 0) continue;
      float u = C(p + ivec2(dx, dy));
      if (u > v || (u == v && (dy < 0 || (dy == 0 && dx < 0)))) return;
    }
  }
  // Isolated: the brightest pixel on the ring 3 out stays well below the center.
  float c = B(p);
  for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) c = max(c, B(p + ivec2(dx, dy)));
  float lo = 1e30;
  float hi = -1e30;
  for (int d = -3; d <= 3; d++) {
    float a = B(p + ivec2(d, -3));
    float b = B(p + ivec2(d, 3));
    float e = B(p + ivec2(-3, d));
    float f = B(p + ivec2(3, d));
    lo = min(lo, min(min(a, b), min(e, f)));
    hi = max(hi, max(max(a, b), max(e, f)));
  }
  if (c - hi < uIsolation * (c - lo)) return;
  ivec2 q = p;
  float best = B(p);
  for (int dy = -1; dy <= 1; dy++) {
    for (int dx = -1; dx <= 1; dx++) {
      float g = B(p + ivec2(dx, dy));
      if (g > best) { best = g; q = p + ivec2(dx, dy); }
    }
  }
  float ox = off(B(q + ivec2(-1, 0)), B(q), B(q + ivec2(1, 0)));
  float oy = off(B(q + ivec2(0, -1)), B(q), B(q + ivec2(0, 1)));
  float cx = (float(q.x) + 0.5 + ox) * 2.0;
  float cy = (float(q.y) + 0.5 + oy) * 2.0;
  float pk = 0.0;
  for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) pk = max(pk, H(q + ivec2(dx, dy)));
  // Color at full resolution.
  ivec2 fp = ivec2(int(cx), int(cy));
  float peak = 0.0;
  for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) peak = max(peak, mx(rgb(fp + ivec2(dx, dy))));
  float bg = 0.0;
  for (int k = 0; k < 16; k++) {
    float a = float(k) * 0.39269908;
    bg += mx(rgb(fp + ivec2(int(round(8.0 * cos(a))), int(round(8.0 * sin(a))))));
  }
  bg /= 16.0;
  float halfLevel = bg + 0.5 * max(peak - bg, 0.0);
  float sw = 0.0;
  vec3 sc = vec3(0.0);
  vec3 hc = vec3(0.0);
  float hn = 0.0;
  for (int dy = -5; dy <= 5; dy++) {
    for (int dx = -5; dx <= 5; dx++) {
      vec3 col = rgb(fp + ivec2(dx, dy));
      float mm = mx(col);
      float w = max(mm - halfLevel, 0.0);
      sc += w * col;
      sw += w;
      if (mm < 250.0 && mm >= halfLevel) { hc += col; hn += 1.0; }
    }
  }
  vec3 color = hn > 0.0 ? hc / hn : (sw > 0.0 ? sc / sw : rgb(fp));
  uint idx = atomicAdd(count, 1u);
  if (int(idx) >= uMax) return;
  int o = int(idx) * 7;
  data[o + 0] = cx;
  data[o + 1] = cy;
  data[o + 2] = pk;
  data[o + 3] = v;
  data[o + 4] = color.r;
  data[o + 5] = color.g;
  data[o + 6] = color.b;
}"""

        /** Candidates as raw spots, strongest first, the weak ones dropped (as [ColorSpotFinder.find]). */
        fun toSpots(c: Candidates, config: SpotFinder.Config = SpotFinder.Config()): com.reneclaus.x3dled.core.phonetrack.RawSpots {
            val n = c.n
            val d = c.data
            fun col(k: Int) = FloatArray(n) { d[it * FLOATS + k] }
            val raw = com.reneclaus.x3dled.core.phonetrack.RawSpots(n, col(0), col(1), col(2), col(3), col(4), col(5), col(6))
            return ColorSpotFinder.select(raw, config)
        }
    }
}
