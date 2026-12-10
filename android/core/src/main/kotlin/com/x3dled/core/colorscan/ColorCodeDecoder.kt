package com.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.ln

/**
 * Streaming decoder of always-on RGB LED codes (reference: `sim/colorscan/decoder.py`).
 *
 * Timing model: step k is shown during `[send_k + L, send_{k+1} + L)` on every LED at once. A blob
 * on sensor row `v` integrates `[t + f * v / H * skew, ... + exposure)`. An observation counts only
 * when that window lies inside one step with [Config.guardMs] to spare on both sides.
 *
 * Per (track, step) the colour log-posteriors are averaged; every [Config.window] observed steps
 * of a track are scored against each LED's sent symbols (an LED sent 'off' scores
 * [Config.logEpsOff]) and the best LED is reported when it leads the runner-up by
 * [Config.minMargin] nats.
 *
 * The display latency L is calibrated on the fly: a decoder state runs per candidate latency,
 * the one with the largest summed margin of accepted windows leads (a wrong latency still accepts
 * many windows, but with smaller margins) (only its identifications are reported) and the
 * others are dropped once [Config.lockAfterWindows] windows have been accepted in total and the
 * leader is clearly ahead. If frames and steps stay phase-locked, several latencies map every
 * observation to the same step; they then stay tied, which is harmless, and the default wins.
 */
class ColorCodeDecoder(private val ledCount: Int, private val config: Config = Config()) {
    data class Config(
        val window: Int = 16,
        val minMargin: Double = 10.0,
        val guardMs: Double = 3.0,
        val rowSkewFraction: Double = 0.6,
        val frameHeight: Int = 1080,
        val logEpsOff: Double = ln(0.003),
        /** Phase 0 measured 23 ms, the 2026-12-10 live scan 31-32 ms: keep the grid wide. */
        val latencyCandidatesMs: DoubleArray = doubleArrayOf(15.0, 19.0, 23.0, 27.0, 31.0, 35.0, 39.0, 43.0),
        val lockAfterWindows: Int = 300,
        /** The leader must beat the runner-up's summed margin by this factor to lock. */
        val lockLeadFactor: Double = 1.15,
        /** Preferred latency when candidates tie (measured 23 ms at 60 fps, DECISIONS.md 6.22). */
        val defaultLatencyMs: Double = 23.0,
        val maxTrackIdleNs: Long = 1_000_000_000L,
        /**
         * A window whose steps are this many times the same colour class is not scored: a steady
         * light (sun glints on the tree, 2026-12-10 afternoon) otherwise matches whichever LED's
         * code had the most of that colour, with a margin right at [minMargin]. A code shows it
         * in ~1/50,000 windows (two-symbol codes, 6.31: ~1/230).
         */
        val maxSameClass: Int = 14,
        /** Keep [trackWindowsScored] (desktop diagnosis; grows with every track). */
        val countTrackWindows: Boolean = false,
        val stepCapacity: Int = 8192
    )

    data class Identification(
        val trackId: Int,
        val led: Int,
        val margin: Double,
        val firstStep: Long,
        val lastStep: Long
    )

    // ---- sent schedule (ring buffer of consecutive steps)
    private val cap = config.stepCapacity
    private val sendNs = LongArray(cap)
    private val symbols = Array(cap) { ByteArray(ledCount) }
    private var firstStep = -1L
    private var lastStep = -1L

    private inner class TrackAcc {
        var curStep = -1L
        val curSum = DoubleArray(3)
        var curCount = 0
        val steps = LongArray(config.window)
        val ev = DoubleArray(3 * config.window)
        var filled = 0
        var lastSeenNs = 0L
    }

    private inner class Hypothesis(val latencyNs: Long) {
        val tracks = HashMap<Int, TrackAcc>()
        var accepted = 0
        var marginSum = 0.0
    }

    private val hyps = ArrayList(config.latencyCandidatesMs.map { Hypothesis((it * 1e6).toLong()) })
    private val score = DoubleArray(ledCount)
    private var frames = 0

    /** Latency of the leading hypothesis (ms). */
    val latencyMs: Double get() = leader().latencyNs / 1e6

    val latencyLocked: Boolean get() = hyps.size == 1

    /** Per remaining latency candidate: (latency ms, accepted windows, summed margin). */
    fun latencyStats(): List<Triple<Double, Int, Double>> =
        hyps.map { Triple(it.latencyNs / 1e6, it.accepted, it.marginSum) }

    /** Windows scored / accepted by the leading hypothesis (for statistics). */
    var windowsScored = 0L
        private set
    var windowsAccepted = 0L
        private set

    /** Windows of the leading hypothesis skipped as a steady light ([Config.maxSameClass]). */
    var windowsSteady = 0L
        private set

    /** Windows scored per track by the leading hypothesis (only with [Config.countTrackWindows]). */
    val trackWindowsScored = HashMap<Int, Int>()

    /** Steps must be reported in order (consecutive step numbers) as they are sent. */
    fun onStepSent(step: Long, sendTimeNs: Long, stepSymbols: ByteArray) {
        require(stepSymbols.size >= ledCount)
        if (firstStep < 0) firstStep = step
        require(lastStep < 0 || step == lastStep + 1) { "steps must be consecutive" }
        lastStep = step
        if (lastStep - firstStep >= cap) firstStep = lastStep - cap + 1
        val slot = (step % cap).toInt()
        sendNs[slot] = sendTimeNs
        stepSymbols.copyInto(symbols[slot], 0, 0, ledCount)
    }

