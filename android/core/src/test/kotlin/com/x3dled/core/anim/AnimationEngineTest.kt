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
}
