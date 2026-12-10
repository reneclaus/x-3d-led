package com.x3dled.core.colorscan

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorCodePatternTest {
    private val colors = ColorLevels(level = 100, redGain = 1.0, greenGain = 0.5, blueGain = 1.0)

    private fun gen() = ColorCodePattern(600, seed = 7L, colors = colors)

    @Test
    fun codeIsDeterministicAlwaysLitAndBalanced() {
        val a = ByteArray(1800)
        val b = ByteArray(1800)
        val g1 = gen()
        val g2 = gen()
        val counts = IntArray(5)
        for (step in 0L until 50L) {
            g1.renderCode(step, a)
            g2.renderCode(step, b)
            assertArrayEquals(a, b)
            for (s in g1.symbols) counts[s.toInt()]++
        }
        assertEquals("the code never switches an LED off", 0, counts[0])
        assertEquals(0, counts[4])
        val total = 600 * 50
        for (k in 1..3) assertTrue("balanced $k", counts[k] in (total / 3 - 600)..(total / 3 + 600))
    }

    @Test
    fun driveStatesDarkenOrDimLeds() {
        val out = ByteArray(1800)
        val full = ByteArray(1800)
        val g = gen()
        gen().renderCode(5L, full)
        val states = ByteArray(600) {
            when {
                it >= 300 -> ColorCodePattern.FULL
                it % 4 == 0 -> ColorCodePattern.DIM
                else -> ColorCodePattern.OFF
            }
        }
        g.renderCode(5L, out, states, dimLevel = 0.4)
        for (i in 0 until 600) {
            val v = IntArray(3) { out[i * 3 + it].toInt() and 0xFF }.sum()
            val f = IntArray(3) { full[i * 3 + it].toInt() and 0xFF }.sum()
            when (states[i]) {
                ColorCodePattern.OFF -> {
                    assertEquals("LED $i", 0, v)
                    assertEquals("LED $i", 0, g.symbols[i].toInt())
                }
                ColorCodePattern.DIM -> {
                    assertEquals("LED $i", Math.round(0.4 * f).toInt(), v)
                    assertTrue("LED $i keeps its symbol", g.symbols[i] in 1..3)
                }
                else -> assertEquals("LED $i", f, v)
            }
        }
    }

    @Test
    fun symbolsMapToConfiguredLevels() {
        val out = ByteArray(1800)
        val g = gen()
        g.renderCode(3L, out)
        for (i in 0 until 600) {
            val rgb = Triple(out[i * 3].toInt() and 0xFF, out[i * 3 + 1].toInt() and 0xFF, out[i * 3 + 2].toInt() and 0xFF)
            when (g.symbols[i].toInt()) {
                1 -> assertEquals(Triple(100, 0, 0), rgb)
                2 -> assertEquals(Triple(0, 50, 0), rgb)
                3 -> assertEquals(Triple(0, 0, 100), rgb)
                else -> error("unexpected symbol")
            }
        }
        g.renderSolid(white = true, out)
        assertEquals(Triple(75, 38, 75), Triple(out[0].toInt() and 0xFF, out[1].toInt() and 0xFF, out[2].toInt() and 0xFF))
        g.renderSolid(white = false, out)
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test
    fun takeFilesRoundTrip() {
        val f = File.createTempFile("blobs", ".bin")
        val w = File.createTempFile("wled", ".bin")
        try {
            TakeIo.BlobWriter(f, 1920, 1080).use { out ->
                out.write(123L, 0, 2, 5, 1.5f, FloatArray(2 * TakeIo.FLOATS_PER_BLOB) { it.toFloat() })
                out.write(456L, 1, 0, 0, 0.7f, FloatArray(0))
            }
            val (dims, frames) = TakeIo.readBlobs(ByteArrayInputStream(f.readBytes()))
            assertEquals(listOf(1920, 1080, TakeIo.FLOATS_PER_BLOB), listOf(dims[1], dims[2], dims[3]))
            assertEquals(2, frames.size)
            assertEquals(123L, frames[0].timestampNs)
            assertEquals(5, frames[0].nDetected)
            val last = 2 * TakeIo.FLOATS_PER_BLOB - 1
            assertEquals(last.toFloat(), frames[0].blobs[last], 0f)
            assertEquals(456L, frames[1].timestampNs)
            assertEquals(0, frames[1].blobs.size)

            val rgb = ByteArray(9).also { ColorCodePattern(3, 7L, colors).renderCode(0L, it) }
            TakeIo.WledWriter(w, 3).use { out -> out.write(10L, 11L, 0L, 30.0, rgb) }
            assertEquals(16 + 40 + 9, w.length().toInt())
        } finally {
            f.delete()
            w.delete()
        }
    }
}
