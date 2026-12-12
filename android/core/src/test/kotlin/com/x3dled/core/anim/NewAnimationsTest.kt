package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.TreeNormalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NewAnimationsTest {
    private fun cloud(ledCount: Int = 500): LedCloud =
        TreeNormalizer.normalize(
            "t",
            (0 until ledCount).map { idx ->
                val u = idx.toDouble() / (ledCount - 1)
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 15.0 * 2.0 * PI
                LedPoint(idx, r * cos(th), r * sin(th), u * 1.8, status = LedStatus.MEASURED)
            }
        )

    private fun lit(buf: RgbBuffer, from: Int = 0, to: Int = buf.ledCount): Int =
        (from until to).count { buf.getRed(it) + buf.getGreen(it) + buf.getBlue(it) > 0 }

    @Test
    fun everyParameterSpecIsReadableAndWritable() {
        for (anim in AnimationRegistry.all) {
            for (spec in anim.parameters.filter { it.kind == ParamKind.SLIDER || it.kind == ParamKind.TOGGLE }) {
                val p = AnimationParams().with(spec.key, spec.max, spec)
                assertEquals("${anim.id}/${spec.key}", spec.max, p.get(spec.key), 1e-4f)
                assertTrue(spec.description.isNotBlank())
            }
        }
    }

    @Test
    fun snakeLightsASmallMovingStretchAndLongerSnakesLightMore() {
        val c = cloud()
        val a = RgbBuffer(500)
        val b = RgbBuffer(500)
        SnakeAnimation.render(c, 4.0, AnimationParams(snakeCount = 1, snakeLength = 0.3f), a)
        SnakeAnimation.render(c, 4.4, AnimationParams(snakeCount = 1, snakeLength = 0.3f), b)
        assertTrue("snake should be small, lit=${lit(a)}", lit(a) in 1..150)
        assertTrue("snake should move", !a.bytes.contentEquals(b.bytes))
        val longer = RgbBuffer(500)
        SnakeAnimation.render(c, 4.0, AnimationParams(snakeCount = 1, snakeLength = 1f), longer)
        assertTrue(lit(longer) > lit(a))
        val many = RgbBuffer(500)
        SnakeAnimation.render(c, 4.0, AnimationParams(snakeCount = 5, snakeLength = 0.3f), many)
        assertTrue(lit(many) > lit(a))
    }

    @Test
    fun flashlightLightsOnlyTheConeAroundTheAim() {
        val c = cloud()
        val buf = RgbBuffer(500)
        val params = AnimationParams(flashlightConeDeg = 10f, flashlightAmbient = 0f)
        // From 2 m in front, aimed at the top of the tree.
        FlashlightAnimation.aim = FlashlightAim(0.0, -2.0, 1.8, 0.0, 1.0, 0.0)
        try {
            FlashlightAnimation.render(c, 0.0, params, buf)
            val top = lit(buf, 400, 500)
            val bottom = lit(buf, 0, 100)
            assertTrue("top should be lit ($top)", top > 5)
            assertEquals(0, bottom)
            // Wider cone lights more.
            val wide = RgbBuffer(500)
            FlashlightAnimation.render(c, 0.0, params.copy(flashlightConeDeg = 40f), wide)
            assertTrue(lit(wide) > lit(buf))
            // Ambient lights everything dimly.
            val amb = RgbBuffer(500)
            FlashlightAnimation.render(c, 0.0, params.copy(flashlightAmbient = 0.2f), amb)
            assertEquals(500, lit(amb))
        } finally {
            FlashlightAnimation.aim = null
        }
    }

    @Test
    fun snowdriftPilesUpThenAGustBlowsItAway() {
        val c = cloud()
        val buf = RgbBuffer(500)
        val params = AnimationParams(snowWindIntervalSec = 30f, density = 0.5f)
        SnowdriftAnimation.reset()
        var t = 0.0
        var peak = 0.0
        var peakT = 0.0
        var afterPeakMin = Double.MAX_VALUE
        while (t < 80.0) {
            SnowdriftAnimation.render(c, t, params, buf)
            val h = SnowdriftAnimation.pileHeight()
            if (h > peak) {
                peak = h
                peakT = t
            } else if (peakT > 0 && t > peakT) {
                afterPeakMin = minOf(afterPeakMin, h)
            }
            t += 1.0 / 30
        }
        assertTrue("snow should accumulate, peak=$peak", peak > 0.15)
        assertTrue("gust should clear the drift, min after peak=$afterPeakMin", afterPeakMin < 0.02)
        // Settled snow lights the bottom of the tree.
        SnowdriftAnimation.reset()
        SnowdriftAnimation.render(c, 12.0, params.copy(snowWindIntervalSec = 90f), buf)
        assertTrue("bottom should hold snow", lit(buf, 0, 60) > 10)
    }

    @Test
    fun snowdriftIsReproducibleAfterReset() {
        val c = cloud()
        val a = RgbBuffer(500)
        val b = RgbBuffer(500)
        SnowdriftAnimation.reset()
        SnowdriftAnimation.render(c, 20.0, AnimationParams(), a)
        SnowdriftAnimation.reset()
        SnowdriftAnimation.render(c, 20.0, AnimationParams(), b)
        assertTrue(a.bytes.contentEquals(b.bytes))
    }
}
