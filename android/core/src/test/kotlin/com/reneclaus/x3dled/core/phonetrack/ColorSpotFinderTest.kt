package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.exp
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorSpotFinderTest {
    private val w = 320
    private val h = 240

    private fun image(spots: List<DoubleArray>, bar: Boolean = false): ByteArray {
        val img = FloatArray(w * h * 3) { 4f }
        for (s in spots) {
            val (cx, cy, r, g, b) = s.toList()
            for (y in 0 until h) for (x in 0 until w) {
                val k = exp(-((x + 0.5 - cx) * (x + 0.5 - cx) + (y + 0.5 - cy) * (y + 0.5 - cy)) / (2 * 1.8 * 1.8)).toFloat()
                if (k < 1e-3f) continue
                val o = 3 * (y * w + x)
                img[o] += (r * k).toFloat()
                img[o + 1] += (g * k).toFloat()
                img[o + 2] += (b * k).toFloat()
            }
        }
        if (bar) {
            // A bright horizontal bar (a shelf edge, a lit branch): not a spot.
            for (y in 200..203) for (x in 40..280) for (c in 0 until 3) img[3 * (y * w + x) + c] += 150f
        }
        return ByteArray(img.size) { img[it].toInt().coerceIn(0, 255).toByte() }
    }

    @Test
    fun findsRoundSpotsWithTheirColorsAndIgnoresBars() {
        val truth =
            listOf(
                doubleArrayOf(60.3, 50.7, 40.0, 60.0, 200.0),
                doubleArrayOf(150.6, 90.2, 200.0, 40.0, 30.0),
                doubleArrayOf(240.1, 140.5, 50.0, 180.0, 40.0),
                doubleArrayOf(100.9, 160.4, 120.0, 120.0, 120.0)
            )
        val spots = ColorSpotFinder.select(ColorSpotFinder().find(image(truth, bar = true), w, h))
        assertEquals(truth.size, spots.n)
        for (t in truth) {
            val i = (0 until spots.n).minByOrNull { hypot(spots.px[it] - t[0], spots.py[it] - t[1]) }!!
            assertTrue("position", hypot(spots.px[i] - t[0], spots.py[i] - t[1]) < 0.6)
            // Color: the same chromaticity as the LED's.
            val s = spots.r[i] + spots.g[i] + spots.b[i]
            val ts = t[2] + t[3] + t[4]
            assertEquals("red share", t[2] / ts, (spots.r[i] / s).toDouble(), 0.06)
            assertEquals("green share", t[3] / ts, (spots.g[i] / s).toDouble(), 0.06)
        }
    }
}
