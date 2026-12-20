package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * How long the tree takes to show a frame after it is sent, measured from identified spots:
 * when an LED's sent brightness changes (the beam moving over the tree), its spot's brightness
 * follows that long later. Each identified LED's change in spot peak between two observations
 * is correlated with the change in what it was sent, at each candidate latency; the candidate
 * with the best correlation over all observations wins once enough changes were seen. Until
 * then [latencyNs] is the default (the scan measured 23-35 ms through WLED).
 *
 * Changes over time, not brightness across LEDs, are compared: across LEDs a spot's brightness
 * depends on its distance and saturates near the beam's center, and while the beam moves
 * slowly the LEDs lit now were also lit a long time ago, which made a cross-LED correlation
 * favor long latencies.
 */
class LatencyEstimator(
    private val defaultNs: Long = 35_000_000L,
    private val stepNs: Long = 5_000_000L,
    private val maxNs: Long = 150_000_000L,
    private val every: Int = 3,
    /** Changes (sent brightness changed at least [MIN_CHANGE] at some candidate) needed. */
    private val minChanges: Int = 200
) {
    private val bins = (maxNs / stepNs).toInt() + 1
    private val sab = DoubleArray(bins)
    private val saa = DoubleArray(bins)
    private var sbb = 0.0
    private var changes = 0
    private var calls = 0
    private var lastNs = LongArray(0)
    private var lastPeak = FloatArray(0)
    private var dp = DoubleArray(0)
    private var stillDp = DoubleArray(64)
    private var dl = Array(0) { DoubleArray(0) }

    var latencyNs: Long = defaultNs
        private set

    /** Observations whose LED's sent brightness changed. */
    val informativeChanges: Int get() = changes

    /**
     * Learns from one frame's matches: spot peaks [peak] (0..255), the matched LEDs [leds], and
     * each spot's exposure time [spotTimeNs] (rolling shutter), against [shown].
     */
    fun learn(shown: ShownFrames, ledCount: Int, leds: IntArray, peak: FloatArray, spotTimeNs: LongArray, n: Int) {
        if (lastNs.size < ledCount) {
            lastNs = LongArray(ledCount)
            lastPeak = FloatArray(ledCount)
        }
        // Every frame's observations are kept, so each change spans one frame (sharp in
        // latency), but only every few frames are learned from.
        if (calls++ % every != 0) {
            for (i in 0 until n) {
                val led = leds[i]
                if (led !in 0 until ledCount) continue
                lastNs[led] = spotTimeNs[i]
                lastPeak[led] = peak[i]
            }
            return
        }
        // Forget slowly (half-life about 10 s at 20 learning frames a second): the latency can drift.
        for (k in 0 until bins) {
            sab[k] *= FORGET
            saa[k] *= FORGET
        }
        sbb *= FORGET
        // Each LED's change (logs: gain and distance multiply) between this and its last
        // observation, for the spot and for what it was sent at each candidate latency.
        var m = 0
        if (dp.size < n) {
            dp = DoubleArray(n)
            dl = Array(bins) { DoubleArray(n) }
        }
        var still = 0
        var changed = 0
        for (i in 0 until n) {
            val led = leds[i]
            if (led !in 0 until ledCount) continue
            val t = spotTimeNs[i]
            val p = peak[i]
            val t0 = lastNs[led]
            val p0 = lastPeak[led]
            lastNs[led] = t
            lastPeak[led] = p
            // Saturated peaks no longer follow the LED; old observations span pose changes.
            if (t0 == 0L || t - t0 > MAX_GAP_NS || t <= t0 || p >= SATURATED || p0 >= SATURATED) continue
            var big = 0
            var small = Int.MAX_VALUE
            var ok = true
            for (k in 0 until bins) {
                val a = shown.levelAt(t - k * stepNs, led)
                val b = shown.levelAt(t0 - k * stepNs, led)
                if (a < 0 || b < 0) {
                    ok = false
                    break
                }
                val d = abs(a - b)
                big = maxOf(big, d)
                small = minOf(small, d)
                dl[k][m] = ln(a + LEVEL_OFFSET) - ln(b + LEVEL_OFFSET)
            }
            if (!ok) continue
            val dpi = ln(p + PEAK_OFFSET) - ln(p0 + PEAK_OFFSET)
            if (big <= STILL) {
                // Sent the same throughout: how the spot changed is what all spots share (the
                // exposure, the phone moving).
                if (still == stillDp.size) stillDp = stillDp.copyOf(still * 2 + 16)
                stillDp[still++] = dpi
                continue
            }
            // Changed at some candidate latencies and not at others: tells them apart.
            if (big < MIN_CHANGE || small > STILL) continue
            dp[m] = dpi
            m++
            changed++
        }
        if (m == 0 || still < MIN_STILL) return
        java.util.Arrays.sort(stillDp, 0, still)
        val common = stillDp[still / 2]
        for (j in 0 until m) dp[j] -= common
        for (k in 0 until bins) {
            val d = dl[k]
            var ab = 0.0
            var aa = 0.0
            for (j in 0 until m) {
                ab += dp[j] * d[j]
                aa += d[j] * d[j]
            }
            sab[k] += ab
            saa[k] += aa
        }
        for (j in 0 until m) sbb += dp[j] * dp[j]
        changes += changed
        if (changes < minChanges) return
        val corr = DoubleArray(bins) { k -> if (saa[k] > 0 && sbb > 0) sab[k] / sqrt(saa[k] * sbb) else 0.0 }
        var best = 0
        for (k in 1 until bins) if (corr[k] > corr[best]) best = k
        if (corr[best] < MIN_CORR) return
        // A weak prior: the default holds unless something clearly fits better.
        val home = (defaultNs / stepNs).toInt().coerceIn(0, bins - 1)
        if (corr[best] < corr[home] + PRIOR_MARGIN) {
            latencyNs = defaultNs
            return
        }
        var off = 0.0
        if (best in 1 until bins - 1) {
            val a = corr[best - 1]
            val b = corr[best]
            val c = corr[best + 1]
            val d = a - 2 * b + c
            if (d < 0) off = (0.5 * (a - c) / d).coerceIn(-0.5, 0.5)
        }
        latencyNs = ((best + off) * stepNs).toLong().coerceIn(MIN_NS, maxNs - 2 * stepNs)
    }

    /** The correlation at each candidate latency (debugging). */
    fun curve(): String = (0 until bins).joinToString(" ") { k ->
        "%d:%.2f".format(k * stepNs / 1_000_000, if (saa[k] > 0 && sbb > 0) sab[k] / sqrt(saa[k] * sbb) else 0.0)
    } + " (changes $changes)"

    private companion object {
        /** An LED's sent brightness (brightest channel) must change this much to take part. */
        const val MIN_CHANGE = 30
        const val MIN_NS = 5_000_000L
        const val MAX_GAP_NS = 60_000_000L
        const val SATURATED = 245f
        const val MIN_CORR = 0.2
        const val PRIOR_MARGIN = 0.04
        /** Sent brightness changes up to this much count as unchanged. */
        const val STILL = 8
        const val MIN_STILL = 8
        const val LEVEL_OFFSET = 8.0
        const val PEAK_OFFSET = 4.0

        const val FORGET = 0.9965
    }
}
