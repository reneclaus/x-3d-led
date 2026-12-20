package com.reneclaus.x3dled.core.phonetrack

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class QuantilesTest {
    @Test
    fun selectionMatchesSorting() {
        val rnd = Random(3)
        for (n in listOf(1, 2, 3, 4, 7, 10, 33, 160)) {
            repeat(50) {
                val v = DoubleArray(n) { if (rnd.nextInt(4) == 0) rnd.nextInt(5).toDouble() else rnd.nextDouble() }
                val sorted = v.copyOf().also { it.sort() }
                val out = DoubleArray(3)
                PassiveLocalizer.quantiles(v, out)
                assertEquals("n=$n p10", PassiveLocalizer.pct(sorted, 0.1), out[0], 1e-12)
                assertEquals("n=$n p50", PassiveLocalizer.pct(sorted, 0.5), out[1], 1e-12)
                assertEquals("n=$n p90", PassiveLocalizer.pct(sorted, 0.9), out[2], 1e-12)
            }
        }
    }
}