    /**
     * One processed frame: [rows] are sensor rows (v), [trackIds] from [BlobTracker], [logp] the
     * 3 colour log-posteriors per blob ([ColorModel.logPosterior]).
     */
    fun onFrame(
        frameTimeNs: Long,
        exposureNs: Long,
        rollingSkewNs: Long,
        n: Int,
        rows: FloatArray,
        trackIds: IntArray,
        logp: DoubleArray
    ): List<Identification> {
        val out = ArrayList<Identification>()
        if (firstStep < 0) return out
        val lead = leader()
        val guard = (config.guardMs * 1e6).toLong()
        for (h in hyps) {
            for (i in 0 until n) {
                val a = frameTimeNs +
                    (config.rowSkewFraction * rows[i] / config.frameHeight * rollingSkewNs).toLong()
                val k = stepFor(a, a + exposureNs, h.latencyNs, guard)
                if (k < 0) continue
                val acc = h.tracks.getOrPut(trackIds[i]) { TrackAcc() }
                acc.lastSeenNs = frameTimeNs
                if (k != acc.curStep) {
                    if (k < acc.curStep) continue
                    val id = finishStep(h, trackIds[i], acc)
                    if (id != null && h === lead) {
                        out.add(id)
                        windowsAccepted++
                    }
                    acc.curStep = k
                    acc.curSum.fill(0.0)
                    acc.curCount = 0
                }
                acc.curSum[0] += logp[3 * i]
                acc.curSum[1] += logp[3 * i + 1]
                acc.curSum[2] += logp[3 * i + 2]
                acc.curCount++
            }
        }
        if (++frames % 30 == 0) expire(frameTimeNs)
        maybeLock()
        return out
    }

    /** Step whose display contains [a, b] with guard, or -1. */
    private fun stepFor(a: Long, b: Long, lat: Long, guard: Long): Long {
        // largest k with send_k + lat <= a - guard
        var lo = firstStep
        var hi = lastStep
        if (sendNs[(lo % cap).toInt()] + lat > a - guard) return -1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (sendNs[(mid % cap).toInt()] + lat <= a - guard) lo = mid else hi = mid - 1
        }
        val k = lo
        if (k < lastStep && sendNs[((k + 1) % cap).toInt()] + lat <= b + guard) return -1
        return k
    }

    private fun finishStep(h: Hypothesis, trackId: Int, acc: TrackAcc): Identification? {
        if (acc.curStep < 0 || acc.curCount == 0 || acc.curStep < firstStep) return null
        val w = acc.filled
        acc.steps[w] = acc.curStep
        for (c in 0 until 3) acc.ev[3 * w + c] = acc.curSum[c] / acc.curCount
        acc.filled++
        if (acc.filled < config.window) return null
        acc.filled = 0
        if (h === leader()) {
            windowsScored++
            if (config.countTrackWindows) trackWindowsScored.merge(trackId, 1, Int::plus)
        }
        if (steady(acc)) {
            if (h === leader()) windowsSteady++
            return null
        }
        // a window older than the retained schedule cannot be scored
        if (acc.steps[0] < firstStep) return null
        score.fill(0.0)
        for (s in 0 until config.window) {
            val sym = symbols[(acc.steps[s] % cap).toInt()]
            val e0 = acc.ev[3 * s]
            val e1 = acc.ev[3 * s + 1]
            val e2 = acc.ev[3 * s + 2]
            for (led in 0 until ledCount) {
                score[led] += when (sym[led].toInt()) {
                    1 -> e0
                    2 -> e1
                    3 -> e2
                    else -> config.logEpsOff
                }
            }
        }
        var best = -1
        var second = -1
        for (led in 0 until ledCount) {
            if (best < 0 || score[led] > score[best]) {
                second = best
                best = led
            } else if (second < 0 || score[led] > score[second]) {
                second = led
            }
        }
        val margin = if (second >= 0) score[best] - score[second] else Double.POSITIVE_INFINITY
        if (margin < config.minMargin) return null
        h.accepted++
        h.marginSum += margin
        return Identification(trackId, best, margin, acc.steps[0], acc.steps[config.window - 1])
    }

    /** True when the window's steps are nearly all one colour class (a steady light, not a code). */
    private fun steady(acc: TrackAcc): Boolean {
        val n = IntArray(3)
        for (s in 0 until config.window) {
            val e0 = acc.ev[3 * s]
            val e1 = acc.ev[3 * s + 1]
            val e2 = acc.ev[3 * s + 2]
            n[if (e0 >= e1 && e0 >= e2) 0 else if (e1 >= e2) 1 else 2]++
        }
        return maxOf(n[0], n[1], n[2]) >= config.maxSameClass
    }

    private fun expire(nowNs: Long) {
        for (h in hyps) h.tracks.values.removeIf { nowNs - it.lastSeenNs > config.maxTrackIdleNs }
    }

    /** Largest summed margin; within 1% of it, the candidate nearest the default latency. */
    private fun leader(): Hypothesis {
        val top = hyps.maxOf { it.marginSum }
        val def = config.defaultLatencyMs * 1e6
        return hyps.filter { it.marginSum >= 0.99 * top }.minBy { abs(it.latencyNs - def) }
    }

    private fun maybeLock() {
        if (hyps.size < 2 || hyps.sumOf { it.accepted } < config.lockAfterWindows) return
        val sorted = hyps.sortedByDescending { it.marginSum }
        if (sorted[0].marginSum < config.lockLeadFactor * sorted[1].marginSum) return
        val l = sorted[0]
        hyps.clear()
        hyps.add(l)
    }
}
