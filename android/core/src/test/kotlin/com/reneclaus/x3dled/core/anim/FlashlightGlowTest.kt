package com.reneclaus.x3dled.core.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashlightGlowTest {
    @Test
    fun boostRisesEvenlyToTheFindLevel() {
        val base = 4.0
        assertEquals(base, FlashlightAnimation.towardsFind(base, 0.0), 1e-9)
        assertEquals(FlashlightAnimation.FIND_LEVEL, FlashlightAnimation.towardsFind(base, 1.0), 1e-9)
        // A dim channel does not leap at the start: a 5% boost adds well under a straight blend's 5.3.
        val early = FlashlightAnimation.towardsFind(base, 0.05)
        assertTrue(early > base && early - base < 2.5)
        var last = base
        for (k in 1..20) {
            val v = FlashlightAnimation.towardsFind(base, k / 20.0)
            assertTrue(v > last)
            last = v
        }
        // Channels already above the find level stay put.
        assertEquals(160.0, FlashlightAnimation.towardsFind(160.0, 0.5), 1e-9)
    }

    @Test
    fun ditherStepsTheLedsUpOneByOne() {
        // Over 600 LEDs, a glow rising by a tenth of a step lifts about a tenth of the LEDs a step.
        val n = 600
        fun lifted(v: Double) = (0 until n).count { (v + FlashlightAnimation.dither(it)).toInt() > 4 }
        assertTrue(lifted(4.0) == 0)
        for (k in 1..9) {
            val c = lifted(4.0 + k / 10.0)
            assertTrue("k=$k lifted=$c", kotlin.math.abs(c - k * n / 10) <= 3)
        }
        // ...and LEDs next to each other on the string are not lifted together.
        val first = (0 until n).filter { FlashlightAnimation.dither(it) > 0.9 }
        assertTrue(first.zipWithNext().all { (a, b) -> b - a > 1 })
    }
}
