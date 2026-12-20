package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
import com.reneclaus.x3dled.core.phonetrack.PhonePose
import com.reneclaus.x3dled.core.phonetrack.PhoneTracking
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DepthSliceAnimationTest {
    private val cloud: LedCloud =
        TreeNormalizer.normalize(
            "t",
            (0 until 600).map { idx ->
                val u = idx.toDouble() / 599
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 23.0 * 2.0 * PI
                LedPoint(idx, r * cos(th), r * sin(th), u * 1.8, status = LedStatus.MEASURED)
            }
        )
    private val params = AnimationParams(brightness = 1f, sliceThickness = 0.1f, sliceSpeed = 0.5f, glowBrightness = 0f)

    @Before
    fun start() {
        DepthSliceAnimation.onPress(false)
        DepthSliceAnimation.reset()
    }

    @After
    fun tidy() {
        DepthSliceAnimation.onPress(false)
        DepthSliceAnimation.reset()
        PhoneTracking.end()
    }

    /** The phone at [eye] looking along [dir] (horizontal), screen upright. */
    private fun pose(eye: DoubleArray, dir: DoubleArray): PhonePose {
        // Device z = -dir, y = up, x = y cross z.
        val z = doubleArrayOf(-dir[0], -dir[1], -dir[2])
        val y = doubleArrayOf(0.0, 0.0, 1.0)
        val x = doubleArrayOf(y[1] * z[2] - y[2] * z[1], y[2] * z[0] - y[0] * z[2], y[0] * z[1] - y[1] * z[0])
        val m = doubleArrayOf(x[0], y[0], z[0], x[1], y[1], z[1], x[2], y[2], z[2])
        return PhonePose(eye, m, DoubleArray(3), 0L, 0.0)
    }

    private fun render(t: Double): RgbBuffer = RgbBuffer(cloud.ledCount).also { DepthSliceAnimation.render(cloud, t, params, it) }

    /** The LEDs lit by the slice: not the dim glow. */
    private fun litLeds(b: RgbBuffer): List<Int> = (0 until cloud.ledCount).filter { maxOf(b.getRed(it), b.getGreen(it), b.getBlue(it)) > 150 }

    /** Mean and spread of the slice's LEDs' coordinate [axis] (0 x, 1 y): not the dim glow. */
    private fun litSpan(b: RgbBuffer, axis: Int): Pair<Double, Double> {
        val v = (0 until cloud.ledCount).filter { maxOf(b.getRed(it), b.getGreen(it), b.getBlue(it)) > 150 }
            .map { if (axis == 0) cloud.leds[it].x else cloud.leds[it].y }
        if (v.isEmpty()) return Double.NaN to 0.0
        return v.average() to (v.max() - v.min())
    }

    @Test
    fun theSliceIsSquareToWhereThePhonePoints() {
        PhoneTracking.begin()
        // From -x looking along +x: the slice is a plane of nearly constant x.
        PhoneTracking.publish(pose(doubleArrayOf(-2.5, 0.0, 1.2), doubleArrayOf(1.0, 0.0, 0.0)))
        DepthSliceAnimation.onPress(true)
        render(0.0)
        // Pushed to the trunk, where the tree is widest.
        val toMiddle = -cloud.leds.minOf { it.x } / params.sliceSpeed
        val b = render(toMiddle)
        val (_, spanX) = litSpan(b, 0)
        val (_, spanY) = litSpan(b, 1)
        assertTrue("thin in x ($spanX), wide in y ($spanY)", spanX < 0.16 && spanY > 0.6)
    }

    @Test
    fun holdingPushesTheSliceAwayAndLettingGoLeavesIt() {
        PhoneTracking.begin()
        PhoneTracking.publish(pose(doubleArrayOf(0.0, -2.5, 1.2), doubleArrayOf(0.0, 1.0, 0.0)))
        DepthSliceAnimation.onPress(true)
        val y0 = litSpan(render(10.0), 1).first
        val front = cloud.leds.minOf { it.y }
        assertEquals("lights the front of the tree at once", front + 0.03, y0, 0.05)
        val y1 = litSpan(render(10.8), 1).first
        val y2 = litSpan(render(11.4), 1).first
        assertTrue("moves away from the phone: $y1 then $y2", y2 > y1 + 0.2)
        DepthSliceAnimation.onPress(false)
        val parked = litSpan(render(11.45), 1).first
        val later = litSpan(render(20.0), 1).first
        assertEquals("stays where it was let go", parked, later, 1e-9)
        // A new press starts at the front again.
        DepthSliceAnimation.onPress(true)
        assertEquals(y0, litSpan(render(21.0), 1).first, 1e-9)
        val again = litSpan(render(21.8), 1).first
        assertEquals(y1, again, 0.05)
    }

    @Test
    fun onceSentTheSliceStaysFixedInTheTree() {
        PhoneTracking.begin()
        // Before a touch there is no slice, only the glow, wherever the phone points.
        val glowing = params.copy(glowBrightness = 0.3f)
        PhoneTracking.publish(pose(doubleArrayOf(-2.5, 0.0, 1.2), doubleArrayOf(1.0, 0.0, 0.0)))
        val idle = RgbBuffer(cloud.ledCount).also { DepthSliceAnimation.render(cloud, 1.0, glowing, it) }
        assertTrue(litLeds(idle).isEmpty())
        assertTrue("the glow shows", (0 until cloud.ledCount).all { maxOf(idle.getRed(it), idle.getGreen(it), idle.getBlue(it)) > 0 })
        PhoneTracking.publish(pose(doubleArrayOf(0.0, -2.5, 1.2), doubleArrayOf(0.0, 1.0, 0.0)))
        assertTrue(litLeds(render(1.1)).isEmpty())
        // Sent from in front (looking along +y): a plane of nearly constant y.
        DepthSliceAnimation.onPress(true)
        render(2.0)
        val (y1, spanY1) = litSpan(render(3.6), 1)
        assertTrue(spanY1 < 0.16)
        DepthSliceAnimation.onPress(false)
        val parked = render(3.7)
        // Walking round to the side and looking along +x moves nothing.
        PhoneTracking.publish(pose(doubleArrayOf(-2.5, 0.0, 1.2), doubleArrayOf(1.0, 0.0, 0.0)))
        val after = render(5.0)
        // (The glow under the slice's soft edges rises with the wall clock while the tracker has no fix.)
        assertEquals("the slice stays put", litLeds(parked), litLeds(after))
        assertEquals(y1, litSpan(after, 1).first, 0.06)
        // The next touch sends a new slice square to the new view.
        DepthSliceAnimation.onPress(true)
        render(6.0)
        val (_, spanX) = litSpan(render(7.6), 0)
        assertTrue("now square to x: $spanX", spanX < 0.16)
    }

    @Test
    fun stopsBehindTheTree() {
        PhoneTracking.begin()
        PhoneTracking.publish(pose(doubleArrayOf(0.0, -2.5, 1.2), doubleArrayOf(0.0, 1.0, 0.0)))
        DepthSliceAnimation.onPress(true)
        render(0.0)
        val b = render(30.0)
        assertTrue(litSpan(b, 1).first.isNaN())
    }

    @Test
    fun withoutATrackerItSweepsByItself() {
        val ys = listOf(0.5, 1.0, 1.5, 2.0).map { litSpan(render(it), 1).first }.filter { !it.isNaN() }
        assertTrue("sweeps away from the default viewer: $ys", ys.size >= 3 && ys.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun theProjectionFollowsThePhone() {
        PhoneTracking.begin()
        PhoneTracking.publish(pose(doubleArrayOf(2.0, 1.0, 1.3), doubleArrayOf(-1.0, 0.0, 0.0)))
        ProjectionAnimation.eye = null
        try {
            ProjectionAnimation.render(cloud, 0.0, AnimationParams(), RgbBuffer(cloud.ledCount))
            val e = ProjectionAnimation.eye!!
            assertTrue(abs(e[0] - 2.0) < 1e-9 && abs(e[1] - 1.0) < 1e-9)
            // The tracker stops: the last place holds.
            PhoneTracking.end()
            ProjectionAnimation.render(cloud, 0.1, AnimationParams(), RgbBuffer(cloud.ledCount))
            assertEquals(2.0, ProjectionAnimation.eye!![0], 1e-9)
        } finally {
            ProjectionAnimation.eye = null
        }
    }
}
