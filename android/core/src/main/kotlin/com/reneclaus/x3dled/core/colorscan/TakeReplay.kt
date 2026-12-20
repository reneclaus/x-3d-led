package com.reneclaus.x3dled.core.colorscan

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Replays a recorded scan take (`meta.json`, `blobs.bin`, `wled.bin`, `capture.csv`, `imu.csv`)
 * through a [ColorScanSession] in time order: each LED step is delivered when its send time is
 * reached.
 * Desktop parity tooling and tests; the phone feeds the session live.
 */
class TakeReplay(private val dir: File) {
    val meta: JsonObject = Json.parseToJsonElement(File(dir, "meta.json").readText()).jsonObject
    private val camera = meta["camera"]!!.jsonObject
    val width = camera["streamWidth"]?.jsonPrimitive?.int ?: 1920
    val height = camera["streamHeight"]?.jsonPrimitive?.int ?: 1080
    val sensorOrientation = camera["sensorOrientation"]?.jsonPrimitive?.int ?: 90

    /** The settings the take was recorded with (null if unreadable). */
    val settings: ColorScanSettings? =
        meta["settings"]?.let { runCatching { Json { ignoreUnknownKeys = true }.decodeFromJsonElement(ColorScanSettings.serializer(), it) }.getOrNull() }

    /** The take's calibrated color model (DECISIONS.md S16); null for takes before it: the default. */
    val colorModel: ColorModelParams? get() = settings?.colorModel

    /**
     * Blob color samples per color as [ColorCalibration] gates them, from the whole take (blobs of
     * all three colors at once, so a blob's own color decides): to try a fitted model on a take.
     */
    fun colorSamples(): Array<List<DoubleArray>> {
        val (dims, frames) = File(dir, "blobs.bin").inputStream().use { TakeIo.readBlobs(it) }
        val fields = meta["files"]?.jsonObject?.get("blobFields")?.jsonArray?.map { it.jsonPrimitive.content }
            ?: TakeIo.BLOB_FIELDS.take(dims[3])
        val cal = ColorCalibration(ColorLevels(), fields)
        val out = Array(3) { ArrayList<DoubleArray>() }
        for (fr in frames) for (c in 0 until 3) cal.samples(c, fr.blobs, fr.blobs.size / dims[3], out[c])
        return Array(3) { out[it] }
    }

    /** The take's LED code ([ColorCodePattern.CODE_RANDOM] for takes recorded before HISTORY.md 6.32). */
    val code: String = meta["code"]?.jsonPrimitive?.content ?: ColorCodePattern.CODE_RANDOM

    private class Capture(
        val t: LongArray,
        val exposure: LongArray,
        val skew: LongArray,
        val fx: DoubleArray,
        val fy: DoubleArray,
        val cx: DoubleArray,
        val cy: DoubleArray
    )

    private class Step(val step: Long, val sendNs: Long, val symbols: ByteArray)

    /**
     * [useImu]: pass the camera orientation from imu.csv's game rotation vector with each frame.
     * [symbolsHook] may change a step's symbols (a copy) before the session sees them, and
     * [frameFilter] a frame (by index) before it is processed, e.g. to simulate LEDs turned off.
     * [sendShiftNs] moves every step's send time earlier, as if the tree showed it that much later.
     */
    fun run(
        session: ColorScanSession,
        useImu: Boolean = true,
        symbolsHook: ((Long, Long, ByteArray) -> Unit)? = null,
        frameFilter: ((Int, ColorScanSession.Frame) -> ColorScanSession.Frame)? = null,
        sendShiftNs: Long = 0L,
        onFrame: ((Long, ColorScanSession.FrameResult) -> Unit)? = null
    ) {
        val grv = if (useImu) gameRotationVectors() else emptyList()
        var gi = 0
        val cap = readCapture()
        val steps = readWled()
        val (dims, frames) = File(dir, "blobs.bin").inputStream().use { TakeIo.readBlobs(it) }
        val fields = meta["files"]?.jsonObject?.get("blobFields")?.jsonArray?.map { it.jsonPrimitive.content }
            ?: TakeIo.BLOB_FIELDS.take(dims[3])
        val layout = ColorScanSession.BlobLayout(fields)
        require(layout.stride == dims[3]) { "blobFields ${fields.size} != floatsPerBlob ${dims[3]}" }
        val dist = camera["distortion"]?.jsonArray?.map { it.jsonPrimitive.double }?.toDoubleArray()
        val (aw, ah) = activeArray()
        var si = 0
        var ci = 0
        for ((fi, fr) in frames.withIndex()) {
            while (si < steps.size && steps[si].sendNs - sendShiftNs <= fr.timestampNs) {
                val sendNs = steps[si].sendNs - sendShiftNs
                val sym = if (symbolsHook != null) steps[si].symbols.copyOf().also { symbolsHook(steps[si].step, sendNs, it) } else steps[si].symbols
                session.onStepSent(steps[si].step, sendNs, sym)
                si++
            }
            while (ci + 1 < cap.t.size && kotlin.math.abs(cap.t[ci + 1] - fr.timestampNs) <= kotlin.math.abs(cap.t[ci] - fr.timestampNs)) ci++
            val k = ColorScanSession.Intrinsics.fromActiveArray(
                cap.fx[ci], cap.fy[ci], cap.cx[ci], cap.cy[ci], aw, ah, width, height, dist
            )
            while (gi + 1 < grv.size && kotlin.math.abs(grv[gi + 1].first - fr.timestampNs) <= kotlin.math.abs(grv[gi].first - fr.timestampNs)) gi++
            val w = if (grv.isNotEmpty() && kotlin.math.abs(grv[gi].first - fr.timestampNs) < 50_000_000L) {
                ColorScanTreeFrame.worldFromCamera(grv[gi].second, sensorOrientation)
            } else {
                null
            }
            val raw = layout.toFrame(fr.timestampNs, cap.exposure[ci], cap.skew[ci], fr.blobs, fr.blobs.size / layout.stride, k, w)
            val frame = frameFilter?.invoke(fi, raw) ?: raw
            val res = session.onFrame(frame)
            onFrame?.invoke(fr.timestampNs, res)
        }
    }

