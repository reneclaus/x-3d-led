package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.model.LedCloud
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A phone-tracking session on disk, for replays (`runTrackReplay`): each camera frame's spots
 * as the GPU found them (buffer pixels, before undistortion) with the frame's timing, rotation and
 * intrinsics (`spots.bin.gz`), every frame sent to the tree (`sent.bin.gz`: time, byte count,
 * RGB bytes), the tree (`tree.json`) and what the phone made of each frame (`outcomes.csv`). Spots are small, so every frame is kept.
 */
object TrackingRecording {
    class Frame(
        val timeNs: Long,
        val exposureNs: Long,
        val skewNs: Long,
        val rot: DoubleArray,
        val width: Int,
        val height: Int,
        val k: ColorScanSession.Intrinsics,
        val spots: RawSpots
    ) {
        fun toSpotFrame(): SpotFrame = SpotFrame.of(timeNs, exposureNs, skewNs, rot, spots, k, width, height)
    }

    const val OUTCOME_HEADER = "time_ns,mode,inliers,carried,rms_px,spots,track_ms,latency_ms,color_gate,reason"

    class Writer(val dir: File, cloud: LedCloud, note: String = "phonetrack") {
        private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "PhoneTrackRec").apply { isDaemon = true } }
        private val pending = AtomicInteger(0)
        private val frames: DataOutputStream
        private val sent: DataOutputStream
        private val outcomes: PrintWriter

        @Volatile var framesWritten = 0
            private set

        @Volatile var framesDropped = 0
            private set

        init {
            dir.mkdirs()
            File(dir, "meta.txt").writeText("$note\nstarted ${System.currentTimeMillis()}\n")
            File(dir, "tree.json").writeText(LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), cloud))
            frames = DataOutputStream(BufferedOutputStream(gzip(File(dir, "spots.bin.gz")), 1 shl 16))
            sent = DataOutputStream(BufferedOutputStream(gzip(File(dir, "sent.bin.gz")), 1 shl 16))
            outcomes = PrintWriter(File(dir, "outcomes.csv").bufferedWriter())
            outcomes.println(OUTCOME_HEADER)
        }

        fun addFrame(f: Frame) {
            if (pending.get() >= MAX_PENDING) {
                framesDropped++
                return
            }
            pending.incrementAndGet()
            exec.execute {
                try {
                    write(frames, f)
                    framesWritten++
                } finally {
                    pending.decrementAndGet()
                }
            }
        }

        fun addSent(timeNs: Long, rgb: ByteArray) {
            val copy = rgb.copyOf()
            exec.execute {
                sent.writeLong(timeNs)
                sent.writeInt(copy.size)
                sent.write(copy)
            }
        }

        fun addOutcome(line: String) {
            exec.execute { outcomes.println(line) }
        }

        fun close() {
            exec.execute {
                runCatching { frames.close() }
                runCatching { sent.close() }
                runCatching { outcomes.close() }
            }
            exec.shutdown()
            exec.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun write(s: DataOutputStream, f: Frame) {
        s.writeLong(f.timeNs)
        s.writeLong(f.exposureNs)
        s.writeLong(f.skewNs)
        for (v in f.rot) s.writeDouble(v)
        s.writeInt(f.width)
        s.writeInt(f.height)
        s.writeDouble(f.k.fx)
        s.writeDouble(f.k.fy)
        s.writeDouble(f.k.cx)
        s.writeDouble(f.k.cy)
        for (i in 0 until 5) s.writeDouble(f.k.dist.getOrElse(i) { 0.0 })
        val r = f.spots
        s.writeInt(r.n)
        for (i in 0 until r.n) {
            s.writeFloat(r.px[i])
            s.writeFloat(r.py[i])
            s.writeFloat(r.peak[i])
            s.writeFloat(r.strength[i])
            s.writeFloat(r.r[i])
            s.writeFloat(r.g[i])
            s.writeFloat(r.b[i])
        }
    }

    /** Calls [fn] with each recorded frame in order. */
    fun forEachFrame(dir: File, fn: (Frame) -> Unit) {
        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(File(dir, "spots.bin.gz"))), 1 shl 16)).use { s ->
            while (true) {
                val t = try { s.readLong() } catch (_: EOFException) { break }
                val exp = s.readLong()
                val skew = s.readLong()
                val rot = DoubleArray(9) { s.readDouble() }
                val w = s.readInt()
                val h = s.readInt()
                val k = ColorScanSession.Intrinsics(s.readDouble(), s.readDouble(), s.readDouble(), s.readDouble(), DoubleArray(5) { s.readDouble() })
                val n = s.readInt()
                val px = FloatArray(n)
                val py = FloatArray(n)
                val pk = FloatArray(n)
                val st = FloatArray(n)
                val r = FloatArray(n)
                val g = FloatArray(n)
                val b = FloatArray(n)
                for (i in 0 until n) {
                    px[i] = s.readFloat()
                    py[i] = s.readFloat()
                    pk[i] = s.readFloat()
                    st[i] = s.readFloat()
                    r[i] = s.readFloat()
                    g[i] = s.readFloat()
                    b[i] = s.readFloat()
                }
                fn(Frame(t, exp, skew, rot, w, h, k, RawSpots(n, px, py, pk, st, r, g, b)))
            }
        }
    }

    /** The recorded sent frames as [ShownFrames] (none if the file is missing). */
    fun readShown(dir: File): ListShownFrames {
        val shown = ListShownFrames()
        val f = File(dir, "sent.bin.gz")
        if (!f.exists()) return shown
        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(f)), 1 shl 16)).use { s ->
            while (true) {
                val t = try { s.readLong() } catch (_: EOFException) { break }
                val b = ByteArray(s.readInt())
                s.readFully(b)
                shown.add(t, b)
            }
        }
        return shown
    }

    fun readTree(dir: File): LedCloud =
        LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), File(dir, "tree.json").readText())

    private const val MAX_PENDING = 240

    private fun gzip(f: File) =
        object : GZIPOutputStream(FileOutputStream(f), 1 shl 16) {
            init {
                def.setLevel(Deflater.BEST_SPEED)
            }
        }
}
