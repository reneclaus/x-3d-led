package com.reneclaus.x3dled.core.colorscan

import com.reneclaus.x3dled.core.model.LedCloud
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The decoded keyframes of all scans of one tree, kept next to its profile so that a rescan is
 * solved jointly with the earlier views rather than merged as point clouds (DECISIONS.md S11).
 *
 * Keyframe ids are `take * TAKE_ID_STRIDE + id within the take`. Observations are undistorted
 * normalized camera coordinates, as [ColorScanSession.keyframes] gives them, so takes with
 * different focus or intrinsics mix freely.
 */
class ScanKeyframes(
    val ledCount: Int,
    /** Focal length in stream pixels: only sets the SfM's pixel thresholds. */
    val fxPixels: Double,
    val sensorOrientation: Int,
    /** Number of takes so far; the next take's ids start at `takes * TAKE_ID_STRIDE`. */
    val takes: Int,
    val keyframes: List<Keyframe>,
    /** LEDs that the last solve could not place from their views alone (missing or strand-assisted). */
    val needViews: Set<Int> = emptySet()
) {
    class Keyframe(
        val id: Long,
        val leds: IntArray,
        /** (x, y) per LED, normalized camera coordinates. */
        val xn: DoubleArray,
        /** Measured up (unit, camera coordinates) from the game rotation vector, if any. */
        val gravityUpCam: DoubleArray?
    )

    val observationCount: Int get() = keyframes.sumOf { it.leds.size }

    /** Input for [ColorScanSolve.solve]. */
    fun solveInput(): List<Triple<Long, IntArray, DoubleArray>> = keyframes.map { Triple(it.id, it.leds, it.xn) }

    fun gravity(): Map<Long, DoubleArray> =
        keyframes.mapNotNull { k -> k.gravityUpCam?.let { k.id to it } }.toMap()

    /**
     * These keyframes plus one more take. When the total would exceed [maxKeyframes], the earlier
     * takes are thinned evenly (every new keyframe is kept): neighboring keyframes 100 ms apart
     * see nearly the same thing, so this mostly costs solve time, not coverage.
     */
    fun plusTake(
        take: List<Triple<Long, IntArray, DoubleArray>>,
        gravityUpCam: Map<Long, DoubleArray>,
        fx: Double,
        maxKeyframes: Int = MAX_KEYFRAMES
    ): ScanKeyframes {
        require(take.all { it.first in 0 until TAKE_ID_STRIDE }) { "take keyframe ids must be below $TAKE_ID_STRIDE" }
        val base = takes * TAKE_ID_STRIDE
        val added = take.map { (id, leds, xn) -> Keyframe(base + id, leds, xn, gravityUpCam[id]) }
        val room = (maxKeyframes - added.size).coerceAtLeast(maxKeyframes / 3)
        val kept =
            if (keyframes.size <= room) {
                keyframes
            } else {
                List(room) { keyframes[(it.toLong() * keyframes.size / room).toInt()] }
            }
        val nOld = keyframes.size.toDouble()
        val nNew = added.size.toDouble()
        return ScanKeyframes(
            ledCount = ledCount,
            fxPixels = (fxPixels * nOld + fx * nNew) / (nOld + nNew).coerceAtLeast(1.0),
            sensorOrientation = sensorOrientation,
            takes = takes + 1,
            keyframes = kept + added,
            needViews = needViews
        )
    }

    fun withNeedViews(leds: Set<Int>) = ScanKeyframes(ledCount, fxPixels, sensorOrientation, takes, keyframes, leds)

    fun write(file: File) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        DataOutputStream(GZIPOutputStream(tmp.outputStream().buffered(1 shl 16))).use { o ->
            o.writeBytes(MAGIC)
            o.writeInt(VERSION)
            o.writeInt(ledCount)
            o.writeDouble(fxPixels)
            o.writeInt(sensorOrientation)
            o.writeInt(takes)
            o.writeInt(needViews.size)
            needViews.sorted().forEach { o.writeInt(it) }
            o.writeInt(keyframes.size)
            for (k in keyframes) {
                o.writeLong(k.id)
                o.writeInt(k.leds.size)
                val g = k.gravityUpCam
                o.writeBoolean(g != null)
                if (g != null) for (c in 0 until 3) o.writeFloat(g[c].toFloat())
                for (l in k.leds) o.writeShort(l)
                for (x in k.xn) o.writeFloat(x.toFloat())
            }
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("cannot write $file")
        }
    }

    companion object {
        const val TAKE_ID_STRIDE = 1_000_000L

        /** About three takes' worth; the joint solve's time grows linearly with keyframes. */
        const val MAX_KEYFRAMES = 2400

        private const val MAGIC = "X3DLKFS1"
        private const val VERSION = 1

        /** The first take of a tree. */
        fun firstTake(
            ledCount: Int,
            sensorOrientation: Int,
            take: List<Triple<Long, IntArray, DoubleArray>>,
            gravityUpCam: Map<Long, DoubleArray>,
            fx: Double
        ): ScanKeyframes = ScanKeyframes(ledCount, fx, sensorOrientation, 0, emptyList()).plusTake(take, gravityUpCam, fx)

        fun read(file: File): ScanKeyframes =
            DataInputStream(GZIPInputStream(file.inputStream().buffered(1 shl 16))).use { i ->
                val magic = ByteArray(MAGIC.length).also { i.readFully(it) }
                if (String(magic, Charsets.US_ASCII) != MAGIC) throw IOException("$file: not a keyframe file")
                val version = i.readInt()
                if (version != VERSION) throw IOException("$file: unsupported version $version")
                val ledCount = i.readInt()
                val fx = i.readDouble()
                val orientation = i.readInt()
                val takes = i.readInt()
                val need = HashSet<Int>().also { s -> repeat(i.readInt()) { s.add(i.readInt()) } }
                val n = i.readInt()
                val kfs = ArrayList<Keyframe>(n)
                repeat(n) {
                    val id = i.readLong()
                    val m = i.readInt()
                    val g = if (i.readBoolean()) DoubleArray(3) { i.readFloat().toDouble() } else null
                    val leds = IntArray(m) { i.readShort().toInt() and 0xffff }
                    val xn = DoubleArray(2 * m) { i.readFloat().toDouble() }
                    kfs.add(Keyframe(id, leds, xn, g))
                }
                ScanKeyframes(ledCount, fx, orientation, takes, kfs, need)
            }
    }
}

