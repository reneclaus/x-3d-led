package com.x3dled.app.scan

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Log
import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.scan.DetectedBlob
import com.x3dled.core.scan.FrameBlobExtractor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot

/**
 * Pure-Kotlin OpenGL ES 3.1 compute-shader implementation of [FrameBlobExtractor].
 * Runs background warping/subtraction, 3x3 smoothing, 3x3 NMS, and 5x5 centroiding on GPU,
 * reading back only the compact (~2 KB) detected blob SSBO list.
 */
class GlBlobExtractor private constructor(
    private val executor: ExecutorService,
    private val display: EGLDisplay,
    private val context: EGLContext,
    private val surface: EGLSurface,
    private val warpProgram: Int,
    private val nmsProgram: Int,
    private var currTexId: Int,
    private var blankTexId: Int,
    private var fgTexId: Int,
    private val ssboId: Int
) : FrameBlobExtractor,
    AutoCloseable {
    private var texWidth = 0
    private var texHeight = 0
    private var lastBlankRef: ByteArray? = null
    private var pixelUploadBuf: ByteBuffer? = null

    /** Current blob capacity of the SSBO; grows on demand (see [runNmsPass]). */
    private var blobCapacity = INITIAL_GPU_BLOBS
    private var loggedCapacityLimit = false
    private val zeroCountBuf =
        ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).apply {
            putInt(0)
            rewind()
        }

    @Volatile
    private var closed = false

    override fun detect(
        frame: GrayscaleFrame,
        pose: CameraPose,
        blankFrame: GrayscaleFrame?,
        blankPose: CameraPose?,
        intrinsics: CameraIntrinsics,
        depthMeters: Double,
        minPeakAboveBg: Double,
        maxBlobs: Int
    ): List<DetectedBlob> {
        if (closed || frame.width < 8 || frame.height < 8) return emptyList()
        return executor.submit(
            Callable {
                detectOnGlThread(
                    frame = frame,
                    pose = pose,
                    blankFrame = blankFrame,
                    blankPose = blankPose,
                    intrinsics = intrinsics,
                    depthMeters = depthMeters,
                    minPeakAboveBg = minPeakAboveBg,
                    maxBlobs = maxBlobs
                )
            }
        ).get()
    }

    private fun detectOnGlThread(
        frame: GrayscaleFrame,
        pose: CameraPose,
        blankFrame: GrayscaleFrame?,
        blankPose: CameraPose?,
        intrinsics: CameraIntrinsics,
        depthMeters: Double,
        minPeakAboveBg: Double,
        maxBlobs: Int
    ): List<DetectedBlob> {
        if (closed) return emptyList()
        val w = frame.width
        val h = frame.height
        ensureTexturesAllocated(w, h)

        val uploadBuf = ensureUploadBuffer(w * h)
        GLES31.glPixelStorei(GLES31.GL_UNPACK_ALIGNMENT, 1)

        uploadBuf.clear()
        uploadBuf.put(frame.luma, 0, w * h)
        uploadBuf.flip()
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, currTexId)
        GLES31.glTexSubImage2D(
            GLES31.GL_TEXTURE_2D,
            0,
            0,
            0,
            w,
            h,
            GLES30.GL_RED,
            GLES31.GL_UNSIGNED_BYTE,
            uploadBuf
        )

        val hasBlank = blankFrame != null &&
            blankPose != null &&
            blankFrame.width == w &&
            blankFrame.height == h
        if (hasBlank && lastBlankRef !== blankFrame!!.luma) {
            uploadBuf.clear()
            uploadBuf.put(blankFrame.luma, 0, w * h)
            uploadBuf.flip()
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, blankTexId)
            GLES31.glTexSubImage2D(
                GLES31.GL_TEXTURE_2D,
                0,
                0,
                0,
                w,
                h,
                GLES30.GL_RED,
                GLES31.GL_UNSIGNED_BYTE,
                uploadBuf
            )
            lastBlankRef = blankFrame.luma
        }

        // Pass 1: warpBlank + subtraction -> fgTexId (R32F)
        GLES31.glUseProgram(warpProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, currTexId)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(warpProgram, "uCurrTex"), 0)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, blankTexId)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(warpProgram, "uBlankTex"), 1)
        GLES31.glBindImageTexture(0, fgTexId, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)

        GLES31.glUniform2i(GLES31.glGetUniformLocation(warpProgram, "uSize"), w, h)
        GLES31.glUniform1i(
            GLES31.glGetUniformLocation(warpProgram, "uHasBlank"),
            if (hasBlank) 1 else 0
        )
        GLES31.glUniform4f(
            GLES31.glGetUniformLocation(warpProgram, "uIntr"),
            intrinsics.fx.toFloat(),
            intrinsics.fy.toFloat(),
            intrinsics.cx.toFloat(),
            intrinsics.cy.toFloat()
        )
        GLES31.glUniform2f(
            GLES31.glGetUniformLocation(warpProgram, "uInvF"),
            (1.0 / intrinsics.fx).toFloat(),
            (1.0 / intrinsics.fy).toFloat()
        )
        if (hasBlank) {
            val rTarget = pose.orientation().toRotationMatrix()
            val rBlank = blankPose!!.orientation().toRotationMatrix()
            val r00 = (rBlank[0] * rTarget[0] + rBlank[3] * rTarget[3] + rBlank[6] * rTarget[6])
                .toFloat()
            val r01 = (rBlank[0] * rTarget[1] + rBlank[3] * rTarget[4] + rBlank[6] * rTarget[7])
                .toFloat()
            val r02 = (rBlank[0] * rTarget[2] + rBlank[3] * rTarget[5] + rBlank[6] * rTarget[8])
                .toFloat()
            val r10 = (rBlank[1] * rTarget[0] + rBlank[4] * rTarget[3] + rBlank[7] * rTarget[6])
                .toFloat()
            val r11 = (rBlank[1] * rTarget[1] + rBlank[4] * rTarget[4] + rBlank[7] * rTarget[7])
                .toFloat()
            val r12 = (rBlank[1] * rTarget[2] + rBlank[4] * rTarget[5] + rBlank[7] * rTarget[8])
                .toFloat()
            val r20 = (rBlank[2] * rTarget[0] + rBlank[5] * rTarget[3] + rBlank[8] * rTarget[6])
                .toFloat()
            val r21 = (rBlank[2] * rTarget[1] + rBlank[5] * rTarget[4] + rBlank[8] * rTarget[7])
                .toFloat()
            val r22 = (rBlank[2] * rTarget[2] + rBlank[5] * rTarget[5] + rBlank[8] * rTarget[8])
                .toFloat()
            // Column-major order for GLSL mat3
            val colMat = floatArrayOf(r00, r10, r20, r01, r11, r21, r02, r12, r22)
            GLES31.glUniformMatrix3fv(
                GLES31.glGetUniformLocation(warpProgram, "uRelMat"),
                1,
                false,
                colMat,
                0
            )
            val dt = pose.position() - blankPose.position()
            val tx = ((rBlank[0] * dt.x + rBlank[3] * dt.y + rBlank[6] * dt.z) / depthMeters)
                .toFloat()
            val ty = ((rBlank[1] * dt.x + rBlank[4] * dt.y + rBlank[7] * dt.z) / depthMeters)
                .toFloat()
            val tz = ((rBlank[2] * dt.x + rBlank[5] * dt.y + rBlank[8] * dt.z) / depthMeters)
                .toFloat()
            GLES31.glUniform3f(GLES31.glGetUniformLocation(warpProgram, "uRelTrans"), tx, ty, tz)
        }

        val groupsX = (w + 15) / 16
        val groupsY = (h + 15) / 16
        GLES31.glDispatchCompute(groupsX, groupsY, 1)
        GLES31.glMemoryBarrier(
            GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT
        )

        // Pass 2: smooth + 3x3 NMS + 5x5 centroid -> SSBO. The shader's atomic counter keeps
        // counting past the buffer capacity, so an overflowing frame is detected exactly and the
        // pass is re-run once with a buffer large enough for every candidate (pass 1's foreground
        // texture is still valid). Dropping the overflow instead loses whole image rows, because
        // workgroups append in roughly top-to-bottom order before the peak sort below.
        var total = runNmsPass(w, h, groupsX, groupsY, minPeakAboveBg)
        if (total > blobCapacity && blobCapacity < MAX_GPU_BLOBS) {
            growBlobCapacity(total)
            total = runNmsPass(w, h, groupsX, groupsY, minPeakAboveBg)
        }
        if (total > blobCapacity && !loggedCapacityLimit) {
            loggedCapacityLimit = true
            Log.w(TAG, "Blob candidates ($total) exceed max GPU capacity $blobCapacity; truncating")
        }
        val count = total.coerceIn(0, blobCapacity)
        if (count == 0) return emptyList()

        val mapped =
            GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                ssboBytes(count),
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
                ?: return emptyList()

        val blobs =
            try {
                mapped.order(ByteOrder.nativeOrder())
                val out = ArrayList<DetectedBlob>(count)
                var offset = 16
                for (i in 0 until count) {
                    val u = mapped.getFloat(offset).toDouble()
                    val v = mapped.getFloat(offset + 4).toDouble()
                    val peak = mapped.getFloat(offset + 8).toDouble()
                    val mass = mapped.getFloat(offset + 12).toDouble()
                    offset += 16
                    out.add(DetectedBlob(u = u, v = v, peakIntensity = peak, mass = mass))
                }
                out
            } finally {
                GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
            }

        // Atomic append order is nondeterministic; break peak ties by image position (row, then
        // column) so truncation is reproducible and mirrors the CPU detector's scan order.
        blobs.sortWith(BLOB_ORDER)
        return if (blobs.size <= maxBlobs) blobs else blobs.subList(0, maxBlobs)
    }

    /** Dispatches the NMS/centroid pass and returns the total candidate count (may exceed capacity). */
    private fun runNmsPass(
        w: Int,
        h: Int,
        groupsX: Int,
        groupsY: Int,
        minPeakAboveBg: Double
    ): Int {
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssboId)
        zeroCountBuf.rewind()
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4, zeroCountBuf)

        GLES31.glUseProgram(nmsProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, fgTexId)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(nmsProgram, "uFgTex"), 0)
        GLES31.glUniform2i(GLES31.glGetUniformLocation(nmsProgram, "uSize"), w, h)
        GLES31.glUniform1f(
            GLES31.glGetUniformLocation(nmsProgram, "uMinPeak"),
            minPeakAboveBg.toFloat()
        )
        GLES31.glUniform1i(GLES31.glGetUniformLocation(nmsProgram, "uCapacity"), blobCapacity)
        GLES31.glDispatchCompute(groupsX, groupsY, 1)
        GLES31.glMemoryBarrier(
            GLES31.GL_BUFFER_UPDATE_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT
        )

        val header =
            GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                4,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
                ?: return 0
        return try {
            header.order(ByteOrder.nativeOrder()).getInt(0).let {
                if (it <
                    0
                ) {
                    Int.MAX_VALUE
                } else {
                    it
                }
            }
        } finally {
            GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
    }

    /** Reallocates the SSBO to hold at least [needed] blobs (power of two, capped). */
    private fun growBlobCapacity(needed: Int) {
        var cap = blobCapacity
        while (cap < needed && cap < MAX_GPU_BLOBS) cap *= 2
        blobCapacity = cap.coerceAtMost(MAX_GPU_BLOBS)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssboId)
        GLES31.glBufferData(
            GLES31.GL_SHADER_STORAGE_BUFFER,
            ssboBytes(blobCapacity),
            null,
            GLES31.GL_DYNAMIC_READ
        )
    }

    private fun ensureTexturesAllocated(w: Int, h: Int) {
        if (w == texWidth && h == texHeight && currTexId != 0) return
        texWidth = w
        texHeight = h
        lastBlankRef = null

        if (currTexId != 0) {
            GLES31.glDeleteTextures(3, intArrayOf(currTexId, blankTexId, fgTexId), 0)
        }
        val tex = IntArray(3)
        GLES31.glGenTextures(3, tex, 0)
        currTexId = tex[0]
        blankTexId = tex[1]
        fgTexId = tex[2]

        for (tid in tex) {
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, tid)
            GLES31.glTexParameteri(
                GLES31.GL_TEXTURE_2D,
                GLES31.GL_TEXTURE_MIN_FILTER,
                GLES31.GL_NEAREST
            )
            GLES31.glTexParameteri(
                GLES31.GL_TEXTURE_2D,
                GLES31.GL_TEXTURE_MAG_FILTER,
                GLES31.GL_NEAREST
            )
            GLES31.glTexParameteri(
                GLES31.GL_TEXTURE_2D,
                GLES31.GL_TEXTURE_WRAP_S,
                GLES31.GL_CLAMP_TO_EDGE
            )
            GLES31.glTexParameteri(
                GLES31.GL_TEXTURE_2D,
                GLES31.GL_TEXTURE_WRAP_T,
                GLES31.GL_CLAMP_TO_EDGE
            )
        }

        // OpenGL ES 3.1 glBindImageTexture requires immutable storage (glTexStorage2D).
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, currTexId)
        GLES30.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES30.GL_R8, w, h)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, blankTexId)
        GLES30.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES30.GL_R8, w, h)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, fgTexId)
        GLES30.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GLES30.GL_R32F, w, h)
    }

    private fun runSelfTest(): Boolean {
        val w = 32
        val h = 32
        val intr = CameraIntrinsics(w, h, 30.0, 30.0, 16.0, 16.0)
        val curr = ByteArray(w * h) { 10.toByte() }
        val blank = ByteArray(w * h) { 10.toByte() }
        for (dy in -1..1) {
            for (dx in -1..1) {
                val v = if (dx == 0 && dy == 0) 240 else 150
                curr[(16 + dy) * w + (16 + dx)] = v.toByte()
            }
        }
        val currFrame = GrayscaleFrame(w, h, curr)
        val blankFrame = GrayscaleFrame(w, h, blank)

        // Drain any pre-existing error state before test
        while (GLES31.glGetError() != GLES31.GL_NO_ERROR) {
            // drain
        }

        val withBlank =
            detectOnGlThread(
                frame = currFrame,
                pose = CameraPose.IDENTITY,
                blankFrame = blankFrame,
                blankPose = CameraPose.IDENTITY,
                intrinsics = intr,
                depthMeters = 2.0,
                minPeakAboveBg = 20.0,
                maxBlobs = 32
            )
        val glErr1 = GLES31.glGetError()
        val ok1 =
            glErr1 == GLES31.GL_NO_ERROR &&
                withBlank.size == 1 &&
                hypot(withBlank[0].u - 16.0, withBlank[0].v - 16.0) < 0.5

        val localBgOnly =
            detectOnGlThread(
                frame = currFrame,
                pose = CameraPose.IDENTITY,
                blankFrame = null,
                blankPose = null,
                intrinsics = intr,
                depthMeters = 2.0,
                minPeakAboveBg = 20.0,
                maxBlobs = 32
            )
        val glErr2 = GLES31.glGetError()
        val ok2 =
            glErr2 == GLES31.GL_NO_ERROR &&
                localBgOnly.size == 1 &&
                hypot(localBgOnly[0].u - 16.0, localBgOnly[0].v - 16.0) < 0.5

        if (!ok1 || !ok2) {
            Log.w(
                TAG,
                "GPU self-test failed (blank=$ok1 err=$glErr1 n=${withBlank.size}, " +
                    "local=$ok2 err=$glErr2 n=${localBgOnly.size}); falling back to CPU"
            )
            return false
        }
        return true
    }

    private fun ensureUploadBuffer(size: Int): ByteBuffer {
        val cur = pixelUploadBuf
        if (cur != null && cur.capacity() >= size) return cur
        val allocated = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        pixelUploadBuf = allocated
        return allocated
    }

    private fun closeOnGlThread() {
        GLES31.glDeleteProgram(warpProgram)
        GLES31.glDeleteProgram(nmsProgram)
        if (currTexId != 0) {
            GLES31.glDeleteTextures(3, intArrayOf(currTexId, blankTexId, fgTexId), 0)
            currTexId = 0
            blankTexId = 0
            fgTexId = 0
        }
        GLES31.glDeleteBuffers(1, intArrayOf(ssboId), 0)
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT
        )
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            executor.submit { closeOnGlThread() }.get()
        }
        executor.shutdown()
    }

    companion object {
        private const val TAG = "GlBlobExtractor"

        /** Starting SSBO capacity; real scans reach 2-8k candidates in bright rooms. */
        private const val INITIAL_GPU_BLOBS = 8192

        /** Hard cap (1 MiB SSBO); above this the frame is truncated with a warning. */
        private const val MAX_GPU_BLOBS = 65536

        private fun ssboBytes(blobs: Int): Int = 16 + blobs * 16

        private val BLOB_ORDER: Comparator<DetectedBlob> =
            compareByDescending<DetectedBlob> { it.peakIntensity }
                .thenBy { it.v }
                .thenBy { it.u }

        fun tryCreate(): GlBlobExtractor? {
            val exec = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "GL-Blob-Compute")
            }
            return try {
                exec.submit(Callable { initOnGlThread(exec) }).get()
            } catch (t: Throwable) {
                Log.w(TAG, "GLES 3.1 compute unavailable, falling back to CPU: ${t.message}")
                exec.shutdown()
                null
            }
        }

        private fun initOnGlThread(executor: ExecutorService): GlBlobExtractor? {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return null

            val cfgAttribs =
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
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val nCfgs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, cfgAttribs, 0, cfgs, 0, 1, nCfgs, 0) ||
                cfgs[0] == null
            ) {
                EGL14.eglTerminate(display)
                return null
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            val context =
                EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) {
                EGL14.eglTerminate(display)
                return null
            }
            val surfAttribs =
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            val surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], surfAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE ||
                !EGL14.eglMakeCurrent(display, surface, surface, context)
            ) {
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return null
            }

            val maj = IntArray(1)
            val min = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, maj, 0)
            GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, min, 0)
            if (maj[0] < 3 || (maj[0] == 3 && min[0] < 1)) {
                cleanupInit(display, surface, context)
                return null
            }

            val warpProg = compileComputeProgram(WARP_DIFF_SHADER)
            val nmsProg = compileComputeProgram(NMS_CENTROID_SHADER)
            if (warpProg == 0 || nmsProg == 0) {
                if (warpProg != 0) GLES31.glDeleteProgram(warpProg)
                if (nmsProg != 0) GLES31.glDeleteProgram(nmsProg)
                cleanupInit(display, surface, context)
                return null
            }

            val bufs = IntArray(1)
            GLES31.glGenBuffers(1, bufs, 0)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, bufs[0])
            GLES31.glBufferData(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                ssboBytes(INITIAL_GPU_BLOBS),
                null,
                GLES31.GL_DYNAMIC_READ
            )

            val extractor =
                GlBlobExtractor(
                    executor = executor,
                    display = display,
                    context = context,
                    surface = surface,
                    warpProgram = warpProg,
                    nmsProgram = nmsProg,
                    currTexId = 0,
                    blankTexId = 0,
                    fgTexId = 0,
                    ssboId = bufs[0]
                )
            if (!extractor.runSelfTest()) {
                extractor.closed = true
                extractor.closeOnGlThread()
                executor.shutdown()
                return null
            }
            Log.i(
                TAG,
                "Initialized & verified OpenGL ES ${maj[0]}.${min[0]} compute blob extractor"
            )
            return extractor
        }

        private fun cleanupInit(display: EGLDisplay, surface: EGLSurface, context: EGLContext) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }

        private fun compileComputeProgram(src: String): Int {
            val shader = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
            if (shader == 0) return 0
            GLES31.glShaderSource(shader, src)
            GLES31.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                Log.w(TAG, "Compute shader compile failed: ${GLES31.glGetShaderInfoLog(shader)}")
                GLES31.glDeleteShader(shader)
                return 0
            }
            val prog = GLES31.glCreateProgram()
            if (prog == 0) {
                GLES31.glDeleteShader(shader)
                return 0
            }
            GLES31.glAttachShader(prog, shader)
            GLES31.glLinkProgram(prog)
            val linked = IntArray(1)
            GLES31.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
            GLES31.glDeleteShader(shader)
            if (linked[0] == 0) {
                Log.w(TAG, "Compute program link failed: ${GLES31.glGetProgramInfoLog(prog)}")
                GLES31.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        private val WARP_DIFF_SHADER =
            """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;
            layout(binding = 0) uniform highp sampler2D uCurrTex;
            layout(binding = 1) uniform highp sampler2D uBlankTex;
            layout(r32f, binding = 0) writeonly uniform highp image2D uFgOut;
            uniform ivec2 uSize;
            uniform int uHasBlank;
            uniform vec4 uIntr;
            uniform vec2 uInvF;
            uniform mat3 uRelMat;
            uniform vec3 uRelTrans;

            float sampleCurr(int x, int y) {
                int cx = clamp(x, 0, uSize.x - 1);
                int cy = clamp(y, 0, uSize.y - 1);
                return texelFetch(uCurrTex, ivec2(cx, cy), 0).r * 255.0;
            }

            float oobRing75(ivec2 p) {
                float v[8];
                v[0] = sampleCurr(p.x, p.y - 4);
                v[1] = sampleCurr(p.x, p.y + 4);
                v[2] = sampleCurr(p.x - 4, p.y);
                v[3] = sampleCurr(p.x + 4, p.y);
                v[4] = sampleCurr(p.x - 3, p.y - 3);
                v[5] = sampleCurr(p.x + 3, p.y - 3);
                v[6] = sampleCurr(p.x - 3, p.y + 3);
                v[7] = sampleCurr(p.x + 3, p.y + 3);
                float m1 = -1.0;
                float m2 = -1.0;
                float m3 = -1.0;
                for (int i = 0; i < 8; i++) {
                    float val = v[i];
                    if (val >= m1) {
                        m3 = m2; m2 = m1; m1 = val;
                    } else if (val >= m2) {
                        m3 = m2; m2 = val;
                    } else if (val > m3) {
                        m3 = val;
                    }
                }
                return m3;
            }

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (p.x >= uSize.x || p.y >= uSize.y) return;
                float raw = texelFetch(uCurrTex, p, 0).r * 255.0;
                float bg = 0.0;
                if (uHasBlank != 0) {
                    bool inBounds = false;
                    float nx = (float(p.x) - uIntr.z) * uInvF.x;
                    float ny = (float(p.y) - uIntr.w) * uInvF.y;
                    vec3 b = uRelMat * vec3(nx, ny, 1.0) + uRelTrans;
                    if (b.z > 0.1) {
                        int bu = int(uIntr.x * (b.x / b.z) + uIntr.z + 0.5);
                        int bv = int(uIntr.y * (b.y / b.z) + uIntr.w + 0.5);
                        if (bu >= 0 && bu < uSize.x && bv >= 0 && bv < uSize.y) {
                            bg = texelFetch(uBlankTex, ivec2(bu, bv), 0).r * 255.0;
                            inBounds = true;
                        }
                    }
                    if (!inBounds) {
                        bg = oobRing75(p);
                    }
                } else {
                    float minV = 255.0;
                    for (int dy = -6; dy <= 6; dy += 2) {
                        int yy = clamp(p.y + dy, 0, uSize.y - 1);
                        for (int dx = -6; dx <= 6; dx += 2) {
                            int xx = clamp(p.x + dx, 0, uSize.x - 1);
                            float v = texelFetch(uCurrTex, ivec2(xx, yy), 0).r * 255.0;
                            if (v < minV) minV = v;
                        }
                    }
                    bg = minV;
                }
                float fg = max(0.0, raw - bg);
                imageStore(uFgOut, p, vec4(fg, 0.0, 0.0, 0.0));
            }
            """.trimIndent()

        private val NMS_CENTROID_SHADER =
            """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;
            layout(binding = 0) uniform highp sampler2D uFgTex;
            layout(std430, binding = 0) buffer BlobOut {
                uint bCount;
                uint _pad0;
                uint _pad1;
                uint _pad2;
                vec4 bBlobs[];
            };
            uniform ivec2 uSize;
            uniform float uMinPeak;
            uniform int uCapacity;

            shared float sFg[20][20];
            shared float sSmooth[18][18];

            void main() {
                uint tid = gl_LocalInvocationIndex;
                int baseX = int(gl_WorkGroupID.x) * 16;
                int baseY = int(gl_WorkGroupID.y) * 16;

                for (uint k = tid; k < 400u; k += 256u) {
                    int ty = int(k / 20u);
                    int tx = int(k % 20u);
                    int gx = baseX + tx - 2;
                    int gy = baseY + ty - 2;
                    float v = 0.0;
                    if (gx >= 0 && gx < uSize.x && gy >= 0 && gy < uSize.y) {
                        v = texelFetch(uFgTex, ivec2(gx, gy), 0).r;
                    }
                    sFg[ty][tx] = v;
                }
                barrier();

                for (uint k = tid; k < 324u; k += 256u) {
                    int sy = int(k / 18u);
                    int sx = int(k % 18u);
                    float sm = (
                        sFg[sy][sx] + 2.0 * sFg[sy][sx + 1] + sFg[sy][sx + 2] +
                        2.0 * sFg[sy + 1][sx] + 4.0 * sFg[sy + 1][sx + 1] + 2.0 * sFg[sy + 1][sx + 2] +
                        sFg[sy + 2][sx] + 2.0 * sFg[sy + 2][sx + 1] + sFg[sy + 2][sx + 2]
                    ) * 0.0625;
                    sSmooth[sy][sx] = sm;
                }
                barrier();

                int lx = int(gl_LocalInvocationID.x);
                int ly = int(gl_LocalInvocationID.y);
                int gx = baseX + lx;
                int gy = baseY + ly;
                if (gx < 2 || gx >= uSize.x - 2 || gy < 2 || gy >= uSize.y - 2) return;

                float c = sSmooth[ly + 1][lx + 1];
                if (c < uMinPeak) return;

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        float nb = sSmooth[ly + 1 + dy][lx + 1 + dx];
                        if (nb > c || (nb == c && (dy < 0 || (dy == 0 && dx < 0)))) return;
                    }
                }

                float sumW = 0.0;
                float sumX = 0.0;
                float sumY = 0.0;
                float peakRaw = 0.0;
                float floorVal = c * 0.15;
                for (int dy = -2; dy <= 2; dy++) {
                    int fy = ly + 2 + dy;
                    int py = gy + dy;
                    for (int dx = -2; dx <= 2; dx++) {
                        int fx = lx + 2 + dx;
                        int px = gx + dx;
                        float v = sFg[fy][fx];
                        if (v > peakRaw) peakRaw = v;
                        float wVal = max(0.0, v - floorVal);
                        if (wVal > 0.0) {
                            sumW += wVal;
                            sumX += wVal * float(px);
                            sumY += wVal * float(py);
                        }
                    }
                }
                if (sumW <= 1e-6) return;

                uint slot = atomicAdd(bCount, 1u);
                if (slot < uint(uCapacity)) {
                    bBlobs[slot] = vec4(sumX / sumW, sumY / sumW, peakRaw, sumW);
                }
            }
            """.trimIndent()
    }
}
