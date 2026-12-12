package com.x3dled.core.flashlight

/**
 * Raises the flashlight's glow while the camera cannot find the tree (a dim glow in a bright room,
 * or close up, is too faint for it), and takes it away within half a second of a fix: a bright
 * glow drowns the beam. Before the first fix it rises after [firstDelaySec] up to 1; once the
 * tree has been found it waits [lostDelaySec] (the beam is wrong by then anyway) and rises only
 * to [lostMax].
 *
 * Fed once per processed camera frame; [level] is 0..1 (see FlashlightAnimation.findBoost).
 */
class GlowBoost(
    private val firstDelaySec: Double = 1.0,
    private val lostDelaySec: Double = 2.5,
    private val lostMax: Double = 0.5,
    /** Per second while rising, and while falling after a fix. */
    private val riseRate: Double = 0.4,
    private val fallRate: Double = 2.0
) {
    var level = 0.0
        private set
    private var lastFixNs = Long.MIN_VALUE
    private var lastNs = Long.MIN_VALUE
    private var found = false

    /** @param fixed whether this frame placed the phone. */
    fun update(timeNs: Long, fixed: Boolean): Double {
        if (lastFixNs == Long.MIN_VALUE) lastFixNs = timeNs
        val dt = if (lastNs == Long.MIN_VALUE) 0.0 else ((timeNs - lastNs) / 1e9).coerceIn(0.0, 1.0)
        lastNs = timeNs
        if (fixed) {
            found = true
            lastFixNs = timeNs
            level = maxOf(0.0, level - fallRate * dt)
            return level
        }
        val delay = if (found) lostDelaySec else firstDelaySec
        val max = if (found) lostMax else 1.0
        if ((timeNs - lastFixNs) / 1e9 >= delay) level = minOf(max, level + riseRate * dt)
        return level
    }

    fun reset() {
        level = 0.0
        lastFixNs = Long.MIN_VALUE
        lastNs = Long.MIN_VALUE
        found = false
    }
}
