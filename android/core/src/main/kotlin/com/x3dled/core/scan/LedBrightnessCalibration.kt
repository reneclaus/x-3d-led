package com.x3dled.core.scan

import com.x3dled.core.model.GrayscaleFrame
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Pre-scan LED brightness calibration experiment (DECISIONS.md 6.19).
 *
 * ARCore owns the camera's auto-exposure, so instead of shortening the exposure we dim the LEDs:
 * for each flash color, light a subset of LEDs at decreasing levels and keep the brightest level
 * whose LED blobs are not saturated at the exposure ARCore picks. The chosen levels become
 * [BrightnessCaps] that the scan driver applies to every active flash color.
 */

/** Hue families of the live scan's active flash colors (see [LiveLedState]). */
enum class LedColorClass(val baseRgb: Int) {
    WHITE(0xFFFFFF),
    ORANGE(0xFF7018),
    MAGENTA(0xFF55FF),
    GREEN(0x18B818);

    companion object {
        /** Classifies a packed `0xRRGGBB` color, or returns `null` for black / other hues. */
        fun classify(rgb: Int): LedColorClass? {
            val r = (rgb ushr 16) and 0xFF
            val g = (rgb ushr 8) and 0xFF
            val b = rgb and 0xFF
            val mx = max(r, max(g, b))
            if (mx == 0) return null
            val mn = min(r, min(g, b))
            return when {
                mn >= 0.8 * mx -> WHITE
                g == mx && r < 0.5 * mx && b < 0.5 * mx -> GREEN
                r == mx && b >= 0.5 * mx -> MAGENTA
                r == mx && g >= b -> ORANGE
                else -> null
            }
        }
    }
}

/** How many LEDs are lit together while calibrating (AE reacts to the total light). */
enum class CalibrationDensity {
    SPARSE,
    DENSE;

    fun litCount(ledCount: Int): Int {
        val n = ledCount.coerceAtLeast(1)
        val count =
            when (this) {
                SPARSE -> max(4, n / 16)
                // Matches the most LEDs a scan lights at once (anchor slots of a 240-LED cycle).
                DENSE -> min(240, max(4, n / 3))
            }
        return count.coerceAtMost(n)
    }
}

/**
 * Per-color brightness caps: [levels] maps a class to the highest allowed brightness as a fraction
 * of the class's base color. Colors already dimmer than the cap are left unchanged.
 */
class BrightnessCaps(val levels: Map<LedColorClass, Double>) {
    fun apply(rgb: Int): Int {
        val cls = LedColorClass.classify(rgb) ?: return rgb
        val cap = levels[cls] ?: return rgb
        if (cap >= 1.0) return rgb
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        val base = cls.baseRgb
        val baseMax =
            max((base ushr 16) and 0xFF, max((base ushr 8) and 0xFF, base and 0xFF)).toDouble()
        val rel = max(r, max(g, b)) / baseMax
        if (rel <= cap) return rgb
        val f = cap.coerceAtLeast(0.0) / rel
        fun scale(c: Int): Int = if (c == 0) 0 else (c * f).roundToInt().coerceIn(1, 255)
        return (scale(r) shl 16) or (scale(g) shl 8) or scale(b)
    }

    fun applyAll(colors: IntArray): IntArray = IntArray(colors.size) { apply(colors[it]) }

    companion object {
        /** The [cls] base color scaled to [level]. */
        fun colorAt(cls: LedColorClass, level: Double): Int =
            BrightnessCaps(mapOf(cls to level)).apply(cls.baseRgb)
    }
}

object LedBrightnessCalibrator {
    /** Brightness levels tried, roughly half a stop apart. */
    val LADDER: DoubleArray = doubleArrayOf(1.0, 0.7, 0.5, 0.35, 0.25, 0.18, 0.125, 0.09, 0.06)

