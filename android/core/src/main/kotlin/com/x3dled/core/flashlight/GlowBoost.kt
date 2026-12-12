package com.x3dled.core.flashlight

/**
 * Raises the flashlight's glow while the camera cannot find the tree (a dim glow in a bright room,
 * or close up, is too faint for it), and takes it away soon after a fix: a bright glow drowns the
 * beam. Before the first fix it rises after [firstDelaySec] up to 1; once the tree has been found
 * it waits [lostDelaySec] and rises, more slowly, only to [lostMax].
 *
 * [update] is fed once per processed camera frame, which comes as seldom as once a second while
 * the tracker searches; [levelAt] carries the ramp on between frames, so the glow (read every LED
 * frame, see FlashlightAnimation.findBoost) changes smoothly instead of in steps. Thread-safe.
 */
class GlowBoost(
    private val firstDelaySec: Double = 1.0,
    private val lostDelaySec: Double = 3.0,
    private val lostMax: Double = 0.5,
    /** Per second while rising (before the first fix, and after a loss), and while falling after a fix. */
    private val firstRiseRate: Double = 0.4,
    private val lostRiseRate: Double = 0.15,
    private val fallRate: Double = 1.0
) {
    private var raw = 0.0
    private var lastFixNs = Long.MIN_VALUE
    private var lastNs = Long.MIN_VALUE
    private var fixed = false
    private var found = false

    /** The level as of the last [update], 0..1. */
    val level: Double
        @Synchronized get() = raw

    /** @param fixed whether this frame placed the phone. */
    @Synchronized
    fun update(timeNs: Long, fixed: Boolean): Double {
        if (lastFixNs == Long.MIN_VALUE) lastFixNs = timeNs
        raw = rawAt(timeNs)
        lastNs = timeNs
        this.fixed = fixed
        if (fixed) {
            found = true
            lastFixNs = timeNs
        }
        return raw
    }

    /** The level at [timeNs] (System.nanoTime, at or after the last [update]), 0..1. */
    @Synchronized
    fun levelAt(timeNs: Long): Double = rawAt(timeNs)

    @Synchronized
    fun reset() {
        raw = 0.0
        lastFixNs = Long.MIN_VALUE
        lastNs = Long.MIN_VALUE
        fixed = false
        found = false
    }

    /** The ramp at [t], following the last update: falling after a fix, else rising once the delay is past. */
    private fun rawAt(t: Long): Double {
        if (lastNs == Long.MIN_VALUE || t <= lastNs) return raw
        if (fixed) return maxOf(0.0, raw - fallRate * (t - lastNs) / 1e9)
        val delay = if (found) lostDelaySec else firstDelaySec
        val from = maxOf(lastNs, lastFixNs + (delay * 1e9).toLong())
        val cap = if (found) lostMax else 1.0
        if (t <= from || raw >= cap) return raw
        val rate = if (found) lostRiseRate else firstRiseRate
        return minOf(cap, raw + rate * (t - from) / 1e9)
    }
}
