package com.x3dled.core.phonetrack

import com.x3dled.core.model.LedCloud

/**
 * The phone tracker's per-frame logic, the same on the phone, in replays and in the simulator:
 *
 * 1. What the tree showed while the frame was exposed ([LitInfo], with the [LatencyEstimator]'s
 *    latency).
 * 2. A finished search is adopted if tracking is lost ([SearchRunner], [IdentityTracker.adopt]).
 * 3. The frame is tracked ([IdentityTracker.track]) with the [ColourGate]; a fix teaches the gate
 *    and the latency estimator.
 * 4. While lost, the frame is handed to the search if it is free (it runs on its own thread on
 *    the phone, so tracking never waits for it).
 *
 * [onFrame] says what happened; a fix (tracked or adopted) is what moves the beam ([PoseFilter]).
 *
 * The whole algorithm, with its parameters: docs/ALGORITHM_PHONE_TRACKER.md.
 */
class TrackingEngine(
    cloud: LedCloud,
    sensorOrientation: Int,
    private val search: SearchRunner,
    trackerConfig: IdentityTracker.Config = IdentityTracker.Config(),
    private val useColour: Boolean = true
) {
    enum class Mode { TRACKED, ADOPTED, HELD, LOST, SEARCHING }

    class Output(
        val mode: Mode,
        val track: IdentityTracker.Result?,
        val adopted: SearchResult?,
        /** The fix this frame produced (tracked, else adopted), for the beam. */
        val eye: DoubleArray?,
        val corr: DoubleArray?,
        /** This frame's own work (not a search it started). */
        val ms: Double,
        val submitted: Boolean
    ) {
        val fixed: Boolean get() = eye != null
    }

    val tracker = IdentityTracker(cloud, sensorOrientation, trackerConfig)
    val gate = ColourGate()
    val latency = LatencyEstimator()

    /**
     * How far ahead the beam should aim: the tree shows a frame [latency] after it is sent, and
     * the sensor reading is a little old ([LEAD_EXTRA_SEC]).
     */
    val leadSec: Double get() = latency.latencyNs / 1e9 + LEAD_EXTRA_SEC
    private val ledCount = cloud.ledCount

    fun onFrame(f: SpotFrame, shown: ShownFrames?): Output {
        val t0 = System.nanoTime()
        val lit = shown?.let { LitInfo.of(it, f, ledCount, latency.latencyNs) }
        var adopted: SearchResult? = null
        search.poll(f.timeNs)?.let { r ->
            val p = r.pose
            if (p != null && tracker.lost) {
                tracker.adopt(p, r.frame.rot, r.frame.timeNs)
                adopted = r
            }
        }
        var tr: IdentityTracker.Result? = null
        if (tracker.hasPose) {
            tr = tracker.track(f, lit, if (useColour) gate else null)
            if (tr.accepted) learn(f, lit, tr, shown)
        }
        val ms = (System.nanoTime() - t0) / 1e6
        var submitted = false
        if (tracker.lost && !search.busy && f.n >= 12) {
            submitted = search.submit(f, lit?.level, searchOrder(f, lit))
        }
        val a = adopted
        val mode =
            when {
                tr?.accepted == true -> Mode.TRACKED
                a != null -> Mode.ADOPTED
                tracker.hasPose && !tracker.lost -> Mode.HELD
                tracker.hasPose -> Mode.LOST
                else -> Mode.SEARCHING
            }
        val eye = if (tr?.accepted == true) tr.eye else a?.pose?.centre()
        val corr = if (tr?.accepted == true) tr.corr else if (a != null) tracker.corr else null
        return Output(mode, tr, a, eye, corr, ms, submitted)
    }

    private fun learn(f: SpotFrame, lit: LitInfo?, tr: IdentityTracker.Result, shown: ShownFrames?) {
        if (lit != null) {
            for (k in tr.spots.indices) {
                val led = tr.leds[k]
                if (lit.ambiguous[led]) continue
                val i = tr.spots[k]
                val o = 3 * led
                gate.learn(
                    lit.rgb[o].toInt() and 0xFF, lit.rgb[o + 1].toInt() and 0xFF, lit.rgb[o + 2].toInt() and 0xFF,
                    f.r[i], f.g[i], f.b[i], f.peak[i]
                )
            }
            gate.refit()
        }
        if (shown != null) {
            val n = tr.spots.size
            val times = LongArray(n) { k ->
                val row = f.py[tr.spots[k]] / f.height.coerceAtLeast(1) - 0.5
                f.timeNs + (row * f.rollingSkewNs).toLong()
            }
            latency.learn(shown, ledCount, tr.leds, FloatArray(n) { f.peak[tr.spots[it]] }, times, n)
        }
    }

    /**
     * Spots in the order the search should use them: strongest first, but when the beam is on and
     * the colour gate knows the camera's colours, spots of the beam's colour first (the search's
     * Hough vote pairs its strongest spots with the brightest LEDs).
     */
    private fun searchOrder(f: SpotFrame, lit: LitInfo?): IntArray {
        val all = IntArray(f.n) { it }
        if (!useColour || lit == null || !gate.active) return all
        val lv = lit.level
        val top = lv.maxOrNull() ?: return all
        val bright = lv.indices.filter { lv[it] >= top / 2 && lv[it] >= 30 && !lit.ambiguous[it] }
        if (bright.size < 15 || bright.size > 0.8 * lv.count { it >= 6 }) return all
        val ref = bright[bright.size / 2] * 3
        val sr = lit.rgb[ref].toInt() and 0xFF
        val sg = lit.rgb[ref + 1].toInt() and 0xFF
        val sb = lit.rgb[ref + 2].toInt() and 0xFF
        val (first, rest) = all.partition { f.peak[it] >= 245f || gate.compatible(sr, sg, sb, f.r[it], f.g[it], f.b[it], f.peak[it]) }
        return (first + rest).toIntArray()
    }

    /**
     * Pins the phone at [eye] with the sensor frame turned [yawRad] about the vertical from the
     * tree's (a lock), for the sensor reading [rot] at [timeNs]; tracking continues from there.
     * Returns the correction ([IdentityTracker.corr]) for the beam.
     */
    fun pin(eye: DoubleArray, yawRad: Double, rot: DoubleArray, timeNs: Long): DoubleArray {
        val c = kotlin.math.cos(yawRad)
        val s = kotlin.math.sin(yawRad)
        val corr = doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0)
        tracker.adopt(eye, corr, rot, timeNs)
        return corr
    }

    fun close() = search.close()

    companion object {
        /** Beyond the tree's latency: the sensor reading's age and the render's wait. */
        const val LEAD_EXTRA_SEC = 0.015
    }
}
