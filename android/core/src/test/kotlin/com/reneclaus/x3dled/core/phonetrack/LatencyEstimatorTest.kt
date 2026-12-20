package com.reneclaus.x3dled.core.phonetrack

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyEstimatorTest {
    /**
     * A beam sweeping over LEDs that also dims as the phone walks closer (the spots brighten):
     * a cross-LED correlation favored long latencies here; per-LED changes against the others
     * find the true one.
     */
    @Test
    fun findsTheLatencyDespiteMotionAndExposureSteps() {
        for (trueMs in listOf(30, 60, 95)) {
            val est = LatencyEstimator()
            val ledCount = 300
            val shown = ListShownFrames()
            val rnd = Random(trueMs)
            val frameNs = 16_666_667L
            val t0 = 1_000_000_000L
            fun beamAt(i: Int, k: Int) = (k / 3 + i * 7) % 40 < 6
            fun level(i: Int, k: Int, frames: Int) = if (beamAt(i, k)) (220 - 60 * k / frames) else 16
            val frames = 900
            for (k in 0 until frames) {
                shown.add(t0 + k * frameNs, ByteArray(ledCount * 3) { j -> if (j % 3 == 2) level(j / 3, k, frames).toByte() else 0 })
            }
            var gain = 1.0
            for (k in 30 until frames) {
                val t = t0 + k * frameNs + 3_000_000L
                if (k % 25 == 0) gain *= if (rnd.nextBoolean()) 0.7 else 1.4
                val leds = (0 until ledCount).filter { rnd.nextDouble() < 0.8 }.toIntArray()
                val peak = FloatArray(leds.size) { j ->
                    val l = shown.levelAt(t - trueMs * 1_000_000L, leds[j])
                    val closer = 1.0 + 0.6 * k / frames
                    (l * gain * closer * 0.9 * (1 + 0.02 * rnd.nextDouble()) + 3).toFloat().coerceAtMost(240f)
                }
                est.learn(shown, ledCount, leds, peak, LongArray(leds.size) { t }, leds.size)
            }
            assertEquals("true latency $trueMs ms", trueMs.toDouble(), est.latencyNs / 1e6, 10.0)
        }
    }
}