    data class Criteria(
        /** A blob whose raw peak luma reaches this is counted as saturated. */
        val saturationLuma: Int = 250,
        val maxSaturatedFraction: Double = 0.05,
        val maxP90PeakLuma: Double = 240.0,
        /** Fewer LED blobs than this means the LEDs are not in view: no conclusion. */
        val minBlobs: Int = 3,
        /** A dimmed level must still show this fraction of the blobs seen at full brightness. */
        val minVisibleFraction: Double = 0.5,
        val minPeakAboveBg: Double = 35.0,
        val peakWindowRadius: Int = 3,
        val offDilateRadius: Int = 2
    )

    data class Measurement(
        val blobCount: Int,
        val p50PeakLuma: Double,
        val p90PeakLuma: Double,
        val maxPeakLuma: Double,
        val saturatedFraction: Double,
        val offMeanLuma: Double,
        val onMeanLuma: Double
    )

    enum class Outcome {
        PASS,
        SATURATED,
        TOO_DIM,
        NO_DATA
    }

    /** Evenly spread LED indices, [count] of [ledCount]. */
    fun litSubset(ledCount: Int, count: Int): IntArray {
        val n = ledCount.coerceAtLeast(0)
        val k = count.coerceIn(0, n)
        if (k == 0) return IntArray(0)
        val step = n.toDouble() / k
        return IntArray(k) { i -> floor((i + 0.5) * step).toInt().coerceIn(0, n - 1) }
    }

    /**
     * Finds LED blobs that are lit in [onFrames] but not in [offFrames] and measures their raw
     * (not background-subtracted) peak luma. Returns `null` if either list is empty.
     */
    fun measure(
        onFrames: List<GrayscaleFrame>,
        offFrames: List<GrayscaleFrame>,
        criteria: Criteria = Criteria()
    ): Measurement? {
        if (onFrames.isEmpty() || offFrames.isEmpty()) return null
        val w = onFrames[0].width
        val h = onFrames[0].height
        val n = w * h
        val ons = onFrames.filter { it.width == w && it.height == h }
        val offs = offFrames.filter { it.width == w && it.height == h }
        if (ons.isEmpty() || offs.isEmpty()) return null

        // OFF reference: per-pixel max over the OFF frames, dilated so small hand shake between
        // the OFF and ON frames does not turn bright room edges into blobs.
        val offMax = IntArray(n)
        for (f in offs) {
            val l = f.luma
            for (i in 0 until n) {
                val v = l[i].toInt() and 0xFF
                if (v > offMax[i]) offMax[i] = v
            }
        }
        val background = dilateMax(offMax, w, h, criteria.offDilateRadius)

        val ref = ons[ons.size / 2]
        val blobs =
            BlobDetector.detect(
                ref,
                background = background,
                minPeakAboveBg = criteria.minPeakAboveBg,
                maxBlobs = 800
            )

        val r = criteria.peakWindowRadius
        val peaks = DoubleArray(blobs.size)
        val perFrame = IntArray(ons.size)
        for ((bi, blob) in blobs.withIndex()) {
            val cu = blob.u.roundToInt()
            val cv = blob.v.roundToInt()
            for ((fi, f) in ons.withIndex()) {
                var best = 0
                for (y in max(0, cv - r)..min(h - 1, cv + r)) {
                    val row = y * w
                    for (x in max(0, cu - r)..min(w - 1, cu + r)) {
                        val v = f.luma[row + x].toInt() and 0xFF
                        if (v > best) best = v
                    }
                }
                perFrame[fi] = best
            }
            perFrame.sort()
            peaks[bi] = perFrame[perFrame.size / 2].toDouble()
        }
        peaks.sort()
        val sat = peaks.count { it >= criteria.saturationLuma }
        return Measurement(
            blobCount = blobs.size,
            p50PeakLuma = quantile(peaks, 0.5),
            p90PeakLuma = quantile(peaks, 0.9),
            maxPeakLuma = if (peaks.isEmpty()) 0.0 else peaks.last(),
            saturatedFraction = if (peaks.isEmpty()) 0.0 else sat.toDouble() / peaks.size,
            offMeanLuma = offs.map { meanLuma(it) }.average(),
            onMeanLuma = ons.map { meanLuma(it) }.average()
        )
    }

