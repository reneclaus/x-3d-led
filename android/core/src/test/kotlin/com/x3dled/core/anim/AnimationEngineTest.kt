package com.x3dled.core.anim

import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.recon.TreeNormalizer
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
}
