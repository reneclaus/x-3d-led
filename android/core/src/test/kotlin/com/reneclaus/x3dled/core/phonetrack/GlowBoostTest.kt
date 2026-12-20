package com.reneclaus.x3dled.core.phonetrack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlowBoostTest {
    private val frame = 100_000_000L // 10 frames a second

    @Test
    fun risesUntilFoundThenOnlyAfterALongLossSlowerAndLess() {
        val b = GlowBoost()
        var t = 0L
        // Not found: starts rising after 1 s, full by about 3.5 s.
        repeat(40) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(1.0, b.level, 1e-9)
        // Found: gone within about a second.
        repeat(11) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        // Short losses (under 3 s) leave it down.
        repeat(29) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        b.update(t, fixed = true).also { t += frame }
        // A long loss raises it slowly (half way after about 3 s of rising), and no further.
        repeat(45) { b.update(t, fixed = false).also { t += frame } }
        assertTrue(b.level in 0.1..0.3)
        repeat(30) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.5, b.level, 1e-9)
        repeat(6) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
    }

    @Test
    fun staysDarkWhenFoundQuickly() {
        val b = GlowBoost()
        var t = 0L
        repeat(5) { b.update(t, fixed = false).also { t += frame } }
        repeat(50) { b.update(t, fixed = it % 3 == 0).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
    }

    @Test
    fun rampsOnBetweenSlowFrames() {
        val b = GlowBoost()
        val s = 1_000_000_000L
        // Searching: one processed frame a second.
        b.update(0, fixed = false)
        b.update(2 * s, fixed = false)
        val at2 = b.level
        // Between frames the level keeps rising at the same pace...
        assertEquals(at2 + 0.2, b.levelAt(2 * s + s / 2), 1e-9)
        // ...and the next frame continues from there, without a step.
        assertEquals(b.levelAt(3 * s), b.update(3 * s, fixed = false), 1e-9)
        // A fix: it falls smoothly from there on.
        b.update(4 * s, fixed = true)
        val atFix = b.level
        assertEquals(atFix - 0.25, b.levelAt(4 * s + s / 4), 1e-9)
    }
}
