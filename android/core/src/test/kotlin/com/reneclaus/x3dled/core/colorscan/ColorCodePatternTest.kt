package com.reneclaus.x3dled.core.colorscan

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
    fun driveStatesDarkenLeds() {
        val out = ByteArray(1800)
        val g = gen()
        val states = ByteArray(600) { if (it >= 300) ColorCodePattern.FULL else ColorCodePattern.OFF }
        g.renderCode(5L, out, states)
        for (i in 0 until 600) {
            val v = IntArray(3) { out[i * 3 + it].toInt() and 0xFF }.sum()
            if (states[i] == ColorCodePattern.OFF) {
                assertEquals("LED $i", 0, v)
                assertEquals("LED $i", 0, g.symbols[i].toInt())
            } else {
                assertTrue("LED $i", v > 0 && g.symbols[i] in 1..3)
            }
        }
    }

    /** Symbols (0..3) of [steps] consecutive steps per LED. */
    private fun codes(g: ColorCodePattern, steps: Int, states: ByteArray? = null, from: Long = 0L): Array<ByteArray> {
        val out = ByteArray(1800)
        val c = Array(600) { ByteArray(steps) }
        for (s in 0 until steps) {
            g.renderCode(from + s, out, states)
            for (i in 0 until 600) c[i][s] = g.symbols[i]
        }
        return c
    }

    /** Fewest differing steps between two of [leds] over any 11 consecutive steps of [c]. */
    private fun minDistance(c: Array<ByteArray>, leds: List<Int>): Int {
        var best = Int.MAX_VALUE
        for (w0 in 0..c[0].size - 11) {
            for (a in leds.indices) for (b in a + 1 until leds.size) {
                var d = 0
                for (s in w0 until w0 + 11) if (c[leds[a]][s] != c[leds[b]][s]) d++
                best = minOf(best, d)
            }
        }
        return best
    }

    @Test
    fun golayCodesAreFiveApartAndDualCodesSix() {
        val all = (0 until TernaryGolay.WORDS).map { TernaryGolay.word(it) }
        fun dist(a: ByteArray, b: ByteArray) = a.indices.count { a[it] != b[it] }
        assertEquals(5, all.indices.minOf { i -> if (i == 0) 99 else dist(all[0], all[i]) }) // linear: weights
        assertEquals(243, TernaryGolay.dualWords.size)
        assertEquals(6, TernaryGolay.dualWords.filter { it != 0 }.minOf { dist(all[0], all[it]) })
        // cyclic: every rotation of a word is a word
        val set = all.map { it.toList() }.toHashSet()
        for (w in all.take(50)) assertTrue(set.contains((w.toList().drop(1) + w[0])))
    }

    @Test
    fun anyElevenStepsTellLedsApart() {
        val g = gen()
        assertEquals(ColorCodePattern.CODE_GOLAY, g.scheme)
        val c = codes(g, 21, from = 1000L)
        assertTrue(minDistance(c, (0 until 600).toList()) >= 5)
        // A track decoded a step late does not look like another LED: the per-step color
        // permutation breaks the code's cyclic shifts.
        var close = 0
        for (i in 0 until 600) for (j in 0 until 600) {
            if ((0 until 16).count { c[i][it] == c[j][it + 1] } >= 14) close++
        }
        assertEquals(0, close)
        val counts = IntArray(4)
        for (row in c) for (s in row) counts[s.toInt()]++
        for (k in 1..3) assertTrue("balanced $k: ${counts.toList()}", counts[k] in 3800..4600)
    }

    @Test
    fun fewLitLedsMoveToTheDualCode() {
        val g = gen()
        val lit = (0 until 600).filter { it % 3 == 0 }
        val states = ByteArray(600) { if (it % 3 == 0) ColorCodePattern.FULL else ColorCodePattern.OFF }
        codes(g, 3)
        assertTrue(!g.dualCode)
        val c = codes(g, 21, states, from = 3L)
        assertTrue(g.dualCode)
        assertTrue(minDistance(c, lit) >= 6)
        for (i in 0 until 600) if (i % 3 != 0) assertTrue(c[i].all { it.toInt() == 0 })
        // an LED lit again gets an unused word
        val again = states.copyOf().also { it[1] = ColorCodePattern.FULL }
        val c2 = codes(g, 21, again, from = 30L)
        assertTrue(minDistance(c2, lit + 1) >= 5)
    }

    @Test
    fun moreLedsThanGolayWordsUseTheRandomCode() {
        assertEquals(ColorCodePattern.CODE_RANDOM, ColorCodePattern(800, 7L, colors).scheme)
        assertEquals(ColorCodePattern.CODE_RANDOM, ColorCodePattern(600, 7L, colors, ColorCodePattern.CODE_RANDOM).scheme)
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
