package com.reneclaus.x3dled.core.colorscan

import kotlin.math.exp
import kotlin.math.ln
import kotlinx.serialization.Serializable

/**
 * A [ColorModel]'s fitted values, as stored in a take's `meta.json` and a tree profile: per color
 * (red, green, blue) the chromaticity mean (x, y) and covariance (xx, xy, yx, yy).
 */
@Serializable
data class ColorModelParams(
    val mu: List<Double>,
    val cov: List<Double>
) {
    fun model(): ColorModel = ColorModel(mu.toDoubleArray(), cov.toDoubleArray())

    companion object {
        val DEFAULT = ColorModelParams(ColorModel.DEFAULT_MU.toList(), ColorModel.DEFAULT_COV.toList())
    }
}

/**
 * Per-color Gaussian on blob chromaticity `(r, g) / (r + g + b)` (DECISIONS.md S4).
 * Symbols: 1 = red, 2 = green, 3 = blue (0 = off is not observable as a blob).
 *
 * The color should come from the blob's unsaturated above-half-level pixels ("halo"): a clipped
 * core reads white whatever the LED color. Defaults were fitted on the 2026-12-09 strip-timing
 * take (Pixel 8a, AWB locked, WS2812 level 110 with green gain 0.55; 0.28% error); a scan fits
 * its own at the start ([ColorCalibration], DECISIONS.md S16).
 */
class ColorModel(
    mu: DoubleArray = DEFAULT_MU,
    cov: DoubleArray = DEFAULT_COV,
    private val outlier: Double = 0.02
) {
    private val mu = mu.copyOf()
    private val inv = DoubleArray(12)
    private val logNorm = DoubleArray(3)

    init {
        require(mu.size == 6 && cov.size == 12)
        for (c in 0 until 3) {
            val a = cov[c * 4]
            val b = cov[c * 4 + 1]
            val d = cov[c * 4 + 3]
            val det = a * d - b * b
            require(det > 0) { "covariance $c not positive definite" }
            inv[c * 4] = d / det
            inv[c * 4 + 1] = -b / det
            inv[c * 4 + 2] = -b / det
            inv[c * 4 + 3] = a / det
            logNorm[c] = -0.5 * ln(det)
        }
    }

    /** Writes log P(R/G/B | color) with an outlier floor into [out] at [offset]. */
    fun logPosterior(r: Float, g: Float, b: Float, out: DoubleArray, offset: Int) {
        val s = (r + g + b).toDouble().coerceAtLeast(1e-9)
        val x = r / s
        val y = g / s
        var best = Double.NEGATIVE_INFINITY
        for (c in 0 until 3) {
            val dx = x - mu[c * 2]
            val dy = y - mu[c * 2 + 1]
            val q = dx * (inv[c * 4] * dx + inv[c * 4 + 1] * dy) + dy * (inv[c * 4 + 2] * dx + inv[c * 4 + 3] * dy)
            val ll = -0.5 * q + logNorm[c]
            out[offset + c] = ll
            if (ll > best) best = ll
        }
        var sum = 0.0
        for (c in 0 until 3) {
            val p = exp(out[offset + c] - best)
            out[offset + c] = p
            sum += p
        }
        for (c in 0 until 3) {
            out[offset + c] = ln((1 - outlier) * out[offset + c] / sum + outlier / 3)
        }
    }

    /** Most likely symbol 1..3. */
    fun classify(r: Float, g: Float, b: Float): Int {
        val tmp = DoubleArray(3)
        logPosterior(r, g, b, tmp, 0)
        var best = 0
        for (c in 1 until 3) if (tmp[c] > tmp[best]) best = c
        return best + 1
    }

    companion object {
        val DEFAULT_MU = doubleArrayOf(0.7086, 0.1493, 0.1714, 0.5121, 0.1004, 0.0967)
        val DEFAULT_COV =
            doubleArrayOf(
                0.003398, -0.001618, -0.001618, 0.000949,
                0.008446, -0.010770, -0.010770, 0.015454,
                0.003009, 0.002684, 0.002684, 0.003381
            )
    }
}
