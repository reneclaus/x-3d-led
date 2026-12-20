package com.reneclaus.x3dled.app.playback

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES31
import android.util.Log
import com.reneclaus.x3dled.core.phonetrack.CpuHoughVoter
import com.reneclaus.x3dled.core.phonetrack.HoughJob
import com.reneclaus.x3dled.core.phonetrack.HoughResult
import com.reneclaus.x3dled.core.phonetrack.HoughVoter
import com.reneclaus.x3dled.core.phonetrack.PoseScorer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * [PoseScorer] as an OpenGL ES 3.1 compute shader: one work group per candidate pose, its threads
 * projecting the lit LEDs and OR-ing the spot each lands near into a shared bit set, which one
 * thread then counts. It owns an offscreen EGL context, so it must be created, used and closed on
 * one thread. [create] returns null where compute shaders are unavailable.
 */
class GlPoseScorer private constructor() : PoseScorer, HoughVoter {
    override val name: String = "gpu"
    override val parallel: Boolean = true
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val buffers = IntArray(BUFFERS)
    private val capacity = IntArray(BUFFERS)
    private var uLeds = 0
    private var uWords = 0
    private var uSize = 0
    private var uIntr = 0
    private var uBase = 0
    private var uGated = 0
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
        uGated = GLES31.glGetUniformLocation(program, "uGated")
        GLES31.glGenBuffers(BUFFERS, buffers, 0)
        val lim = IntArray(1)
        GLES31.glGetIntegerv(GL_MAX_COMPUTE_SHARED_MEMORY_SIZE, lim, 0)
        sharedLimit = lim[0]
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

    override fun score(poses: FloatArray, nPoses: Int, out: IntArray, gates: IntArray?) {
        if (nPoses == 0) return
        GLES31.glUseProgram(program)
        upload(1, nPoses * 48) { b ->
            b.asFloatBuffer().put(poses, 0, nPoses * 12)
            b.position(nPoses * 48)
        }
        if (gates != null) {
            upload(9, nPoses * 4) { b ->
                b.asIntBuffer().put(gates, 0, nPoses)
                b.position(nPoses * 4)
            }
        } else if (capacity[9] == 0) {
            upload(9, 16) { b -> b.position(16) }
        } else {
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 9, buffers[9])
        }
        GLES31.glUniform1i(uGated, if (gates != null) 1 else 0)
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
        awaitGpu()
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

    override val hough: HoughVoter get() = this

    /**
     * Waits for the GPU by polling a fence rather than blocking in the driver: a thread that
     * sleeps on the GPU looks idle to the CPU governor, which then clocks it down, and the CPU
     * work that follows (most of a search) runs several times slower.
     */
    private fun awaitGpu() {
        val fence = GLES31.glFenceSync(GLES31.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES31.glFlush()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            val r = GLES31.glClientWaitSync(fence, 0, 0L)
            if (r == GLES31.GL_ALREADY_SIGNALED || r == GLES31.GL_CONDITION_SATISFIED || r == GLES31.GL_WAIT_FAILED) break
        }
        GLES31.glDeleteSync(fence)
    }

    private var sharedLimit = 0
    private var houghFails = 0
    private val cpuHough = CpuHoughVoter()
    private var houghBroken = false

    /** A compiled [HOUGH_SHADER]: its accumulator words and rows, and uniform locations. */
    private class HoughProgram(val id: Int, val words: Int, val rows: Int) {
        val u = HashMap<String, Int>()
    }

    private var houghProg: HoughProgram? = null

