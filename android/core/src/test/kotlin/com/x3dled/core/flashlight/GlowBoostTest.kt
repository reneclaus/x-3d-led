package com.x3dled.core.flashlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlowBoostTest {
    private val frame = 100_000_000L // 10 frames a second

    @Test
    fun risesWhileLostAndSettlesAboveHalfOnceFound() {
        val b = GlowBoost()
        var t = 0L
        // Not found for 3 s: starts rising after 0.7 s, full by about 2.7 s.
        repeat(30) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(1.0, b.level, 1e-9)
        // Found: falls slowly, but not below half the level that found it.
        repeat(100) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.5, b.level, 1e-9)
        // A short miss (under the delay) changes nothing.
        repeat(5) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.5, b.level, 1e-9)
        // A long one raises it again.
        repeat(20) { b.update(t, fixed = false).also { t += frame } }
        assertTrue(b.level > 0.9)
    }

    @Test
    fun staysDarkWhenFoundAtOnce() {
        val b = GlowBoost()
        var t = 0L
        repeat(50) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
    }
}
