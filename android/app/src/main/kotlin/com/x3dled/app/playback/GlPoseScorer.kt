package com.x3dled.app.playback

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES31
import android.util.Log
import com.x3dled.core.flashlight.PoseScorer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * [PoseScorer] as an OpenGL ES 3.1 compute shader: one work group per candidate pose, its threads
 * projecting the lit LEDs and OR-ing the spot each lands near into a shared bit set, which one
 * thread then counts. It owns an offscreen EGL context, so it must be created, used and closed on
 * one thread. [create] returns null where compute shaders are unavailable.
 */
class GlPoseScorer private constructor() : PoseScorer {
    override val name: String = "gpu"
    override val parallel: Boolean = true
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val buffers = IntArray(4)
    private val capacity = IntArray(4)
    private var uLeds = 0
    private var uWords = 0
    private var uSize = 0
    private var uIntr = 0
    private var uBase = 0
    private var staging: ByteBuffer = ByteBuffer.allocateDirect(0)

    private fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
        val attribs =
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "no ES3 config" }
        context =
            EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }

        val cs = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES31.glShaderSource(cs, SHADER)
        GLES31.glCompileShader(cs)
        val ok = IntArray(1)
        GLES31.glGetShaderiv(cs, GLES31.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "compute shader: ${GLES31.glGetShaderInfoLog(cs)}" }
        program = GLES31.glCreateProgram()
        GLES31.glAttachShader(program, cs)
        GLES31.glLinkProgram(program)
        GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: ${GLES31.glGetProgramInfoLog(program)}" }
        GLES31.glDeleteShader(cs)
        uLeds = GLES31.glGetUniformLocation(program, "uLeds")
        uWords = GLES31.glGetUniformLocation(program, "uWords")
        uSize = GLES31.glGetUniformLocation(program, "uSize")
        uIntr = GLES31.glGetUniformLocation(program, "uIntr")
        uBase = GLES31.glGetUniformLocation(program, "uBase")
        GLES31.glGenBuffers(4, buffers, 0)
    }

    private fun upload(slot: Int, bytes: Int, fill: (ByteBuffer) -> Unit) {
        if (staging.capacity() < bytes) staging = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        staging.clear()
        fill(staging)
        staging.flip()
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[slot])
        if (capacity[slot] < bytes) {
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes, staging, GLES31.GL_DYNAMIC_DRAW)
            capacity[slot] = bytes
        } else {
            GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, bytes, staging)
        }
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, slot, buffers[slot])
    }

    private var nLeds = 0
    private var words = 1

    override fun setScene(leds: FloatArray, nLeds: Int, labels: IntArray, lw: Int, lh: Int, nSpots: Int, intr: FloatArray) {
        this.nLeds = nLeds
        words = (nSpots.coerceAtMost(PoseScorer.MAX_SPOTS) + 31) / 32
        GLES31.glUseProgram(program)
        upload(0, maxOf(16, nLeds * 16)) { b ->
            val f = b.asFloatBuffer()
            for (i in 0 until nLeds) f.put(leds, 3 * i, 3).put(0f)
            b.position(nLeds * 16)
        }
        upload(2, lw * lh * 4) { b ->
            b.asIntBuffer().put(labels, 0, lw * lh)
            b.position(lw * lh * 4)
        }
        GLES31.glUniform1i(uLeds, nLeds)
        GLES31.glUniform1i(uWords, words)
        GLES31.glUniform2i(uSize, lw, lh)
        GLES31.glUniform4f(uIntr, intr[0], intr[1], intr[2], intr[3])
    }

    override fun score(poses: FloatArray, nPoses: Int, out: IntArray) {
        if (nPoses == 0) return
        GLES31.glUseProgram(program)
        upload(1, nPoses * 48) { b ->
            b.asFloatBuffer().put(poses, 0, nPoses * 12)
            b.position(nPoses * 48)
        }
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[3])
        if (capacity[3] < nPoses * 4) {
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, nPoses * 4, null, GLES31.GL_DYNAMIC_READ)
            capacity[3] = nPoses * 4
        }
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, buffers[3])
        var done = 0
        while (done < nPoses) {
            // Work groups per dispatch are capped (at least 65535 everywhere); offset via uniform base.
            val batch = minOf(nPoses - done, MAX_GROUPS)
            GLES31.glUniform1i(uBase, done)
            GLES31.glDispatchCompute(batch, 1, 1)
            done += batch
        }
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[3])
        val mapped =
            GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, nPoses * 4, GLES31.GL_MAP_READ_BIT) as ByteBuffer?
        if (mapped == null) {
            Log.w(TAG, "map failed: 0x${Integer.toHexString(GLES20.glGetError())}")
            out.fill(0, 0, nPoses)
        } else {
            mapped.order(ByteOrder.nativeOrder()).asIntBuffer().get(out, 0, nPoses)
            GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
    }

    override fun close() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        runCatching {
            GLES31.glDeleteBuffers(4, buffers, 0)
            GLES31.glDeleteProgram(program)
        }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        display = EGL14.EGL_NO_DISPLAY
    }

    companion object {
        private const val TAG = "GlPoseScorer"
        private const val EGL_OPENGL_ES3_BIT = 0x40
        private const val MAX_GROUPS = 65535

        /** A GPU scorer on the calling thread, or null (with the reason logged) if it cannot run. */
        fun create(): GlPoseScorer? {
            val s = GlPoseScorer()
            return try {
                s.init()
                s
            } catch (t: Throwable) {
                Log.w(TAG, "GPU scorer unavailable: ${t.message}")
                runCatching { s.close() }
                null
            }
        }

        private val SHADER =
            """
            #version 310 es
            layout(local_size_x = 128) in;
            layout(std430, binding = 0) readonly buffer Leds { vec4 leds[]; };
            layout(std430, binding = 1) readonly buffer Poses { float poses[]; };
            layout(std430, binding = 2) readonly buffer Labels { int labels[]; };
            layout(std430, binding = 3) writeonly buffer Scores { uint scores[]; };
            uniform int uLeds;
            uniform int uWords;
            uniform int uBase;
            uniform ivec2 uSize;
            uniform vec4 uIntr;
            shared uint bits[${PoseScorer.MAX_SPOTS / 32}];
            void main() {
                uint lid = gl_LocalInvocationID.x;
                int h = uBase + int(gl_WorkGroupID.x);
                for (uint w = lid; w < ${PoseScorer.MAX_SPOTS / 32}u; w += 128u) bits[w] = 0u;
                memoryBarrierShared();
                barrier();
                int o = h * 12;
                mat3 R = mat3(poses[o], poses[o + 3], poses[o + 6],
                              poses[o + 1], poses[o + 4], poses[o + 7],
                              poses[o + 2], poses[o + 5], poses[o + 8]);
                vec3 t = vec3(poses[o + 9], poses[o + 10], poses[o + 11]);
                for (int i = int(lid); i < uLeds; i += 128) {
                    vec3 c = R * leds[i].xyz + t;
                    if (c.z < 0.1) continue;
                    vec2 uv = uIntr.xy * (c.xy / c.z) + uIntr.zw;
                    if (uv.x < 0.0 || uv.y < 0.0) continue;
                    ivec2 q = ivec2(uv);
                    if (q.x >= uSize.x || q.y >= uSize.y) continue;
                    int l = labels[q.y * uSize.x + q.x];
                    if (l >= 0) atomicOr(bits[l >> 5], 1u << uint(l & 31));
                }
                memoryBarrierShared();
                barrier();
                if (lid == 0u) {
                    uint s = 0u;
                    for (int w = 0; w < uWords; w++) s += uint(bitCount(bits[w]));
                    scores[h] = s;
                }
            }
            """.trimIndent()
    }
}
