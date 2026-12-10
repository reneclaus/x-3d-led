package com.x3dled.core.lab

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LabPatternGeneratorTest {
    private val colors = LabColorLevels(level = 100, redGain = 1.0, greenGain = 0.5, blueGain = 1.0)

    private fun gen() = LabPatternGenerator(600, seed = 7L, colors = colors, subsetPeriodSec = 5.0)

    @Test
    fun codeRgbIsDeterministicAlwaysLitAndBalanced() {
        val a = ByteArray(1800)
        val b = ByteArray(1800)
        val g1 = gen()
        val g2 = gen()
        val counts = IntArray(5)
        for (step in 0L until 50L) {
            g1.render(LabLedPattern.CODE_RGB, step, step / 30.0, 1.0, a)
            g2.render(LabLedPattern.CODE_RGB, step, step / 30.0, 1.0, b)
            assertArrayEquals(a, b)
            for (s in g1.symbols) counts[s.toInt()]++
        }
        assertEquals("CODE_RGB never switches an active LED off", 0, counts[0])
        assertEquals(0, counts[4])
        val total = 600 * 50
        for (k in 1..3) assertTrue("balanced $k", counts[k] in (total / 3 - 600)..(total / 3 + 600))
    }

    @Test
    fun symbolsMapToConfiguredLevels() {
        val out = ByteArray(1800)
        val g = gen()
        g.render(LabLedPattern.CODE_RGB, 3L, 0.1, 1.0, out)
        for (i in 0 until 600) {
            val rgb = Triple(out[i * 3].toInt() and 0xFF, out[i * 3 + 1].toInt() and 0xFF, out[i * 3 + 2].toInt() and 0xFF)
            when (g.symbols[i].toInt()) {
                1 -> assertEquals(Triple(100, 0, 0), rgb)
                2 -> assertEquals(Triple(0, 50, 0), rgb)
                3 -> assertEquals(Triple(0, 0, 100), rgb)
                else -> error("unexpected symbol")
            }
        }
    }

    @Test
    fun activeFractionAndSubsetPeriod() {
        val out = ByteArray(1800)
        val g = gen()
        g.render(LabLedPattern.CODE_RGB, 0L, 1.0, 0.25, out)
        val activeA = g.symbols.map { it.toInt() != 0 }
        val n = activeA.count { it }
        assertTrue("about a quarter active, got $n", n in 110..190)
        g.render(LabLedPattern.CODE_RGB, 1L, 4.9, 0.25, out)
        assertEquals("same subset within the period", activeA, g.symbols.map { it.toInt() != 0 })
        g.render(LabLedPattern.CODE_RGB, 2L, 5.1, 0.25, out)
        assertTrue("subset redrawn next period", activeA != g.symbols.map { it.toInt() != 0 })
    }

    @Test
    fun stripTimingDrivesWholeStrip() {
        val out = ByteArray(1800)
        val g = gen()
        for (step in 0L until 16L) {
            g.render(LabLedPattern.STRIP_TIMING, step, 0.0, 0.3, out)
            val expected = LabPatternGenerator.TIMING_SEQUENCE[(step % 8).toInt()]
            assertTrue(g.symbols.all { it.toInt() == expected })
        }
    }

    @Test
    fun blobRecordRoundTrip() {
        val f = File.createTempFile("blobs", ".bin")
        try {
            LabRecordIo.BlobWriter(f, 1920, 1080).use { w ->
                w.write(123L, 0, 2, 5, LabRecordIo.FLAG_ENCODED, 1.5f, FloatArray(2 * LabRecordIo.FLOATS_PER_BLOB) { it.toFloat() })
                w.write(456L, 1, 0, 0, 0, 0.7f, FloatArray(0))
            }
            val (dims, frames) = LabRecordIo.readBlobs(ByteArrayInputStream(f.readBytes()))
            assertEquals(listOf(1920, 1080, LabRecordIo.FLOATS_PER_BLOB), listOf(dims[1], dims[2], dims[3]))
            assertEquals(2, frames.size)
            assertEquals(123L, frames[0].timestampNs)
            assertEquals(5, frames[0].nDetected)
            val last = 2 * LabRecordIo.FLOATS_PER_BLOB - 1
            assertEquals(last.toFloat(), frames[0].blobs[last], 0f)
            assertEquals(456L, frames[1].timestampNs)
            assertEquals(0, frames[1].blobs.size)
        } finally {
            f.delete()
        }
    }
}
