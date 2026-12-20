package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus
import kotlin.math.hypot

/** Extent of the located LEDs of a tree (meters, z up, trunk on x = y = 0) and its radius by height. */
internal class TreeBounds(cloud: LedCloud) {
    val zMax: Double
    val rMax: Double
    private val profile = DoubleArray(BINS)

    init {
        var z = 0.0
        var r = 0.0
        for (led in cloud.leds) {
            if (led.status == LedStatus.UNSEEN) continue
            if (led.z > z) z = led.z
            val rr = hypot(led.x, led.y)
            if (rr > r) r = rr
        }
        zMax = z.coerceAtLeast(0.2)
        rMax = r.coerceAtLeast(0.1)
        for (led in cloud.leds) {
            if (led.status == LedStatus.UNSEEN) continue
            val bin = ((led.z / zMax) * BINS).toInt().coerceIn(0, BINS - 1)
            val rr = hypot(led.x, led.y)
            if (rr > profile[bin]) profile[bin] = rr
        }
        // Fill empty bins from their neighbors so the profile is continuous.
        for (i in 1 until BINS) if (profile[i] == 0.0) profile[i] = profile[i - 1]
        for (i in BINS - 2 downTo 0) if (profile[i] == 0.0) profile[i] = profile[i + 1]
    }

    /** Tree radius at height fraction [zf] of 0..1. */
    fun radiusAt(zf: Double): Double {
        val x = (zf.coerceIn(0.0, 1.0) * BINS - 0.5).coerceIn(0.0, BINS - 1.0)
        val i = x.toInt().coerceAtMost(BINS - 2)
        val f = x - i
        return profile[i] * (1 - f) + profile[i + 1] * f
    }

    companion object {
        private const val BINS = 12

        @Volatile private var cached: Pair<LedCloud, TreeBounds>? = null

        fun of(cloud: LedCloud): TreeBounds {
            cached?.let { if (it.first === cloud) return it.second }
            return TreeBounds(cloud).also { cached = cloud to it }
        }
    }
}
