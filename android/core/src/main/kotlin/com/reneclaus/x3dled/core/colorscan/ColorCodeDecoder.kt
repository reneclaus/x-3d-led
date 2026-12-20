package com.reneclaus.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.ln

/**
 * Streaming decoder of always-on RGB LED codes (reference: `sim/colorscan/decoder.py`).
 *
 * Timing model: step k is shown during `[send_k + L, send_{k+1} + L)` on every LED at once. A blob
 * on sensor row `v` integrates `[t + f * v / H * skew, ... + exposure)`. An observation counts only
 * when that window lies inside one step with [Config.guardMs] to spare on both sides.
 *
 * Per (track, step) the color log-posteriors are averaged; every [Config.window] observed steps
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
        /**
         * Phase 0 measured 23 ms, the 2026-12-10 live scan 31-32 ms; a slower controller, a weak
         * Wi-Fi link or a long string on one data pin can take several times that: 15-119 ms.
         */
        val latencyCandidatesMs: DoubleArray = DoubleArray(27) { 15.0 + 4.0 * it },
        val lockAfterWindows: Int = 300,
        /** The leader must beat the runner-up's summed margin by this factor to lock. */
        val lockLeadFactor: Double = 1.15,
        /**
         * From [lockAfterWindows] on, candidates below this share of the leader's summed margin
         * are dropped even before the lock (tied neighbors can delay it; each candidate costs a
         * decoder state).
         */
        val pruneShare: Double = 0.5,
        /**
         * Before the lock, the leader's identifications are reported only once it has accepted
         * this many windows and leads every candidate more than [trustApartMs] away from it by
         * [lockLeadFactor]. A candidate about one step (33 ms) off decodes each track against
         * the step before or after and now and then accepts a wrong LED by chance; close
         * neighbors of the right latency decode the same steps.
         */
        val trustAfterWindows: Int = 20,
        val trustApartMs: Double = 10.0,
        /** Preferred latency when candidates tie (measured 23 ms at 60 fps, HISTORY.md 6.22). */
        val defaultLatencyMs: Double = 23.0,
        val maxTrackIdleNs: Long = 1_000_000_000L,
        /**
         * A window whose steps are this many times the same color class is not scored: a steady
         * light (sun glints on the tree, 2026-12-10 afternoon) otherwise matches whichever LED's
         * code had the most of that color, with a margin right at [minMargin]. A code shows it
         * in ~1/50,000 windows (two-symbol codes, HISTORY.md 6.31: ~1/230).
         */
        val maxSameClass: Int = 14,
        /**
         * Geometry-gated decoding ([decodeGated], DECISIONS.md S6): steps kept per track, the
         * fewest and most steps scored, the margin over the other candidates and over every
         * other LED, and the most steps whose color may disagree with the winner's code.
         */
        val gateHistory: Int = 24,
        val gateMinSteps: Int = 8,
        val gateMaxSteps: Int = 16,
        val gateMargin: Double = 4.0,
        val gateOutMargin: Double = 1.0,
        val gateMaxMismatchFraction: Double = 0.125,
        /** Tracks not identified yet are kept this long after last seen, for [decodeGated]. */
        val gateRetainNs: Long = 6_000_000_000L,
        /** Keep [trackWindowsScored] (desktop diagnosis; grows with every track). */
        val countTrackWindows: Boolean = false,
        val stepCapacity: Int = 8192
    ) {
        companion object {
            /**
             * The decoder for a take's LED code: 11-step windows for the Golay code (any 11
             * consecutive steps tell its words apart, DECISIONS.md S3), 16 for the random code.
             */
            fun forCode(code: String): Config =
                if (code == ColorCodePattern.CODE_GOLAY) Config(window = 11, maxSameClass = 10) else Config()
        }
    }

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

    /**
     * Per (hypothesis, track) accumulator. The window and history arrays are allocated at the
     * track's first finished step: in sunlight most tracks are glints seen for a frame or two,
     * and thousands of them start every second (HISTORY 6.64).
     */
    private inner class TrackAcc {
        var curStep = -1L
        val curSum = DoubleArray(3)
        var curCount = 0
        var steps = NO_STEPS
        var ev = NO_EV
        var filled = 0
        var lastSeenNs = 0L

        /** Last [Config.gateHistory] finished steps (ring), for [decodeGated]. */
        var hSteps = NO_STEPS
        var hEv = NO_EV
        var hCount = 0

        fun allocate() {
            if (steps.isNotEmpty()) return
            steps = LongArray(config.window)
            ev = DoubleArray(3 * config.window)
            hSteps = LongArray(config.gateHistory)
            hEv = DoubleArray(3 * config.gateHistory)
        }

        /** The unfinished step [decodeGated] would add to the history once the track ends. */
        fun pendingStep(): Boolean =
            curCount > 0 && curStep >= firstStep &&
                (hCount == 0 || hSteps[(hCount - 1) % config.gateHistory] < curStep)

        /** A window of this track was accepted (it is not kept for gating once idle). */
        var identified = false

        /** [hCount] at the last gated attempt (a new attempt needs new steps). */
        var gateTried = 0
    }

    private inner class Hypothesis(val latencyNs: Long) {
        val tracks = HashMap<Int, TrackAcc>()
        var accepted = 0
        var marginSum = 0.0
    }

    private val hyps = ArrayList(config.latencyCandidatesMs.map { Hypothesis((it * 1e6).toLong()) })
    private val score = DoubleArray(ledCount)
    private var frames = 0
    private var lastFrameNs = 0L

    /** Latency of the leading hypothesis (ms). */
    val latencyMs: Double get() = leader().latencyNs / 1e6

    val latencyLocked: Boolean get() = hyps.size == 1

    /** Track accumulators held, over all latency hypotheses (for tests). */
    internal val trackCount: Int get() = hyps.sumOf { it.tracks.size }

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
     * 3 color log-posteriors per blob ([ColorModel.logPosterior]).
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
        val report = trusted(lead)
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
                    if (id != null && h === lead && report) {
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
        lastFrameNs = frameTimeNs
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
        acc.allocate()
        val w = acc.filled
        acc.steps[w] = acc.curStep
        for (c in 0 until 3) acc.ev[3 * w + c] = acc.curSum[c] / acc.curCount
        val hw = acc.hCount % config.gateHistory
        acc.hSteps[hw] = acc.curStep
        for (c in 0 until 3) acc.hEv[3 * hw + c] = acc.ev[3 * w + c]
        acc.hCount++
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
        acc.identified = true
        return Identification(trackId, best, margin, acc.steps[0], acc.steps[config.window - 1])
    }

    /** Gated decodes attempted / accepted ([decodeGated]). */
    var gateAttempts = 0L
        private set
    var gateAccepted = 0L
        private set

    /**
     * Decodes a track against a short list of LEDs that geometry allows at its place
     * (DECISIONS.md S6): the live map knows the camera pose of a keyframe the track is in,
     * where the lit localized LEDs are and roughly where each unlocalized LED must be (within
     * wire reach of its placed strand neighbors). With a handful of candidates instead of every
     * LED, fewer steps tell them apart.
     *
     * The track's last [Config.gateMinSteps]..[Config.gateMaxSteps] steps are scored against every
     * LED, as a window is. Accepted when the best LED overall is a candidate, leads the other
     * candidates by [Config.gateMargin] and every other LED by [Config.gateOutMargin] (a reflection
     * of an LED outside the list, or a light that is no LED, is not pinned on a candidate), and
     * at most [Config.gateMaxMismatchFraction] of the steps' colors disagree with its code.
     * Each attempt needs steps not seen by the previous one.
     */
    fun decodeGated(trackId: Int, candidates: IntArray): Identification? {
        if (candidates.isEmpty() || firstStep < 0) return null
        val acc = leader().tracks[trackId] ?: return null
        // A track that has ended still holds its last step unfinished: add it to the history.
        if (lastFrameNs - acc.lastSeenNs > IDLE_NS && acc.pendingStep()) {
            acc.allocate()
            val hw = acc.hCount % config.gateHistory
            acc.hSteps[hw] = acc.curStep
            for (c in 0 until 3) acc.hEv[3 * hw + c] = acc.curSum[c] / acc.curCount
            acc.hCount++
            acc.curCount = 0
        }
        if (acc.hCount <= acc.gateTried) return null
        val n = minOf(acc.hCount, config.gateHistory, config.gateMaxSteps)
        if (n < config.gateMinSteps) return null
        val idx = IntArray(n) { (acc.hCount - n + it) % config.gateHistory }
        if (acc.hSteps[idx[0]] < firstStep) return null
        acc.gateTried = acc.hCount
        gateAttempts++
        // a steady light, as for windows (same fraction of the steps)
        val cls = IntArray(n) { k ->
            val o = 3 * idx[k]
            val e0 = acc.hEv[o]
            val e1 = acc.hEv[o + 1]
            val e2 = acc.hEv[o + 2]
            if (e0 >= e1 && e0 >= e2) 0 else if (e1 >= e2) 1 else 2
        }
        val same = (0 until 3).maxOf { c -> cls.count { it == c } }
        if (same >= kotlin.math.ceil(n * config.maxSameClass.toDouble() / config.window)) return null
        score.fill(0.0)
        for (k in 0 until n) {
            val sym = symbols[(acc.hSteps[idx[k]] % cap).toInt()]
            val o = 3 * idx[k]
            val e0 = acc.hEv[o]
            val e1 = acc.hEv[o + 1]
            val e2 = acc.hEv[o + 2]
            for (led in 0 until ledCount) {
                score[led] += when (sym[led].toInt()) {
                    1 -> e0
                    2 -> e1
                    3 -> e2
                    else -> config.logEpsOff
                }
            }
        }
        var best = 0
        for (led in 1 until ledCount) if (score[led] > score[best]) best = led
        if (best !in candidates) return null
        var secondIn = Double.NEGATIVE_INFINITY
        var bestOut = Double.NEGATIVE_INFINITY
        val isCand = candidates.toHashSet()
        for (led in 0 until ledCount) {
            if (led == best) continue
            if (led in isCand) secondIn = maxOf(secondIn, score[led]) else bestOut = maxOf(bestOut, score[led])
        }
        val margin = score[best] - secondIn
        if (margin < config.gateMargin || score[best] - bestOut < config.gateOutMargin) return null
        var mismatch = 0
        for (k in 0 until n) if (symbols[(acc.hSteps[idx[k]] % cap).toInt()][best].toInt() - 1 != cls[k]) mismatch++
        if (mismatch > config.gateMaxMismatchFraction * n) return null
        gateAccepted++
        acc.identified = true
        return Identification(trackId, best, minOf(margin, score[best] - bestOut), acc.hSteps[idx[0]], acc.hSteps[idx[n - 1]])
    }

    /** True when the window's steps are nearly all one color class (a steady light, not a code). */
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
        for (h in hyps) {
            // An ended track is kept for gating only if it has enough steps to be gated (ids are
            // never reused, so it gains none): most tracks in sunlight are short-lived glints.
            h.tracks.values.removeIf {
                val idle = nowNs - it.lastSeenNs
                idle > config.maxTrackIdleNs && (
                    it.identified || idle > config.gateRetainNs ||
                        it.hCount + (if (it.pendingStep()) 1 else 0) < config.gateMinSteps
                    )
            }
        }
    }

    /** Largest summed margin; within 1% of it, the candidate nearest the default latency. */
    private fun leader(): Hypothesis {
        val top = hyps.maxOf { it.marginSum }
        val def = config.defaultLatencyMs * 1e6
        return hyps.filter { it.marginSum >= 0.99 * top }.minBy { abs(it.latencyNs - def) }
    }

    /** Whether [lead]'s identifications can be reported ([Config.trustAfterWindows]). */
    private fun trusted(lead: Hypothesis): Boolean {
        if (hyps.size == 1) return true
        if (lead.accepted < config.trustAfterWindows) return false
        val apart = (config.trustApartMs * 1e6).toLong()
        val rival = hyps.filter { abs(it.latencyNs - lead.latencyNs) > apart }.maxOfOrNull { it.marginSum } ?: return true
        return lead.marginSum >= config.lockLeadFactor * rival
    }

    private fun maybeLock() {
        if (hyps.size < 2 || hyps.sumOf { it.accepted } < config.lockAfterWindows) return
        val top = hyps.maxOf { it.marginSum }
        hyps.removeAll { it.marginSum < config.pruneShare * top }
        if (hyps.size < 2) return
        val sorted = hyps.sortedByDescending { it.marginSum }
        if (sorted[0].marginSum < config.lockLeadFactor * sorted[1].marginSum) return
        val l = sorted[0]
        hyps.clear()
        hyps.add(l)
    }

    private companion object {
        /** A track unseen this long has ended (its unfinished step can be used). */
        const val IDLE_NS = 100_000_000L

        val NO_STEPS = LongArray(0)
        val NO_EV = DoubleArray(0)
    }
}