    /** Game-rotation-vector samples from imu.csv as (tNs, x, y, z, w), sorted by time. */
    fun gameRotationVectors(): List<Pair<Long, FloatArray>> {
        val f = File(dir, "imu.csv")
        if (!f.exists()) return emptyList()
        val out = ArrayList<Pair<Long, FloatArray>>()
        f.useLines { lines ->
            for (line in lines) {
                if (!line.startsWith("grv,")) continue
                val p = line.split(',')
                if (p.size < 6) continue
                out.add(p[1].toLong() to floatArrayOf(p[2].toFloat(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat()))
            }
        }
        return out.sortedBy { it.first }
    }

    /** Median focal length in stream pixels. */
    fun fxPixels(): Double {
        val cap = readCapture()
        return cap.fx.sorted()[cap.fx.size / 2] * width / activeArray().first
    }

    /** Active array size from meta ("left,top,width,height"), else the Pixel 8a main camera's. */
    private fun activeArray(): Pair<Double, Double> {
        val parts = camera["activeArray"]?.jsonPrimitive?.content?.split(',')?.mapNotNull { it.toDoubleOrNull() }
        return if (parts != null && parts.size == 4) parts[2] to parts[3] else ACTIVE_W to ACTIVE_H
    }

    private fun readCapture(): Capture {
        val lines = File(dir, "capture.csv").readLines().filter { it.isNotBlank() }
        val head = lines[0].split(',')
        fun col(name: String) = head.indexOf(name)
        val rows = lines.drop(1).map { it.split(',') }
        fun longs(name: String) = LongArray(rows.size) { rows[it][col(name)].toDoubleOrNull()?.toLong() ?: 0L }
        fun doubles(name: String) = DoubleArray(rows.size) { rows[it][col(name)].toDoubleOrNull() ?: Double.NaN }
        return Capture(
            longs("tNs"), longs("exposureNs"), longs("rollingShutterSkewNs"),
            doubles("fx"), doubles("fy"), doubles("cx"), doubles("cy")
        )
    }

    private fun readWled(): List<Step> {
        val bytes = File(dir, "wled.bin").readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = String(bytes, 0, 8, Charsets.US_ASCII)
        require(magic == TakeIo.WLED_MAGIC) { "bad magic $magic" }
        bb.position(8)
        bb.getInt()
        val ledCount = bb.getInt()
        val rec = 40 + ledCount * 3
        val out = ArrayList<Step>()
        var o = 16
        while (o + rec <= bytes.size) {
            val s0 = bb.getLong(o)
            val step = bb.getLong(o + 16)
            val sym = ByteArray(ledCount)
            for (i in 0 until ledCount) {
                val r = bytes[o + 40 + 3 * i].toInt() and 0xff
                val g = bytes[o + 41 + 3 * i].toInt() and 0xff
                val b = bytes[o + 42 + 3 * i].toInt() and 0xff
                sym[i] = when {
                    r == 0 && g == 0 && b == 0 -> 0
                    r >= g && r >= b -> 1
                    g >= b -> 2
                    else -> 3
                }.toByte()
            }
            out.add(Step(step, s0, sym))
            o += rec
        }
        return out
    }

    companion object {
        private const val ACTIVE_W = 4624.0
        private const val ACTIVE_H = 3472.0

        fun ledCount(dir: File): Int {
            val bytes = File(dir, "wled.bin").inputStream().use { it.readNBytes(16) }
            return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        }
    }
}
