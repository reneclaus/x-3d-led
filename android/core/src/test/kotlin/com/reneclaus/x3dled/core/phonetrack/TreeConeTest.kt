package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class TreeConeTest {
    @Test
    fun followsTheOutlineOfAConeFilledWithLights() {
        // LEDs through a cone 2 m tall, 0.5 m in radius at the bottom, most of them near its surface.
        val rnd = Random(1)
        val pts = Array(2000) {
            val z = rnd.nextDouble(0.0, 2.0)
            val r = 0.5 * (1 - z / 2) * (0.5 + 0.5 * rnd.nextDouble())
            val a = rnd.nextDouble(0.0, 6.3)
            doubleArrayOf(r * cos(a), r * sin(a), z)
        }
        val cone = TreeCone(pts)
        for (z in doubleArrayOf(0.5, 1.0, 1.5)) assertEquals(0.5 * (1 - z / 2) * 0.95, cone.radiusAt(z), 0.04)
        assertEquals(0.0, cone.radiusAt(2.1), 0.0)
        // Below the lowest band's middle, the radius holds.
        assertEquals(cone.radiusAt(0.125), cone.radiusAt(-0.3), 1e-12)
    }
}
