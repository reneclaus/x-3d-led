package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.pow
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorGateTest {
    /** The camera's colors: the LEDs' linear light, crosstalk between channels, then gamma. */
    private fun seen(r: Int, g: Int, b: Int): FloatArray {
        val lin = doubleArrayOf(r / 255.0, g / 255.0, b / 255.0)
        val m = doubleArrayOf(0.8, 0.15, 0.05, 0.1, 0.8, 0.1, 0.05, 0.2, 0.75)
        return FloatArray(3) { c -> (255 * (0.6 * (m[3 * c] * lin[0] + m[3 * c + 1] * lin[1] + m[3 * c + 2] * lin[2])).pow(1 / 2.2)).toFloat() }
    }

    @Test
    fun learnsTheCameraAndRejectsWrongColors() {
        val gate = ColorGate()
        val rnd = Random(3)
        repeat(400) {
            val r = rnd.nextInt(0, 256)
            val g = rnd.nextInt(0, 256)
            val b = rnd.nextInt(40, 256)
            val o = seen(r, g, b)
            gate.learn(r, g, b, o[0], o[1], o[2], o.max())
            gate.refit()
        }
        assertTrue("turns on", gate.active)
        val blue = seen(20, 40, 230)
        assertTrue(gate.compatible(20, 40, 230, blue[0], blue[1], blue[2], blue.max()))
        val red = seen(230, 30, 20)
        assertFalse("a red spot is not a blue LED", gate.compatible(20, 40, 230, red[0], red[1], red[2], red.max()))
    }
}
