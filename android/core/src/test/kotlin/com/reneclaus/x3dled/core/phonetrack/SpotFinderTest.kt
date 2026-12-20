package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.random.Random
import org.junit.Assert.assertTrue
import org.junit.Test

/** The spot finder keeps small round dots (LEDs) and drops edges and bars (a lit room). */
class SpotFinderTest {
    @Test
    fun findsDotsButNotBarsOrEdges() {
        val w = 320
        val h = 240
        val img = FloatArray(w * h)
        val rnd = Random(7)
        // A bright wall on the left (an edge), a few bright bars (a crib, shelves), some noise.
        for (y in 0 until h) for (x in 0 until w) {
            var v = 20f + rnd.nextFloat() * 4f
            if (x < 40) v += 120f
            if ((y / 12) % 2 == 0 && x in 200..300 && y % 12 < 3) v += 90f
            img[y * w + x] = v
        }
        // Dim LED dots: a blob about a pixel wide.
        val dots = List(25) { doubleArrayOf(50.0 + rnd.nextDouble() * 140, 10.0 + rnd.nextDouble() * 220) }
        for (d in dots) {
            for (y in 0 until h) for (x in 0 until w) {
                val r2 = (x + 0.5 - d[0]) * (x + 0.5 - d[0]) + (y + 0.5 - d[1]) * (y + 0.5 - d[1])
                if (r2 < 16) img[y * w + x] += (60 * exp(-r2 / (2 * 0.8 * 0.8))).toFloat()
            }
        }
        val spots = SpotFinder().find(img, w, h, 1)
        var onDots = 0
        var elsewhere = 0
        for (k in 0 until spots.count) {
            if (dots.any { hypot(it[0] - spots.x[k], it[1] - spots.y[k]) < 1.5 }) onDots++ else elsewhere++
        }
        assertTrue("found $onDots of ${dots.size} dots", onDots >= dots.size - 2)
        val stray = (0 until spots.count).filter { k -> dots.none { hypot(it[0] - spots.x[k], it[1] - spots.y[k]) < 1.5 } }.map { "(%.0f,%.0f)".format(spots.x[it], spots.y[it]) }
        assertTrue("$elsewhere spots on edges, bars or noise: $stray", elsewhere <= 2)
    }
}
