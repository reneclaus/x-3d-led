package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.model.TreeNormalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimationEngineTest {
    private fun makeSampleCloud(ledCount: Int = 500): LedCloud {
        val raw =
            (0 until ledCount).map { idx ->
                val u = idx.toDouble() / (ledCount - 1).coerceAtLeast(1)
                val r = (1.0 - 0.88 * u) * 0.62
                val th = u * 15.0 * 2.0 * PI
                LedPoint(
                    index = idx,
                    x = r * cos(th),
                    y = r * sin(th),
                    z = u * 1.8,
                    status = LedStatus.MEASURED
                )
            }
        return TreeNormalizer.normalize("test-tree", raw)
    }

    @Test
    fun allEightAnimationsAreDeterministicAndRespectBrightnessZero() {
        assertEquals(8, AnimationRegistry.all.size)
        val cloud = makeSampleCloud(500)
        val bufA = RgbBuffer(500)
        val bufB = RgbBuffer(500)
        val bufZero = RgbBuffer(500)

        for (anim in AnimationRegistry.all) {
            val params = AnimationParams(speed = 1.2f, brightness = 0.8f, scale = 1.1f)
            anim.render(cloud, timeSec = 3.25, params = params, outBuffer = bufA)
            anim.render(cloud, timeSec = 3.25, params = params, outBuffer = bufB)
            assertArrayEquals("Determinism failed for ${anim.id}", bufA.bytes, bufB.bytes)

            val nonZeroSum = bufA.bytes.sumOf { it.toInt() and 0xFF }
            assertTrue("Expected visible output for ${anim.id}", nonZeroSum > 0)

            anim.render(
                cloud = cloud,
                timeSec = 3.25,
                params = params.copy(brightness = 0.0f),
                outBuffer = bufZero
            )
            assertTrue(
                "Zero brightness should yield all-black for ${anim.id}",
                bufZero.bytes.all { it == 0.toByte() }
            )
        }
    }

    @Test
    fun handlesZeroAndUnseenLedsWithoutExceptions() {
        val emptyCloud = LedCloud(treeId = "empty", ledCount = 0, leds = emptyList())
        val emptyBuf = RgbBuffer(0)
        val unseenCloud =
            LedCloud(
                treeId = "unseen",
                ledCount = 3,
                leds =
                listOf(
                    LedPoint(0, 0.0, 0.0, 0.0, status = LedStatus.UNSEEN),
                    LedPoint(1, 0.1, 0.0, 0.5, status = LedStatus.UNSEEN),
                    LedPoint(2, 0.0, 0.1, 1.0, status = LedStatus.UNSEEN)
                )
            )
        val buf3 = RgbBuffer(3)
        for (anim in AnimationRegistry.all) {
            anim.render(emptyCloud, 1.0, AnimationParams(), emptyBuf)
            anim.render(unseenCloud, 1.0, AnimationParams(), buf3)
            assertTrue(buf3.bytes.all { it == 0.toByte() })
        }
    }

    @Test
    fun renders500LedsWithinTwoMillisecondsPerFrame() {
        val cloud = makeSampleCloud(500)
        val buf = RgbBuffer(500)
        val params = AnimationParams()

        // Warmup JIT
        for (anim in AnimationRegistry.all) {
            repeat(50) { f -> anim.render(cloud, f * 0.016, params, buf) }
        }

        val iterations = 400
        for (anim in AnimationRegistry.all) {
            val t0 = System.nanoTime()
            for (f in 0 until iterations) {
                anim.render(cloud, f * 0.016, params, buf)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val perFrameMs = elapsedMs / iterations
            assertTrue(
                "Animation ${anim.id} took ${perFrameMs}ms/frame (>= 2.0ms)",
                perFrameMs < 2.0
            )
        }
    }

    @Test
    fun snowfallRespectsDensitySparsityAndVolumetricFireFadesWithHeight() {
        val cloud = makeSampleCloud(500)
        val bufSparse = RgbBuffer(500)
        val bufDense = RgbBuffer(500)
        val snow = AnimationRegistry.byId("snowfall_twinkle")

        snow.render(cloud, 2.5, AnimationParams(density = 0.15f), bufSparse)
        snow.render(cloud, 2.5, AnimationParams(density = 0.85f), bufDense)
        fun litCount(buf: RgbBuffer): Int = (0 until buf.ledCount).count { i ->
            buf.getRed(i) + buf.getGreen(i) + buf.getBlue(i) > 0
        }

        val sparseLit = litCount(bufSparse)
        val denseLit = litCount(bufDense)
        assertTrue("Expected < 20% lit at 0.15 density, got $sparseLit", sparseLit < 100)
        assertTrue(
            "Expected denser snow at 0.85 ($denseLit) than 0.15 ($sparseLit)",
            denseLit > sparseLit
        )

        val fire = AnimationRegistry.byId("volumetric_fire")
        val fireBuf = RgbBuffer(500)
        fire.render(cloud, 1.5, AnimationParams(density = 0.35f), fireBuf)
        val bottomBright =
            (0 until 125).sumOf { i ->
                fireBuf.getRed(i) + fireBuf.getGreen(i) + fireBuf.getBlue(i)
            } / 125.0
        val topLitCount =
            (375 until 500).count { i ->
                fireBuf.getRed(i) + fireBuf.getGreen(i) + fireBuf.getBlue(i) > 20
            }
        assertTrue("Expected bright base flames, avg sum=$bottomBright", bottomBright > 120.0)
        assertTrue("Expected top 25% mostly dark, got $topLitCount lit", topLitCount < 15)
    }

    @Test
    fun fireworksRespectsMaxSizeFrequencyAndFadeWithSize() {
        val cloud = makeSampleCloud(500)
        val fireworks = AnimationRegistry.byId("fireworks_3d")
        val bufSmall = RgbBuffer(500)
        val bufLarge = RgbBuffer(500)

        fun totalRgb(buf: RgbBuffer): Long = (0 until buf.ledCount).sumOf { i ->
            (buf.getRed(i) + buf.getGreen(i) + buf.getBlue(i)).toLong()
        }

        fun litCount(buf: RgbBuffer, thresh: Int = 15): Int = (0 until buf.ledCount).count { i ->
            buf.getRed(i) + buf.getGreen(i) + buf.getBlue(i) > thresh
        }

        // 1. Max firework size bounds spatial spread across frames.
        var smallLitSum = 0
        var largeLitSum = 0
        for (step in 1..20) {
            val t = step * 0.15
            fireworks.render(
                cloud,
                t,
                AnimationParams(fireworkMaxSize = 0.15f, fireworkFrequency = 2.0f),
                bufSmall
            )
            fireworks.render(
                cloud,
                t,
                AnimationParams(fireworkMaxSize = 1.0f, fireworkFrequency = 2.0f),
                bufLarge
            )
            smallLitSum += litCount(bufSmall)
            largeLitSum += litCount(bufLarge)
        }
        assertTrue(
            "Expected large max size ($largeLitSum) to light far more LEDs than small ($smallLitSum)",
            largeLitSum > smallLitSum * 2
        )

        // 2. Higher frequency spawns more concurrent bursts and total lit LEDs.
        var lowFreqLit = 0
        var highFreqLit = 0
        for (step in 1..20) {
            val t = step * 0.2
            fireworks.render(
                cloud,
                t,
                AnimationParams(fireworkMaxSize = 0.45f, fireworkFrequency = 0.4f),
                bufSmall
            )
            fireworks.render(
                cloud,
                t,
                AnimationParams(fireworkMaxSize = 0.45f, fireworkFrequency = 4.5f),
                bufLarge
            )
            lowFreqLit += litCount(bufSmall)
            highFreqLit += litCount(bufLarge)
        }
        assertTrue(
            "Expected high frequency ($highFreqLit) > 2x low frequency ($lowFreqLit)",
            highFreqLit > lowFreqLit * 2
        )

        // 3. Fade brightness as it grows: bright when small/young, much dimmer late vs steady mode.
        val bufFade = RgbBuffer(500)
        val bufSteady = RgbBuffer(500)
        var maxRatioFadeOverSteady = 0.0
        var minRatioFadeOverSteady = Double.MAX_VALUE
        for (step in 0..80) {
            val t = step * 0.05
            val base =
                AnimationParams(
                    speed = 1.0f,
                    fireworkMaxSize = 0.70f,
                    fireworkFrequency = 0.3f
                )
            fireworks.render(cloud, t, base.copy(fireworkFadeWithSize = true), bufFade)
            fireworks.render(cloud, t, base.copy(fireworkFadeWithSize = false), bufSteady)
            val fSum = totalRgb(bufFade)
            val sSum = totalRgb(bufSteady)
            if (sSum > 1000) {
                val ratio = fSum.toDouble() / sSum.toDouble()
                if (ratio > maxRatioFadeOverSteady) maxRatioFadeOverSteady = ratio
                if (ratio < minRatioFadeOverSteady) minRatioFadeOverSteady = ratio
            }
        }
        assertTrue(
            "Expected fade-with-size to start bright when small (maxRatio=$maxRatioFadeOverSteady)",
            maxRatioFadeOverSteady >= 1.15
        )
        assertTrue(
            "Expected fade-with-size to dim strongly as burst grows (minRatio=$minRatioFadeOverSteady)",
            minRatioFadeOverSteady < 0.25
        )

        // 4. Performance check at maximum frequency (5.0 /s).
        val maxFreqParams = AnimationParams(fireworkFrequency = 5.0f, fireworkMaxSize = 0.8f)
        repeat(50) { f -> fireworks.render(cloud, f * 0.016, maxFreqParams, bufLarge) }
        val t0 = System.nanoTime()
        val iterations = 400
        for (f in 0 until iterations) {
            fireworks.render(cloud, f * 0.016, maxFreqParams, bufLarge)
        }
        val perFrameMs = (System.nanoTime() - t0) / 1_000_000.0 / iterations
        assertTrue(
            "High-freq fireworks took ${perFrameMs}ms/frame (>= 2.0ms)",
            perFrameMs < 2.0
        )
    }
}
