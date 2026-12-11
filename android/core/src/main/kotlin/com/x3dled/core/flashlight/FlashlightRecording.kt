package com.x3dled.core.flashlight

import com.x3dled.core.model.LedCloud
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A flashlight-tracking recording, for replaying the localizer offline
 * (`./gradlew :core:runFlashlightReplay --args="<dir>"`). One directory holds:
 * - `meta.json` ([Meta]): the camera and the downsampled image size;
 * - `tree.json`: the tree map in use;
 * - `frames.bin.gz`: each processed camera frame: time (System.nanoTime), exposure, the rotation
 *   sensor's reading, and the downsampled brightness image (one byte per pixel);
 * - `sent.bin.gz`: every frame sent to the tree, with its time;
 * - `outcomes.csv`: what the phone's localizer made of each frame.
 */
object FlashlightRecording {
    @Serializable
    data class Meta(
        val fullWidth: Int,
        val fullHeight: Int,
        val step: Int,
        val tanHalfX: Double,
        val tanHalfY: Double,
        val sensorOrientation: Int,
        val treeId: String,
        val startedAtEpochMs: Long,
        val note: String = ""
    ) {
        val camera: CameraModel
            get() = CameraModel(tanHalfX, tanHalfY, sensorOrientation)
    }

    class Frame(
        val timeNs: Long,
        val exposureUs: Int,
        val iso: Int,
        val rot: DoubleArray?,
        val width: Int,
        val height: Int,
        val image: ByteArray
    )

    class Sent(val timeNs: Long, val rgb: ByteArray)

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Writes a recording on its own thread; frames that arrive while [MAX_PENDING] are still
     * queued are dropped (and counted) rather than slowing the tracker.
     */
    class Writer(val dir: File, meta: Meta, cloud: LedCloud) {
        private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "FlashlightRec").apply { isDaemon = true } }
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
            File(dir, "meta.json").writeText(json.encodeToString(Meta.serializer(), meta))
            File(dir, "tree.json").writeText(LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), cloud))
            frames = DataOutputStream(BufferedOutputStream(fastGzip(File(dir, "frames.bin.gz")), 1 shl 16))
            sent = DataOutputStream(BufferedOutputStream(fastGzip(File(dir, "sent.bin.gz")), 1 shl 16))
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
                    frames.writeLong(f.timeNs)
                    frames.writeInt(f.exposureUs)
                    frames.writeInt(f.iso)
                    frames.writeBoolean(f.rot != null)
                    f.rot?.forEach { frames.writeDouble(it) }
                    frames.writeInt(f.width)
                    frames.writeInt(f.height)
                    frames.write(f.image, 0, f.width * f.height)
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

        fun addOutcome(timeNs: Long, line: String) {
            exec.execute { outcomes.println("$timeNs,$line") }
        }

        fun close() {
            exec.execute {
                runCatching { frames.close() }
                runCatching { sent.close() }
                runCatching { outcomes.close() }
            }
            exec.shutdown()
            exec.awaitTermination(10, TimeUnit.SECONDS)
        }

        private fun fastGzip(f: File) =
            object : GZIPOutputStream(FileOutputStream(f), 1 shl 16) {
                init {
                    def.setLevel(Deflater.BEST_SPEED)
                }
            }
    }

    /** Column names of `outcomes.csv` after the leading time column. */
    const val OUTCOME_HEADER =
        "timeNs,spots,lit,inliers,inTree,runnerUp,rmsPx,tracked,searched,hypotheses,ms,scoreMs,result,eyeX,eyeY,eyeZ,yawDeg,exposureUs"

    private const val MAX_PENDING = 6

    fun readMeta(dir: File): Meta = json.decodeFromString(Meta.serializer(), File(dir, "meta.json").readText())

    fun readTree(dir: File): LedCloud =
        LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), File(dir, "tree.json").readText())

    fun readSent(dir: File): List<Sent> {
        val f = File(dir, "sent.bin.gz")
        if (!f.exists()) return emptyList()
        val out = ArrayList<Sent>()
        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(f)), 1 shl 16)).use { s ->
            while (true) {
                val t = try { s.readLong() } catch (_: EOFException) { break }
                val n = s.readInt()
                val b = ByteArray(n)
                s.readFully(b)
                out.add(Sent(t, b))
            }
        }
        return out
    }

    /** Calls [onFrame] for each recorded camera frame in order (a truncated last frame is skipped). */
    fun forEachFrame(dir: File, onFrame: (Frame) -> Unit) {
        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(File(dir, "frames.bin.gz"))), 1 shl 16)).use { s ->
            while (true) {
                val f =
                    try {
                        val t = s.readLong()
                        val exp = s.readInt()
                        val iso = s.readInt()
                        val rot = if (s.readBoolean()) DoubleArray(9) { s.readDouble() } else null
                        val w = s.readInt()
                        val h = s.readInt()
                        val img = ByteArray(w * h)
                        s.readFully(img)
                        Frame(t, exp, iso, rot, w, h, img)
                    } catch (_: EOFException) {
                        break
                    } catch (_: java.util.zip.ZipException) {
                        break
                    }
                onFrame(f)
            }
        }
    }
}
