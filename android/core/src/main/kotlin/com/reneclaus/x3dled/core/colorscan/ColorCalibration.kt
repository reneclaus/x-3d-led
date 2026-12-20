package com.reneclaus.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Calibrates a scan's LED drive levels and color model before the code starts (DECISIONS.md
 * S16), so the scan suits the string and the camera at hand rather than the ones the defaults
 * were tuned on.
 *
 * The tree shows one color at a time ([phase]: red, green, blue), every LED at that color's
 * drive value. A phase's samples are its blobs whose color is mostly that color: at least
 * [Config.minShare] of the blob's color is that channel, the largest of the three. Ambient lights
 * and sun glints are near white and drop out.
 * - **Drive levels**: the median blurred peak of a color's samples should be
 *   [Config.targetPeak]. A color further off than [Config.tolerance] gets a new drive value (the
 *   camera's output taken as gamma [Config.gamma]; a saturated median cuts it to a third) and is shown
 *   again, for at most [Config.maxRounds] rounds.
 * - **Color model**: per color, from its last phase's samples, the median chromaticity and the
 *   covariance of the [Config.keepShare] nearest to it, scaled up for the trimming, plus
 *   [Config.varianceFloor] ([fitModel]).
 *
 * A color with fewer than [Config.minSamples] samples keeps its drive value, and the model stays
 * the default.
 */
class ColorCalibration(
    start: ColorLevels,
    /** The blob record layout ([TakeIo.BLOB_FIELDS]). */
    fields: List<String>,
    private val config: Config = Config()
) {
    data class Config(
        /** Median blurred peak (0..255) a color aims for: about what the lab takes had at level 110. */
        val targetPeak: Double = 150.0,
        val tolerance: Double = 0.15,
        /** A median at or above this is saturated: the drive value goes to a third. */
        val saturatedPeak: Double = 230.0,
        val gamma: Double = 2.2,
        val maxRounds: Int = 3,
        val minSamples: Int = 40,
        val minShare: Double = 0.45,
        val minDrive: Int = 8,
        /** Share of a color's samples nearest its median that its covariance comes from. */
        val keepShare: Double = 0.8,
        /** Added to each color's chromaticity variances: one view of the tree is not the whole walk. */
        val varianceFloor: Double = 0.0005
    )

    /** What to show: every LED at drive value [drive] (0..255) of color [color] (0 red, 1 green, 2 blue). */
    data class Phase(val color: Int, val drive: Int, val round: Int)

    class Result(
        val levels: ColorLevels,
        /** Null when a color had too few samples: the scan keeps the default model. */
        val model: ColorModelParams?,
        /** Per color: samples of its last phase and their median blurred peak (NaN without). */
        val samples: IntArray,
        val medianPeaks: DoubleArray,
        val rounds: Int,
        /** For the scan page when the calibration did not fully work; null when it did. */
        val warning: String?
    )

    private val iPeak = fields.indexOf("blurPeak")
    private val ir = fields.indexOf("r")
    private val ig = fields.indexOf("g")
    private val ib = fields.indexOf("b")
    private val ihr = fields.indexOf("hr")
    private val ihg = fields.indexOf("hg")
    private val ihb = fields.indexOf("hb")
    private val stride = fields.size

    init {
        require(iPeak >= 0 && ir >= 0 && ig >= 0 && ib >= 0) { "blob layout lacks blurPeak/r/g/b: $fields" }
    }

    private val drive = IntArray(3) { start.drive(it).coerceIn(config.minDrive, 255) }
    private val done = BooleanArray(3)
    private val tooFew = BooleanArray(3)
    private val tooDim = BooleanArray(3)
    private val medians = DoubleArray(3) { Double.NaN }
    private val counts = IntArray(3)

    /** Chromaticity (x, y) of each color's samples in its last phase. */
    private val last = arrayOfNulls<List<DoubleArray>>(3)
    private val current = ArrayList<DoubleArray>()
    private val currentPeaks = ArrayList<Double>()
    private var round = 0
    private var color = 0

    /** The phase to show now, or null when the calibration is done. */
    fun phase(): Phase? {
        while (round < config.maxRounds) {
            if (color > 2) {
                round++
                color = 0
                continue
            }
            if (!done[color]) return Phase(color, drive[color], round)
            color++
        }
        return null
    }

    /** A frame taken while the current [phase] showed (after the tree had switched to it). */
    fun onFrame(data: FloatArray, n: Int) {
        val ph = phase() ?: return
        samples(ph.color, data, n, current, currentPeaks)
    }

    /**
     * Adds the chromaticity (x, y) of [n] blobs in [data] that count as color [c] to [out], and
     * their blurred peaks to [peaks].
     */
    fun samples(c: Int, data: FloatArray, n: Int, out: MutableList<DoubleArray>, peaks: MutableList<Double>? = null) {
        val rgb = FloatArray(3)
        for (i in 0 until n) {
            val o = i * stride
            blobColor(data, o, rgb)
            val s = rgb[0] + rgb[1] + rgb[2]
            if (s <= 0f) continue
            if (rgb[c] / s < config.minShare || rgb[c] < rgb[(c + 1) % 3] || rgb[c] < rgb[(c + 2) % 3]) continue
            out.add(doubleArrayOf((rgb[0] / s).toDouble(), (rgb[1] / s).toDouble()))
            peaks?.add(data[o + iPeak].toDouble())
        }
    }

    /** Ends the current phase: judges its color's drive value and moves on. */
    fun endPhase() {
        val ph = phase() ?: return
        val c = ph.color
        counts[c] = current.size
        if (current.size < config.minSamples) {
            tooFew[c] = true
            done[c] = true
        } else {
            val m = currentPeaks.sorted()[currentPeaks.size / 2]
            medians[c] = m
            last[c] = ArrayList(current)
            val factor =
                if (m >= config.saturatedPeak) {
                    1.0 / 3
                } else {
                    (config.targetPeak / m).pow(config.gamma).coerceIn(1.0 / 3, 3.0)
                }
            if (abs(m / config.targetPeak - 1) <= config.tolerance) {
                done[c] = true
            } else {
                val next = (drive[c] * factor).roundToInt().coerceIn(config.minDrive, 255)
                if (next == drive[c]) {
                    // At a limit: as good as it gets.
                    done[c] = true
                    if (m < config.targetPeak) tooDim[c] = true
                }
                drive[c] = next
            }
        }
        current.clear()
        currentPeaks.clear()
        color++
    }

    fun result(): Result {
        val model = if (last.all { it != null }) fitModel(Array(3) { last[it]!! }, config) else null
        val names = listOf("red", "green", "blue")
        val warning = when {
            tooFew.any { it } ->
                "Could not see the tree's ${names.filterIndexed { i, _ -> tooFew[i] }.joinToString(" and ")} LEDs: usual colors used. Keep the tree in view when starting."
            tooDim.any { it } -> "The LEDs look dim to the camera: come closer to the tree."
            else -> null
        }
        return Result(ColorLevels.of(drive), model, counts.copyOf(), medians.copyOf(), round + 1, warning)
    }

    /** The blob's color: halo when it has one, else the intensity-weighted color. */
    private fun blobColor(data: FloatArray, o: Int, out: FloatArray) {
        if (ihr >= 0 && ihg >= 0 && ihb >= 0 && data[o + ihr] + data[o + ihg] + data[o + ihb] > 0f) {
            out[0] = data[o + ihr]
            out[1] = data[o + ihg]
            out[2] = data[o + ihb]
        } else {
            out[0] = data[o + ir]
            out[1] = data[o + ig]
            out[2] = data[o + ib]
        }
    }

    companion object {
        /**
         * The color model from chromaticity samples (x, y) per color: the median, and the
         * covariance of the [Config.keepShare] nearest samples scaled up for the trimming (for a
         * 2D Gaussian, the inner 80% has 0.6 of its variance) plus [Config.varianceFloor].
         */
        fun fitModel(samples: Array<List<DoubleArray>>, config: Config = Config()): ColorModelParams {
            require(samples.size == 3)
            val mu = ArrayList<Double>()
            val cov = ArrayList<Double>()
            for (c in 0 until 3) {
                val pts = samples[c]
                require(pts.size >= 3) { "color $c has ${pts.size} samples" }
                val mx = median(pts.map { it[0] })
                val my = median(pts.map { it[1] })
                val keep = pts.sortedBy { (it[0] - mx) * (it[0] - mx) + (it[1] - my) * (it[1] - my) }
                    .take((pts.size * config.keepShare).toInt().coerceAtLeast(3))
                val ax = keep.sumOf { it[0] } / keep.size
                val ay = keep.sumOf { it[1] } / keep.size
                var sxx = 0.0
                var sxy = 0.0
                var syy = 0.0
                for (p in keep) {
                    val dx = p[0] - ax
                    val dy = p[1] - ay
                    sxx += dx * dx
                    sxy += dx * dy
                    syy += dy * dy
                }
                val k = trimScale(config.keepShare) / (keep.size - 1)
                val xx = sxx * k + config.varianceFloor
                val yy = syy * k + config.varianceFloor
                // Keep it positive definite.
                val xy = (sxy * k).coerceIn(-0.95 * sqrt(xx * yy), 0.95 * sqrt(xx * yy))
                mu.add(mx)
                mu.add(my)
                cov.addAll(listOf(xx, xy, xy, yy))
            }
            return ColorModelParams(mu, cov)
        }

        /**
         * 1 / (variance share of a 2D standard Gaussian's inner [share] by radius): with
         * r² = -2 ln(1 - share), that share is 1 - (r²/2) e^(-r²/2) / share.
         */
        private fun trimScale(share: Double): Double {
            if (share >= 1.0) return 1.0
            val half = -kotlin.math.ln(1 - share)
            return 1.0 / (1 - half * (1 - share) / share)
        }

        private fun median(v: List<Double>): Double {
            val s = v.sorted()
            return if (s.size % 2 == 1) s[s.size / 2] else 0.5 * (s[s.size / 2 - 1] + s[s.size / 2])
        }
    }
}
