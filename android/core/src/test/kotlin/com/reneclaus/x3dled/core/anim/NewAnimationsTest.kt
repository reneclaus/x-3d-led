package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import com.reneclaus.x3dled.core.model.TreeNormalizer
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
            for (spec in anim.parameters.filter { it.kind == ParamKind.COLOR }) {
                val p = AnimationParams().with(spec.hueKey, 123f).with(spec.saturationKey, 0.4f)
                assertEquals("${anim.id}/${spec.hueKey}", 123f, p.get(spec.hueKey), 1e-4f)
                assertEquals("${anim.id}/${spec.saturationKey}", 0.4f, p.get(spec.saturationKey), 1e-4f)
            }
            for (spec in anim.parameters.filter { it.kind == ParamKind.PALETTE }) {
                assertEquals(ColorPalette.ICE.id, AnimationParams().withPalette(spec.key, ColorPalette.ICE.id).palette(spec.key))
            }
        }
    }

    @Test
    fun theBeamAngleRunsToFortyDegreesInHalfDegreeSteps() {
        for (anim in listOf(FlashlightAnimation, TargetPracticeAnimation, HideAndSeekAnimation)) {
            val angle = anim.parameters.first { it.key == "beamAngleDeg" }
            val diameter = anim.parameters.first { it.key == "beamDiameter" }
            assertEquals(40f, angle.max)
            assertEquals(10f, anim.defaults.beamAngleDeg)
            assertEquals(7.5f, AnimationParams().with(angle.key, 7.3f, angle).beamAngleDeg, 1e-6f)
            assertEquals(0.5f, diameter.max)
            assertEquals(0.125f, anim.defaults.beamDiameter)
            // The games start with a straight beam, the flashlight with a cone.
            assertEquals(anim != FlashlightAnimation, anim.defaults.beamCylinder)
            // One or the other shows, never both.
            for (cyl in listOf(false, true)) {
                val p = anim.defaults.copy(beamCylinder = cyl)
                assertEquals(!cyl, angle.shown(p))
                assertEquals(cyl, diameter.shown(p))
            }
            assertEquals("22 cm", diameter.formatValue(0.125f, 1.75))
        }
    }

    @Test
    fun everyAnimationThatFollowsThePhoneHasAGlowAndSectionsForAll() {
        for (anim in AnimationRegistry.all.filter { it.usesPhonePose }) {
            val keys = anim.parameters.map { it.key }
            assertTrue(anim.id, "glowBrightness" in keys && "glowColor" in keys)
            assertTrue("${anim.id}: every parameter in a section", anim.parameters.all { it.section != null })
            // Each section's parameters together, so the panel shows each heading once.
            val order = anim.parameters.map { it.section }
            assertEquals(anim.id, order.distinct(), order.zipWithNext().filter { (a, b) -> a != b }.map { it.second }.let { listOf(order.first()) + it })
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
        val params = AnimationParams(beamAngleDeg = 20f, glowBrightness = 0f)
        // From 2 m in front, aimed at the top of the tree.
        val aim = FlashlightAim(0.0, -2.0, 1.8, 0.0, 1.0, 0.0)
        FlashlightAnimation.renderBeam(c, params, aim, 0.0, buf)
        val top = lit(buf, 400, 500)
        val bottom = lit(buf, 0, 100)
        assertTrue("top should be lit ($top)", top > 5)
        assertEquals(0, bottom)
        // A narrower cone lights less.
        val narrow = RgbBuffer(500)
        FlashlightAnimation.renderBeam(c, params.copy(beamAngleDeg = 8f), aim, 0.0, narrow)
        assertTrue(lit(narrow) in 1 until lit(buf))
        // The glow lights everything dimly.
        val amb = RgbBuffer(500)
        FlashlightAnimation.renderBeam(c, params.copy(glowBrightness = 0.1f), aim, 0.0, amb)
        assertEquals(500, lit(amb))
    }

    @Test
    fun aCylindricalBeamIsTheSameWidthNearAndFar() {
        val c = cloud()
        // Cylinder 20% of the 1.8 m tree across (36 cm): from 2 m or 6 m away, the same LEDs.
        val params = AnimationParams(beamCylinder = true, beamDiameter = 0.2f, glowBrightness = 0f)
        fun litFrom(y: Double): Set<Int> {
            val buf = RgbBuffer(500)
            FlashlightAnimation.renderBeam(c, params, FlashlightAim(0.0, y, 0.9, 0.0, 1.0, 0.0), 0.0, buf)
            return (0 until 500).filter { buf.getRed(it) > 0 }.toSet()
        }
        val near = litFrom(-2.0)
        assertTrue("lights the middle (${near.size})", near.size > 10)
        assertEquals(near, litFrom(-6.0))
        // Every lit LED is within the beam's radius plus its soft edge of the axis.
        for (i in near) {
            val l = c.leds[i]
            assertTrue(kotlin.math.hypot(l.x, l.z - 0.9) < 0.18 * 1.36)
        }
        // A cone of the same width at 2 m is wider at 6 m.
        val cone = AnimationParams(beamAngleDeg = 10f, glowBrightness = 0f)
        fun coneLit(y: Double): Int {
            val buf = RgbBuffer(500)
            FlashlightAnimation.renderBeam(c, cone, FlashlightAim(0.0, y, 0.9, 0.0, 1.0, 0.0), 0.0, buf)
            return lit(buf)
        }
        assertTrue(coneLit(-6.0) > coneLit(-2.0))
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
