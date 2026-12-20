package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.gif.GifFrames
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.phonetrack.PhonePose
import com.reneclaus.x3dled.core.phonetrack.PhoneTracking
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        ProjectionAnimation.unlockView()
        PhoneTracking.end()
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

    private fun phoneAt(eye: DoubleArray) = PhonePose(eye, doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3), 0L, 0.0)

    @Test
    fun lockingKeepsThePictureWhereThePhoneWasUntilUnlocked() {
        ProjectionAnimation.gif = halves
        // Nothing to lock to before the tracker has the phone.
        assertNull(ProjectionAnimation.lockView())
        PhoneTracking.begin()
        assertNull(ProjectionAnimation.lockView())
        PhoneTracking.publish(phoneAt(doubleArrayOf(0.0, -3.0, 1.0)))
        assertEquals(-3.0, ProjectionAnimation.lockView()!![1], 0.0)
        // The phone walks round to +x: the picture stays set up for -y.
        PhoneTracking.publish(phoneAt(doubleArrayOf(3.0, 0.0, 1.0)))
        val cloud = ring()
        val locked = RgbBuffer(40)
        ProjectionAnimation.render(cloud, 0.0, AnimationParams(brightness = 1f), locked)
        assertEquals(-3.0, ProjectionAnimation.eye!![1], 0.0)
        for (i in 0 until 40) {
            val x = cloud.leds[i].x
            if (x > 0.15) assertTrue("x=$x should be blue", locked.getBlue(i) > 200 && locked.getRed(i) < 50)
        }
        // Unlocked, it follows the phone again.
        ProjectionAnimation.unlockView()
        ProjectionAnimation.render(cloud, 0.0, AnimationParams(brightness = 1f), RgbBuffer(40))
        assertEquals(3.0, ProjectionAnimation.eye!![0], 0.0)
    }
}
