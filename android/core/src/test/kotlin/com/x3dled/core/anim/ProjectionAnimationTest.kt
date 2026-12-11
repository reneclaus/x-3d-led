package com.x3dled.core.anim

import com.x3dled.core.gif.GifFrames
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionAnimationTest {
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()

    /** Left half red, right half blue. */
    private val halves = GifFrames(8, 8, listOf(IntArray(64) { if (it % 8 < 4) red else blue }), listOf(100))

    private fun ring(): LedCloud {
        val leds =
            (0 until 40).map { i ->
                val a = 2 * PI * i / 40
                val z = 0.2 + 1.4 * (i / 39.0)
                LedPoint(i, 0.5 * cos(a), 0.5 * sin(a), z, status = LedStatus.MEASURED)
            }
        return LedCloud(treeId = "t", ledCount = 40, leds = leds)
    }

    @After
    fun tidy() {
        ProjectionAnimation.gif = null
        ProjectionAnimation.eye = null
        ProjectionAnimation.endLock(null)
    }

    private fun renderFrom(eye: DoubleArray): RgbBuffer {
        ProjectionAnimation.gif = halves
        ProjectionAnimation.eye = eye
        val buf = RgbBuffer(40)
        ProjectionAnimation.render(ring(), 0.0, AnimationParams(brightness = 1f), buf)
        return buf
    }

    @Test
    fun theViewersLeftShowsTheLeftOfThePicture() {
        // Viewer on -y looking along +y: their right is +x.
        val buf = renderFrom(doubleArrayOf(0.0, -3.0, 1.0))
        val cloud = ring()
        for (i in 0 until 40) {
            val x = cloud.leds[i].x
            if (x > 0.15) assertTrue("x=$x should be blue: ${buf.getRed(i)},${buf.getGreen(i)},${buf.getBlue(i)}", buf.getBlue(i) > 200 && buf.getRed(i) < 50)
            if (x < -0.15) assertTrue("x=$x should be red", buf.getRed(i) > 200 && buf.getBlue(i) < 50)
        }
    }

    @Test
    fun movingTheViewerAroundTheTreeTurnsThePicture() {
        // Viewer on +x looking along -x: their right is +y.
        val buf = renderFrom(doubleArrayOf(3.0, 0.0, 1.0))
        val cloud = ring()
        for (i in 0 until 40) {
            val y = cloud.leds[i].y
            if (y > 0.15) assertTrue("y=$y should be blue", buf.getBlue(i) > 200 && buf.getRed(i) < 50)
            if (y < -0.15) assertTrue("y=$y should be red", buf.getRed(i) > 200 && buf.getBlue(i) < 50)
        }
    }

    @Test
    fun lockingShowsTheSweepThenReturnsToThePicture() {
        ProjectionAnimation.gif = halves
        ProjectionAnimation.beginLock(nowNs = System.nanoTime() - 2_000_000_000L) // 2 s in: azimuth pass 1
        assertTrue(ProjectionAnimation.isLocking)
        val buf = RgbBuffer(40)
        ProjectionAnimation.render(ring(), 0.0, AnimationParams(brightness = 1f), buf)
        val lit = (0 until 40).count { buf.getRed(it) > 20 }
        assertTrue("some LEDs lit by the beam, not all: $lit", lit in 1..30)
        // Sweep colour is white: no blue/red picture.
        assertTrue((0 until 40).all { buf.getRed(it) == buf.getBlue(it) })
        ProjectionAnimation.endLock(doubleArrayOf(0.0, -3.0, 1.0))
        assertEquals(false, ProjectionAnimation.isLocking)
        assertEquals(-3.0, ProjectionAnimation.eye!![1], 0.0)
    }
}
