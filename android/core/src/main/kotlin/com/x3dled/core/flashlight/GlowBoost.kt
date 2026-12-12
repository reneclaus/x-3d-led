package com.x3dled.core.flashlight

/**
 * Raises the flashlight's glow while the camera looks for the tree the first time (a dim glow in
 * a bright room is invisible to it), and takes it away for good once the tree is found: a bright
 * glow drowns the beam, and once found the phone keeps track mostly from the beam's own LEDs.
 *
 * Fed once per processed camera frame; [level] is 0..1 (see FlashlightAnimation.findBoost).
 */
class GlowBoost(
    /** Without a first fix for this long the glow starts rising. */
    private val riseDelaySec: Double = 1.0,
    /** Per second while rising, and while falling after the first fix. */
    private val riseRate: Double = 0.4,
    private val fallRate: Double = 2.0
) {
    var level = 0.0
        private set
    private var startNs = Long.MIN_VALUE
    private var lastNs = Long.MIN_VALUE
    private var found = false

    /** @param fixed whether this frame placed the phone. */
    fun update(timeNs: Long, fixed: Boolean): Double {
        if (startNs == Long.MIN_VALUE) startNs = timeNs
        val dt = if (lastNs == Long.MIN_VALUE) 0.0 else ((timeNs - lastNs) / 1e9).coerceIn(0.0, 1.0)
        lastNs = timeNs
        if (fixed) found = true
        level =
            when {
                found -> maxOf(0.0, level - fallRate * dt)
                (timeNs - startNs) / 1e9 >= riseDelaySec -> minOf(1.0, level + riseRate * dt)
                else -> level
            }
        return level
    }

    fun reset() {
        level = 0.0
        startNs = Long.MIN_VALUE
        lastNs = Long.MIN_VALUE
        found = false
    }
}
