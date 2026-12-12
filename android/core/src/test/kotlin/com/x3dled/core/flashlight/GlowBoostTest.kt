package com.x3dled.core.flashlight

import org.junit.Assert.assertEquals
import org.junit.Test

class GlowBoostTest {
    private val frame = 100_000_000L // 10 frames a second

    @Test
    fun risesUntilFoundThenOnlyAfterALongLossAndLess() {
        val b = GlowBoost()
        var t = 0L
        // Not found: starts rising after 1 s, full by about 3.5 s.
        repeat(40) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(1.0, b.level, 1e-9)
        // Found: gone within about half a second.
        repeat(6) { b.update(t, fixed = true).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        // Short losses (under 2.5 s) leave it down.
        repeat(24) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.0, b.level, 1e-9)
        b.update(t, fixed = true).also { t += frame }
        // A long loss raises it, but only half way.
        repeat(60) { b.update(t, fixed = false).also { t += frame } }
        assertEquals(0.5, b.level, 1e-9)
        repeat(3) { b.update(t, fixed = true).also { t += frame } }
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
}
