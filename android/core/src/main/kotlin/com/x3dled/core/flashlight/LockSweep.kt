package com.x3dled.core.flashlight

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/**
 * The lock animation: a radar-style sweep that doubles as a structured-light code. After a dark
 * lead-in (the camera's baseline) a beam turns once clockwise and once back, then a plane rises
 * and falls. A camera that sees the tree reads, for every lit spot in the image, when it lit in
 * each pass and so which azimuth and height the LED has: enough to identify the LED, and the
 * forward/back pass pairs cancel the unknown delay between the strip and the camera.
 *
 * All timing is a pure function of the time since the lock began.
 */
object LockSweep {
    const val LEAD_SEC = 0.9
    const val PASS_SEC = 1.5

    /** Dark time after each pass: the camera's delay would otherwise smear it into the next. */
    const val GAP_SEC = 0.4
    const val PASSES = 4
    const val TOTAL_SEC = LEAD_SEC + PASSES * (PASS_SEC + GAP_SEC)

    /** Half width of the azimuth beam and of the height plane. */
    const val AZ_HALF = 14.0 * PI / 180
    const val Z_HALF = 0.10

    const val AZ_CW = 0
    const val AZ_CCW = 1
    const val Z_UP = 2
    const val Z_DOWN = 3

    /** Angular speed of the azimuth passes (rad/s). */
    const val OMEGA = 2 * PI / PASS_SEC

    fun passStart(pass: Int) = LEAD_SEC + pass * (PASS_SEC + GAP_SEC)

    /** The pass whose window (the pass and the dark gap after it) contains [t], or -1. */
    fun windowOf(t: Double): Int {
        for (pass in 0 until PASSES) {
            val s = passStart(pass)
            if (t >= s && t < s + PASS_SEC + GAP_SEC) return pass
        }
        return -1
    }

    /** Progress 0..1 through [pass] at [t], or null outside it. */
    fun progress(pass: Int, t: Double): Double? {
        val u = (t - passStart(pass)) / PASS_SEC
        return if (u in 0.0..1.0) u else null
    }

    /** The beam azimuth (radians, 0..2 pi) of an azimuth pass at progress [u]. */
    fun beamAzimuth(pass: Int, u: Double) = if (pass == AZ_CW) 2 * PI * u else 2 * PI * (1 - u)

    /** The plane height of a height pass at progress [u] on a tree [zMax] tall. */
    fun beamHeight(pass: Int, u: Double, zMax: Double): Double {
        val lo = -Z_HALF
        val hi = zMax + Z_HALF
        return if (pass == Z_UP) lo + (hi - lo) * u else hi - (hi - lo) * u
    }

    /** Azimuth of a point on the tree frame's x/y plane, 0..2 pi. */
    fun azimuth(x: Double, y: Double): Double {
        val a = atan2(y, x)
        return if (a < 0) a + 2 * PI else a
    }

    /** How strongly LED [i] of [cloud] (height [zMax]) is lit at [t] (0..1); 0 outside the passes. */
    fun intensity(cloud: LedCloud, i: Int, t: Double, zMax: Double): Double {
        val led = cloud.leds[i]
        if (led.status == LedStatus.UNSEEN) return 0.0
        for (pass in 0 until PASSES) {
            val u = progress(pass, t) ?: continue
            return if (pass <= AZ_CCW) {
                if (hypot(led.x, led.y) < MIN_RADIUS) return 0.0
                var d = azimuth(led.x, led.y) - beamAzimuth(pass, u)
                d = ((d + PI) % (2 * PI) + 2 * PI) % (2 * PI) - PI
                profile(d / AZ_HALF)
            } else {
                profile((led.z - beamHeight(pass, u, zMax)) / Z_HALF)
            }
        }
        return 0.0
    }

    /** Height of the tallest located LED. */
    fun treeHeight(cloud: LedCloud): Double =
        cloud.leds.filter { it.status != LedStatus.UNSEEN }.maxOfOrNull { it.z }?.let { max(it, 0.2) }
            ?: 0.2

    /** LEDs closer to the trunk axis than this have no usable azimuth. */
    const val MIN_RADIUS = 0.03

    private fun profile(x: Double): Double {
        if (x <= -1 || x >= 1) return 0.0
        val c = cos(x * PI / 2)
        return c * c
    }
}
