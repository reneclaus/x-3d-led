package com.x3dled.core.flashlight

/**
 * Raises the flashlight's glow while the camera cannot find the tree (a dim glow in a bright
 * room is invisible to it) and lets it back down once found, but only part of the way: the
 * level that found the tree is what keeps finding it, so the glow settles at
 * [keepShare] of it instead of falling until the tree is lost again.
 *
 * Fed once per processed camera frame; [level] is 0..1 (see FlashlightAnimation.findBoost).
 */
class GlowBoost(
    /** Without a fix for this long the glow starts rising. */
    private val riseDelaySec: Double = 0.7,
    /** Per second while rising, and while falling. */
    private val riseRate: Double = 0.5,
    private val fallRate: Double = 0.1,
    private val keepShare: Double = 0.5
) {
    var level = 0.0
        private set
    private var floor = 0.0
    private var lastNs = Long.MIN_VALUE
    private var lastFixNs = Long.MIN_VALUE
    private var lost = true

    /** @param fixed whether this frame placed the phone. */
    fun update(timeNs: Long, fixed: Boolean): Double {
        val dt = if (lastNs == Long.MIN_VALUE) 0.0 else ((timeNs - lastNs) / 1e9).coerceIn(0.0, 1.0)
        lastNs = timeNs
        if (lastFixNs == Long.MIN_VALUE) lastFixNs = timeNs - (riseDelaySec * 1e9).toLong()
        if (fixed) {
            if (lost) floor = level * keepShare
            lost = false
            lastFixNs = timeNs
            level = maxOf(floor, level - fallRate * dt)
        } else if ((timeNs - lastFixNs) / 1e9 >= riseDelaySec) {
            lost = true
            level = minOf(1.0, level + riseRate * dt)
        }
        return level
    }

    fun reset() {
        level = 0.0
        floor = 0.0
        lastNs = Long.MIN_VALUE
        lastFixNs = Long.MIN_VALUE
        lost = true
    }
}
