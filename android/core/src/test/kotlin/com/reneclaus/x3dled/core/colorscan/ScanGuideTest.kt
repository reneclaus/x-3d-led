package com.reneclaus.x3dled.core.colorscan

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanGuideTest {
    @Test
    fun ledsWithoutAPointArePlacedAlongTheStrandWithinReach() {
        val pts = mapOf(
            0 to doubleArrayOf(0.0, 0.0, 0.0),
            4 to doubleArrayOf(0.4, 0.0, 0.8),
            5 to doubleArrayOf(0.5, 0.0, 1.0)
        )
        val g = ScanGuide.build(40, pts, doubleArrayOf(0.0, 0.0, 1.0))!!
        assertTrue(g.measured[4])
        assertFalse(g.measured[2])
        // Halfway between 0 and 4 along the strand.
        assertEquals((g.z(0) + g.z(4)) / 2, g.z(2), 1e-5f)
        assertEquals((g.x(0) + g.x(4)) / 2, g.x(2), 1e-5f)
        // Past the last placed LED: its position, up to MAX_REACH steps; beyond, none.
        assertEquals(g.z(5), g.z(5 + ScanGuide.MAX_REACH), 1e-6f)
        assertFalse(g.placed(6 + ScanGuide.MAX_REACH))
        assertTrue(g.viewAzimuth(DoubleArray(9)).isNaN(), "no heading without views")
    }

    @Test
    fun upIsZAndTheFootIsAtZeroWhateverTheMapsFrame() {
        // A tilted map frame: up is (0, 1, 0); LEDs 0..9 climb it.
        val pts = (0 until 10).associateWith { doubleArrayOf(0.1 * (it % 2), 2.0 + 0.2 * it, 0.0) }
        val g = ScanGuide.build(10, pts, doubleArrayOf(0.0, 3.0, 0.0), metersPerUnit = 0.5)!!
        assertEquals(0f, g.z(0), 1e-6f)
        assertEquals(0.9f, g.z(9), 1e-5f)
        assertEquals(0.9f, g.height, 0.11f)
    }

    @Test
    fun headingOffsetTurnsTheImuHeadingIntoTheTreesAzimuth() {
        // Map frame = tree frame; the IMU's world is turned 0.7 rad about z from it.
        val yaw = 0.7
        val pts = (0 until 10).associateWith { doubleArrayOf(cos(it.toDouble()), sin(it.toDouble()), 0.1 * it) }
        fun camera(azimuth: Double): ScanGuide.View {
            // Camera looking horizontally along `azimuth`: camera z forward, x right, y down.
            val f = doubleArrayOf(cos(azimuth), sin(azimuth), 0.0)
            val x = doubleArrayOf(sin(azimuth), -cos(azimuth), 0.0)
            val y = doubleArrayOf(0.0, 0.0, -1.0)
            val cfw = doubleArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], f[0], f[1], f[2])
            val rz = doubleArrayOf(cos(-yaw), -sin(-yaw), 0.0, sin(-yaw), cos(-yaw), 0.0, 0.0, 0.0, 1.0)
            return ScanGuide.View(cfw, CsMath.mul3(rz, CsMath.transpose3(cfw)))
        }
        val g = ScanGuide.build(10, pts, doubleArrayOf(0.0, 0.0, 1.0), views = listOf(camera(0.3), camera(2.0), camera(-1.5)))!!
        val az = g.viewAzimuth(camera(1.1).worldFromCamera)
        // The guide's x axis is the map's x here (up is z), so the azimuth is the map's.
        val d = Math.IEEEremainder(az - 1.1, 2 * PI)
        assertEquals(0.0, d, 1e-9)
    }

    @Test
    fun noPointsNoGuide() {
        assertNull(ScanGuide.build(5, emptyMap(), doubleArrayOf(0.0, 0.0, 1.0)))
    }
}
