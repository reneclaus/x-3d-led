package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewRenderTest {
    private val cloud: LedCloud =
        TreeNormalizer.normalize(
            "t",
            (0 until 400).map { idx ->
                val u = idx.toDouble() / 399
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 15.0 * 2.0 * PI
                LedPoint(idx, r * cos(th), r * sin(th), u * 1.8, status = LedStatus.MEASURED)
            }
        )

    @After
    fun tidy() {
        ProjectionAnimation.eye = null
    }

    @Test
    fun boostLiftsDimLedsKeepsHueAndLeavesFullAndOffAlone() {
        val buf = RgbBuffer(4)
        buf.setLed(0, 40, 20, 0)
        buf.setLed(1, 255, 10, 0)
        buf.setLed(2, 0, 0, 0)
        buf.setLed(3, 128, 128, 128)
        PreviewBoost.apply(buf)
        // Dim orange: brighter, still twice as much red as green, no blue.
        assertTrue(buf.getRed(0) > 90)
        assertEquals(2.0, buf.getRed(0).toDouble() / buf.getGreen(0), 0.1)
        assertEquals(0, buf.getBlue(0))
        assertEquals(255, buf.getRed(1))
        assertEquals(10, buf.getGreen(1))
        assertEquals(0, buf.getRed(2) + buf.getGreen(2) + buf.getBlue(2))
        assertTrue(buf.getRed(3) in 180..195)
    }

    @Test
    fun theProjectionFacesTheViewsCameraInThePreviewAndTheLockedViewerOnTheTree() {
        ProjectionAnimation.eye = doubleArrayOf(0.0, -3.0, 1.0)
        val tree = RgbBuffer(cloud.ledCount)
        ProjectionAnimation.render(cloud, 1.0, AnimationParams(), tree)
        val front = RgbBuffer(cloud.ledCount)
        ProjectionAnimation.renderPreview(cloud, 1.0, AnimationParams(), front, doubleArrayOf(0.0, -3.0, 1.0))
        val side = RgbBuffer(cloud.ledCount)
        ProjectionAnimation.renderPreview(cloud, 1.0, AnimationParams(), side, doubleArrayOf(-3.0, 0.0, 1.0))
        // From the locked viewer's spot the preview is the tree's picture; from elsewhere it differs.
        assertArrayEquals(tree.bytes, front.bytes)
        assertFalse(tree.bytes.contentEquals(side.bytes))
        // The tree's frame does not depend on where the view's camera is.
        val again = RgbBuffer(cloud.ledCount)
        ProjectionAnimation.render(cloud, 1.0, AnimationParams(), again)
        assertArrayEquals(tree.bytes, again.bytes)
    }

    @Test
    fun otherAnimationsPreviewTheSameAsTheTree() {
        val a = RgbBuffer(cloud.ledCount)
        val b = RgbBuffer(cloud.ledCount)
        HelixSpiralAnimation.render(cloud, 2.0, AnimationParams(), a)
        HelixSpiralAnimation.renderPreview(cloud, 2.0, AnimationParams(), b, doubleArrayOf(5.0, 5.0, 2.0))
        assertArrayEquals(a.bytes, b.bytes)
    }

    @Test
    fun plasmaStartsWithItsTunedSettings() {
        assertEquals(2.0f, VolumetricPlasmaAnimation.defaults.speed, 0f)
        assertEquals(0.7f, VolumetricPlasmaAnimation.defaults.scale, 0f)
        assertEquals(AnimationParams(), SnakeAnimation.defaults)
    }
}