    /**
     * The Hough vote as a compute shader ([HOUGH_SHADER]): one work group per (azimuth, distance)
     * cell, its (height, heading) accumulator in shared memory as 16-bit counters. Every spot–LED
     * pair is tried (pairs outside a heading window are cheap to drop; picking them out first, as
     * the CPU does, costs the GPU more than it saves). Falls back to the CPU for jobs that do not fit.
     */
    override fun vote(job: HoughJob, out: HoughResult) {
        out.ensure(job.cells)
        if (houghBroken || job.nLeds > HOUGH_MAX_LEDS || job.cells == 0 || job.nSpots == 0) {
            cpuHough.vote(job, out)
            return
        }
        val words = (job.nH * job.nY + 1) / 2
        var prog = houghProg
        if (prog == null || words > prog.words || job.nH > prog.rows) {
            val old = prog
            prog = buildHough(maxOf(words, old?.words ?: 0), maxOf(job.nH, old?.rows ?: 0))
            if (prog != null && old != null) GLES31.glDeleteProgram(old.id)
            houghProg = prog
            if (prog == null) {
                cpuHough.vote(job, out)
                return
            }
        }
        val houghProgram = prog.id
        GLES31.glUseProgram(houghProgram)
        val ns = job.nSpots
        upload(4, maxOf(16, ns * 8)) { b ->
            val f = b.asFloatBuffer()
            for (i in 0 until ns) f.put(job.te[i].toFloat()).put(job.bs[i].toFloat())
            b.position(maxOf(16, ns * 8))
        }
        val nl = job.nLeds
        upload(5, maxOf(16, nl * 16)) { b ->
            val f = b.asFloatBuffer()
            for (j in 0 until nl) f.put(job.leds[3 * j].toFloat()).put(job.leds[3 * j + 1].toFloat()).put(job.leds[3 * j + 2].toFloat()).put(0f)
            b.position(maxOf(16, nl * 16))
        }
        upload(6, maxOf(16, job.nAz * 8)) { b ->
            val f = b.asFloatBuffer()
            for (a in 0 until job.nAz) f.put(kotlin.math.cos(job.azs[a]).toFloat()).put(kotlin.math.sin(job.azs[a]).toFloat())
            b.position(maxOf(16, job.nAz * 8))
        }
        upload(7, maxOf(16, job.nDist * 8)) { b ->
            val f = b.asFloatBuffer()
            for (d in 0 until job.nDist) f.put(job.dists[d].toFloat()).put(job.firstRow[d].toFloat())
            b.position(maxOf(16, job.nDist * 8))
        }
        val outBytes = job.cells * 16
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[8])
        if (capacity[8] < outBytes) {
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, outBytes, null, GLES31.GL_DYNAMIC_READ)
            capacity[8] = outBytes
        }
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 8, buffers[8])
        fun u(name: String) = prog.u.getOrPut(name) { GLES31.glGetUniformLocation(houghProgram, name) }
        GLES31.glUniform1i(u("uNs"), ns)
        GLES31.glUniform1i(u("uNl"), nl)
        GLES31.glUniform1i(u("uNd"), job.nDist)
        GLES31.glUniform1i(u("uNH"), job.nH)
        GLES31.glUniform1i(u("uNY"), job.nY)
        GLES31.glUniform1i(u("uHint"), job.hintBin)
        GLES31.glUniform1i(u("uTol"), job.tolBins)
        GLES31.glUniform1i(u("uLen"), job.len)
        GLES31.glUniform1i(u("uStart"), job.start)
        GLES31.glUniform1i(u("uNbr"), job.nbr)
        GLES31.glUniform1i(u("uCirc"), if (job.circular) 1 else 0)
        GLES31.glUniform1f(u("uHMin"), job.hMin.toFloat())
        GLES31.glUniform1f(u("uInvH"), (1.0 / job.hStep).toFloat())
        GLES31.glUniform1f(u("uInvYaw"), (1.0 / job.yawStep).toFloat())
        GLES31.glUniform1f(u("uBack"), job.backM.toFloat())
        var done = 0
        while (done < job.cells) {
            val batch = minOf(job.cells - done, MAX_GROUPS)
            GLES31.glUniform1i(u("uBase"), done)
            GLES31.glDispatchCompute(batch, 1, 1)
            done += batch
        }
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        awaitGpu()
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[8])
        val mapped = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, outBytes, GLES31.GL_MAP_READ_BIT) as ByteBuffer?
        if (mapped == null) {
            Log.w(TAG, "hough map failed: 0x${Integer.toHexString(GLES20.glGetError())}; using the CPU")
            if (++houghFails >= 3) houghBroken = true
            cpuHough.vote(job, out)
            return
        }
        val ib = mapped.order(ByteOrder.nativeOrder()).asIntBuffer()
        for (k in 0 until job.cells) {
            out.best[k] = ib.get(4 * k)
            out.cell[k] = ib.get(4 * k + 1)
            out.votes[k] = ib.get(4 * k + 2)
        }
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
    }

    private fun buildHough(words: Int, rows: Int): HoughProgram? {
        val need = 4 * (words + rows + 3 * HOUGH_MAX_LEDS + 2 * HOUGH_LOCAL)
        if (sharedLimit in 1 until need) {
            Log.w(TAG, "Hough needs $need bytes of shared memory, the GPU has $sharedLimit; using the CPU")
            houghBroken = true
            return null
        }
        val cs = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES31.glShaderSource(
            cs,
            HOUGH_SHADER.replace("ACC_WORDS", words.toString()).replace("MAX_ROWS", rows.toString())
                .replace("MAX_LEDS", HOUGH_MAX_LEDS.toString()).replace("LOCAL", HOUGH_LOCAL.toString())
        )
        GLES31.glCompileShader(cs)
        val ok = IntArray(1)
        GLES31.glGetShaderiv(cs, GLES31.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Hough shader: ${GLES31.glGetShaderInfoLog(cs)}")
            GLES31.glDeleteShader(cs)
            houghBroken = true
            return null
        }
        val prog = GLES31.glCreateProgram()
        GLES31.glAttachShader(prog, cs)
        GLES31.glLinkProgram(prog)
        GLES31.glDeleteShader(cs)
        GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Hough link: ${GLES31.glGetProgramInfoLog(prog)}")
            GLES31.glDeleteProgram(prog)
            houghBroken = true
            return null
        }
        return HoughProgram(prog, words, rows)
    }

    override fun close() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        runCatching {
            GLES31.glDeleteBuffers(BUFFERS, buffers, 0)
            GLES31.glDeleteProgram(program)
            houghProg?.let { GLES31.glDeleteProgram(it.id) }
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
        private const val BUFFERS = 10
        private const val GL_MAX_COMPUTE_SHARED_MEMORY_SIZE = 0x8262
        private const val HOUGH_MAX_LEDS = 320
        private const val HOUGH_LOCAL = 256

        /**
         * The Hough vote, as [CpuHoughVoter] (same bins, scores and tie-breaks, in floats). Spots
         * are (tan elevation, bearing in bins); per cell the output is (score, row * nY + bin,
         * votes, 0).
         */
        private val HOUGH_SHADER =
            """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x = LOCAL) in;
            layout(std430, binding = 4) readonly buffer HSpots { vec2 spots[]; };
            layout(std430, binding = 5) readonly buffer HLeds { vec4 hleds[]; };
            layout(std430, binding = 6) readonly buffer HAz { vec2 azs[]; };
            layout(std430, binding = 7) readonly buffer HDist { vec2 dists[]; };
            layout(std430, binding = 8) writeonly buffer HOut { ivec4 hout[]; };
            uniform int uNs;
            uniform int uNl;
            uniform int uNd;
            uniform int uNH;
            uniform int uNY;
            uniform int uHint;
            uniform int uTol;
            uniform int uLen;
            uniform int uStart;
            uniform int uNbr;
            uniform int uCirc;
            uniform int uBase;
            uniform float uHMin;
            uniform float uInvH;
            uniform float uInvYaw;
            uniform float uBack;
            shared uint acc[ACC_WORDS];
            shared uint rows[MAX_ROWS];
            shared float lz[MAX_LEDS];
            shared float lr[MAX_LEDS];
            shared float lb[MAX_LEDS];
            shared float bestE[LOCAL];
            shared int bestI[LOCAL];

            int cellAt(int idx) {
                return int((acc[idx >> 1] >> (16u * uint(idx & 1))) & 65535u);
            }

            void vote(int j, int i, float r0, int stride2) {
                float rj = lr[j];
                if (rj < 0.0) return;
                vec2 s = spots[i];
                float hf = lz[j] - rj * s.x;
                if (hf < r0 || hf >= float(uNH)) return;
                // lb - s.y lies in [0, 2 nY]; q = bin - start, wrapped into [0, nY).
                int q = int(lb[j] - s.y) + stride2;
                if (q >= 2 * uNY) q -= 2 * uNY;
                if (q >= uNY) q -= uNY;
                if (q >= uNY) q -= uNY;
                if (q >= uLen) return;
                int idx = int(hf) * uLen + q;
                atomicAdd(acc[idx >> 1], (idx & 1) == 1 ? 65536u : 1u);
            }

            void main() {
                int lid = int(gl_LocalInvocationID.x);
                int g = uBase + int(gl_WorkGroupID.x);
                int a = g / uNd;
                int di = g - a * uNd;
                vec2 cs = azs[a];
                float d = dists[di].x;
                float r0 = dists[di].y;
                int cells = uNH * uLen;
                int words = (cells + 1) / 2;
                for (int w = lid; w < words; w += LOCAL) acc[w] = 0u;
                for (int j = lid; j < uNl; j += LOCAL) {
                    vec3 p = hleds[j].xyz;
                    bool seen = dot(p.xy, cs) >= -uBack;
                    vec2 dd = p.xy - d * cs;
                    lz[j] = (p.z - uHMin) * uInvH;
                    lr[j] = seen ? length(dd) * uInvH : -1.0;
                    lb[j] = atan(dd.y, dd.x) * uInvYaw + float(uNY);
                }
                memoryBarrierShared();
                barrier();
                int stride2 = 2 * uNY - uStart;
                // Pairs (j, i) = (p / uNs, p % uNs), stepped without dividing.
                int dj = LOCAL / uNs;
                int di2 = LOCAL - dj * uNs;
                int j = lid / uNs;
                int i = lid - j * uNs;
                while (j < uNl) {
                    vote(j, i, r0, stride2);
                    i += di2;
                    j += dj;
                    if (i >= uNs) {
                        i -= uNs;
                        j++;
                    }
                }
                memoryBarrierShared();
                barrier();
                // Votes per row.
                for (int r = lid; r < uNH; r += LOCAL) {
                    uint t = 0u;
                    int w0 = r * uLen;
                    for (int q = 0; q < uLen; q++) t += uint(cellAt(w0 + q));
                    rows[r] = t;
                }
                memoryBarrierShared();
                barrier();
                float bE = 0.0;
                int bI = -1;
                for (int idx = lid; idx < cells; idx += LOCAL) {
                    int r = idx / uLen;
                    int q = idx - r * uLen;
                    uint rt = rows[r];
                    if (rt == 0u) continue;
                    int v = cellAt(idx);
                    if (float(v) < float(rt) / float(uLen) + 3.0) continue;
                    int sum = 0;
                    int cnt;
                    int base = r * uLen;
                    if (uCirc == 1) {
                        for (int k = -uNbr; k <= uNbr; k++) {
                            if (k >= -1 && k <= 1) continue;
                            int qq = q + k;
                            if (qq < 0) qq += uLen; else if (qq >= uLen) qq -= uLen;
                            sum += cellAt(base + qq);
                        }
                        cnt = 2 * uNbr - 2;
                    } else {
                        int lo = max(0, q - uNbr);
                        int hi = min(uLen - 1, q + uNbr);
                        int lo1 = max(0, q - 1);
                        int hi1 = min(uLen - 1, q + 1);
                        for (int qq = lo; qq <= hi; qq++) {
                            if (qq < lo1 || qq > hi1) sum += cellAt(base + qq);
                        }
                        cnt = (hi - lo + 1) - (hi1 - lo1 + 1);
                    }
                    float mu = cnt > 0 ? float(sum) / float(cnt) : 0.0;
                    float e = float(v) - mu - 2.0 * sqrt(mu) - 1.0;
                    if (e > bE) {
                        bE = e;
                        bI = idx;
                    }
                }
                bestE[lid] = bE;
                bestI[lid] = bI;
                memoryBarrierShared();
                barrier();
                for (int st = LOCAL / 2; st > 0; st >>= 1) {
                    if (lid < st) {
                        float e2 = bestE[lid + st];
                        int i2 = bestI[lid + st];
                        int i1 = bestI[lid];
                        if (i2 >= 0 && (i1 < 0 || e2 > bestE[lid] || (e2 == bestE[lid] && i2 < i1))) {
                            bestE[lid] = e2;
                            bestI[lid] = i2;
                        }
                    }
                    memoryBarrierShared();
                    barrier();
                }
                if (lid == 0) {
                    int bi = bestI[0];
                    if (bi < 0) {
                        hout[g] = ivec4(0);
                    } else {
                        int r = bi / uLen;
                        int q = bi - r * uLen;
                        hout[g] = ivec4(int(bestE[0]), r * uNY + (uStart + q) % uNY, cellAt(bi), 0);
                    }
                }
            }
            """.trimIndent()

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
            layout(std430, binding = 9) readonly buffer Gates { int gates[]; };
            uniform int uLeds;
            uniform int uGated;
            uniform int uWords;
            uniform int uBase;
            uniform int uMode;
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
                int gate = uGated == 1 ? gates[h] : 2147483647;
                for (int i = int(lid); i < uLeds; i += 128) {
                    vec3 c = R * leds[i].xyz + t;
                    if (c.z < 0.1) continue;
                    vec2 uv = uIntr.xy * (c.xy / c.z) + uIntr.zw;
                    if (uv.x < 0.0 || uv.y < 0.0) continue;
                    ivec2 q = ivec2(uv);
                    if (q.x >= uSize.x || q.y >= uSize.y) continue;
                    int lab = labels[q.y * uSize.x + q.x];
                    if (lab < 0 || (lab >> ${PoseScorer.SPOT_BITS}) > gate) continue;
                    int l = lab & ${PoseScorer.SPOT_MASK};
                    atomicOr(bits[l >> 5], 1u << uint(l & 31));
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
