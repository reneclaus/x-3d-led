package com.x3dled.core.flashlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlowBoostTest {
    private val frame = 100_000_000L // 10 frames a second

    @Test
    fun risesUntilFirstFoundThenGoesAwayForGood() {
        val b = GlowBoost()
        var t = 0L
        // Not found: starts rising after 1 s, full by about 3.5 s.
        repeat(40) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(1.0, b.level, 1e-9)
        // Found: gone within about half a second.
        repeat(6) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        // Lost again later: the glow stays down (it would drown the beam).
        repeat(50) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
    }

    @Test
    fun staysDarkWhenFoundQuickly() {
        val b = GlowBoost()
        var t = 0L
        repeat(5) { b.update(t, fixed = false).also { t += frame } }
        repeat(50) { b.update(t, fixed = it % 3 == 0).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        b.reset()
        repeat(20) { b.update(t, fixed = false).also { t += frame } }
        assertTrue(b.level > 0.0)
    }
}
