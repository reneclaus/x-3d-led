package com.x3dled.core.lab

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Little-endian binary streams written by the capture lab (format documented in
 * tools/lab/README.md and read by tools/lab/lab_read.py).
 *
 * blobs.bin: magic "X3DLBLB1", int32 version, int32 width, int32 height, int32 floatsPerBlob,
 * then per processed frame: int64 sensorTimestampNs, int32 frameSeq, int32 nWritten,
 * int32 nDetected, int32 flags, float gpuMs, then nWritten * floatsPerBlob floats
 * (see [BLOB_FIELDS]).
 *
 * wled.bin: magic "X3DLWLD1", int32 version, int32 ledCount, then per sent frame:
 * int64 sendStartNs, int64 sendEndNs, int64 step, int32 segmentIndex, int32 patternOrdinal,
 * float stepHz, float activeFraction, then ledCount * 3 RGB bytes.
 *
 * All timestamps are `SystemClock.elapsedRealtimeNanos()` (camera timestamp source REALTIME).
 */
object LabRecordIo {
    const val BLOB_MAGIC = "X3DLBLB1"
    const val WLED_MAGIC = "X3DLWLD1"
    const val VERSION = 1

    /**
     * Per-blob float fields in order; u/v are pixel-centre coordinates in sensor orientation,
     * r/g/b the intensity-weighted colour and hr/hg/hb the mean colour of the unsaturated
     * above-half-level pixels ("halo" colour, 0 when all are saturated; DECISIONS.md 6.22).
     * Takes before 2026-12-10 have only the first 10 (floatsPerBlob in the header says which).
     */
    val BLOB_FIELDS =
        listOf("u", "v", "peak", "blurPeak", "bg", "r", "g", "b", "area", "satCount", "hr", "hg", "hb")
    val FLOATS_PER_BLOB = BLOB_FIELDS.size

    const val FLAG_ENCODED = 1

    class BlobWriter(file: File, width: Int, height: Int) : Closeable {
        private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 20)
        private var scratch: ByteBuffer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)

        init {
            val h = ByteBuffer.allocate(8 + 16).order(ByteOrder.LITTLE_ENDIAN)
            h.put(BLOB_MAGIC.toByteArray(Charsets.US_ASCII))
            h.putInt(VERSION).putInt(width).putInt(height).putInt(FLOATS_PER_BLOB)
            out.write(h.array())
        }

        /** [blobs] holds `nWritten * FLOATS_PER_BLOB` floats. */
        fun write(
            timestampNs: Long,
            frameSeq: Int,
            nWritten: Int,
            nDetected: Int,
            flags: Int,
            gpuMs: Float,
            blobs: FloatArray
        ) {
            val need = 28 + nWritten * FLOATS_PER_BLOB * 4
            if (scratch.capacity() < need) {
                scratch = ByteBuffer.allocate(need * 2).order(ByteOrder.LITTLE_ENDIAN)
            }
            scratch.clear()
            scratch.putLong(timestampNs).putInt(frameSeq).putInt(nWritten).putInt(nDetected)
            scratch.putInt(flags).putFloat(gpuMs)
            for (k in 0 until nWritten * FLOATS_PER_BLOB) scratch.putFloat(blobs[k])
            out.write(scratch.array(), 0, scratch.position())
        }

        override fun close() = out.close()
    }

    class WledWriter(file: File, private val ledCount: Int) : Closeable {
        private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 18)
        private val scratch = ByteBuffer.allocate(40 + ledCount * 3).order(ByteOrder.LITTLE_ENDIAN)

        init {
            val h = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            h.put(WLED_MAGIC.toByteArray(Charsets.US_ASCII)).putInt(VERSION).putInt(ledCount)
            out.write(h.array())
        }

        fun write(
            sendStartNs: Long,
            sendEndNs: Long,
            step: Long,
            segmentIndex: Int,
            pattern: LabLedPattern,
            stepHz: Double,
            activeFraction: Double,
            rgb: ByteArray
        ) {
            scratch.clear()
            scratch.putLong(sendStartNs).putLong(sendEndNs).putLong(step)
            scratch.putInt(segmentIndex).putInt(pattern.ordinal)
            scratch.putFloat(stepHz.toFloat()).putFloat(activeFraction.toFloat())
            scratch.put(rgb, 0, ledCount * 3)
            out.write(scratch.array(), 0, scratch.position())
        }

        fun flush() = out.flush()

        override fun close() = out.close()
    }

    data class BlobFrame(
        val timestampNs: Long,
        val frameSeq: Int,
        val nDetected: Int,
        val flags: Int,
        val gpuMs: Float,
        val blobs: FloatArray
    )

    /** Reads a whole blobs.bin (tests and desktop tooling). */
    fun readBlobs(input: InputStream): Pair<IntArray, List<BlobFrame>> {
        val din = DataInputStream(input.buffered())
        val head = ByteArray(24)
        din.readFully(head)
        val hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { hb.get(it) }.toString(Charsets.US_ASCII)
        require(magic == BLOB_MAGIC) { "bad magic $magic" }
        val dims = intArrayOf(hb.getInt(), hb.getInt(), hb.getInt(), hb.getInt())
        val fpb = dims[3]
        val frames = ArrayList<BlobFrame>()
        val rec = ByteArray(28)
        while (true) {
            try {
                din.readFully(rec)
            } catch (_: EOFException) {
                break
            }
            val rb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN)
            val ts = rb.getLong()
            val seq = rb.getInt()
            val n = rb.getInt()
            val nDet = rb.getInt()
            val flags = rb.getInt()
            val gpuMs = rb.getFloat()
            val body = ByteArray(n * fpb * 4)
            din.readFully(body)
            val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
            val floats = FloatArray(n * fpb) { bb.getFloat() }
            frames.add(BlobFrame(ts, seq, nDet, flags, gpuMs, floats))
        }
        return dims to frames
    }
}