    fun evaluate(
        m: Measurement?,
        referenceBlobCount: Int?,
        criteria: Criteria = Criteria()
    ): Outcome = when {
        m == null || m.blobCount < criteria.minBlobs -> Outcome.NO_DATA
        m.saturatedFraction > criteria.maxSaturatedFraction ||
            m.p90PeakLuma > criteria.maxP90PeakLuma -> Outcome.SATURATED
        referenceBlobCount != null &&
            m.blobCount < criteria.minVisibleFraction * referenceBlobCount -> Outcome.TOO_DIM
        else -> Outcome.PASS
    }

    /**
     * Searches [ladder] for the brightest level that does not saturate. Tries full brightness
     * first; if that saturates, bisects the dimmer levels assuming saturation falls with level.
     */
    class LevelSearch(private val ladder: DoubleArray = LADDER) {
        private var lo = 1
        private var hi = ladder.size - 1
        private var nextIdx: Int? = 0
        private var bestPass = -1
        private var dimmestSaturated = -1

        /** Blob count at full brightness, used to detect levels too dim to see. */
        var referenceBlobCount: Int? = null
            private set

        /** False if the LEDs were never seen well enough to judge saturation. */
        var conclusive: Boolean = true
            private set

        val isDone: Boolean get() = nextIdx == null

        fun nextLevel(): Double? = nextIdx?.let { ladder[it] }

        fun record(outcome: Outcome, blobCount: Int) {
            val idx = nextIdx ?: return
            if (idx == 0) {
                referenceBlobCount = blobCount
                when (outcome) {
                    Outcome.PASS -> {
                        bestPass = 0
                        nextIdx = null
                    }
                    Outcome.SATURATED -> {
                        dimmestSaturated = 0
                        nextIdx = if (lo <= hi) (lo + hi) / 2 else null
                    }
                    Outcome.TOO_DIM, Outcome.NO_DATA -> {
                        conclusive = false
                        nextIdx = null
                    }
                }
                return
            }
            when (outcome) {
                Outcome.PASS -> {
                    bestPass = idx
                    hi = idx - 1
                }
                Outcome.SATURATED -> {
                    dimmestSaturated = max(dimmestSaturated, idx)
                    lo = idx + 1
                }
                Outcome.TOO_DIM, Outcome.NO_DATA -> hi = idx - 1
            }
            nextIdx = if (lo <= hi) (lo + hi) / 2 else null
        }

        /** Chosen level: brightest passing level, else dimmest still-visible level, else 1.0. */
        val resultLevel: Double
            get() =
                when {
                    bestPass >= 0 -> ladder[bestPass]
                    dimmestSaturated >= 0 -> ladder[dimmestSaturated]
                    else -> 1.0
                }
    }

    /** Per class: the lowest conclusive level across densities (1.0 if none was conclusive). */
    fun combineLevels(
        results: Map<Pair<LedColorClass, CalibrationDensity>, LevelSearch>
    ): Map<LedColorClass, Double> {
        val out = LinkedHashMap<LedColorClass, Double>()
        for (cls in LedColorClass.entries) {
            val conclusive =
                results.filterKeys { it.first == cls }.values.filter { it.conclusive }
            out[cls] = conclusive.minOfOrNull { it.resultLevel } ?: 1.0
        }
        return out
    }

    private fun quantile(sorted: DoubleArray, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (q * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun meanLuma(f: GrayscaleFrame): Double {
        var sum = 0L
        for (b in f.luma) sum += (b.toInt() and 0xFF)
        return sum.toDouble() / f.luma.size.coerceAtLeast(1)
    }

    private fun dilateMax(src: IntArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 0
                for (xx in max(0, x - radius)..min(w - 1, x + radius)) {
                    val v = src[row + xx]
                    if (v > m) m = v
                }
                tmp[row + x] = m
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var m = 0
                for (yy in max(0, y - radius)..min(h - 1, y + radius)) {
                    val v = tmp[yy * w + x]
                    if (v > m) m = v
                }
                out[y * w + x] = m.toFloat()
            }
        }
        return out
    }
}
