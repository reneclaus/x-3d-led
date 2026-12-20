package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.RgbBuffer
import kotlin.math.pow

/**
 * Brightens a frame for the phone's 3D view, where dim LEDs are hard to tell from unlit ones.
 * Each LED keeps its hue; its brightest channel `m` is lifted to `255 · (m / 255)^GAMMA`, so a
 * faint ribbon or twinkle shows clearly while full-on LEDs stay as they are. The tree itself never
 * gets this: it is only for the screen.
 */
object PreviewBoost {
    const val GAMMA = 0.45

    /** The gain for each brightest-channel level 0–255, worked out once. */
    private val gain = DoubleArray(256) { m -> if (m == 0) 0.0 else 255.0 * (m / 255.0).pow(GAMMA) / m }

    fun apply(buf: RgbBuffer) {
        val b = buf.bytes
        var i = 0
        while (i + 2 < b.size) {
            val r = b[i].toInt() and 0xFF
            val g = b[i + 1].toInt() and 0xFF
            val bl = b[i + 2].toInt() and 0xFF
            val m = maxOf(r, g, bl)
            if (m in 1..254) {
                val k = gain[m]
                b[i] = (r * k + 0.5).toInt().coerceAtMost(255).toByte()
                b[i + 1] = (g * k + 0.5).toInt().coerceAtMost(255).toByte()
                b[i + 2] = (bl * k + 0.5).toInt().coerceAtMost(255).toByte()
            }
            i += 3
        }
    }
}