/** A solved tree: SfM result, its tree-frame alignment and cloud, and the keyframes it came from. */
class TreeSolve(
    val result: ColorScanSolve.Result,
    val alignment: ColorScanTreeFrame.Alignment?,
    /** Tree-frame cloud (meters, z up, gaps filled) when the solve succeeded. */
    val cloud: LedCloud?,
    /** The input keyframes with [ScanKeyframes.needViews] set from this solve. */
    val keyframes: ScanKeyframes
) {
    companion object {
        /** SfM on all of [kfs], then gravity up, LED-spacing scale and gap filling. */
        fun solve(
            kfs: ScanKeyframes,
            neighborSpacingM: Double = ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M,
            config: ColorScanSfm.Config = ColorScanSfm.Config(),
            seed: ColorScanSolve.Seed? = null,
            /** A seeded solve placing fewer LEDs than this is redone from scratch. */
            seedMinPoints: Int = 0
        ): TreeSolve {
            val input = kfs.solveInput()
            val seeded = seed?.let { ColorScanSolve.solve(input, kfs.fxPixels, config, it) }
            val r =
                if (seeded != null && seeded.ok && seeded.points.size >= seedMinPoints &&
                    seeded.registered >= 0.8 * seeded.keyframes
                ) {
                    seeded
                } else {
                    val fresh = ColorScanSolve.solve(input, kfs.fxPixels, config)
                    val better = seeded != null && seeded.ok &&
                        (seeded.points.size > fresh.points.size || seeded.points.size == fresh.points.size && seeded.registered >= fresh.registered)
                    if (better) seeded!! else fresh
                }
            val need = (0 until kfs.ledCount).filter { it !in r.points || it in r.strandAssisted }.toSet()
            if (!r.ok || r.points.size < 10) return TreeSolve(r, null, null, kfs.withNeedViews(need))
            val upCam = doubleArrayOf(if (kfs.sensorOrientation == 270) 1.0 else -1.0, 0.0, 0.0)
            val al = ColorScanTreeFrame.align(r, upCam, neighborSpacingM, kfs.gravity())
            val cloud = ColorScanTreeFrame.toLedCloud(r, al, kfs.ledCount, "colorscan")
            return TreeSolve(r, al, cloud, kfs.withNeedViews(need))
        }
    }
}
