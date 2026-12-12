package com.x3dled.core.anim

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
}
