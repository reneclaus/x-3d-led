package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.RgbBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingVisibilityTest {
    private val n = 200
    private val cloud = LedCloud(treeId = "t", ledCount = n, leds = (0 until n).map { LedPoint(it, 0.0, 0.0, it / 100.0, status = LedStatus.MEASURED) })
    private val running = TrackingSignal(true, 1, Long.MIN_VALUE)
    private fun fixedAt(ns: Long) = TrackingSignal(true, 1, ns)
    private fun sec(s: Double) = (s * 1e9).toLong()

    private fun litCount(b: RgbBuffer) = (0 until n).count { maxOf(b.getRed(it), b.getGreen(it), b.getBlue(it)) > 0 }

    @Test
    fun doesNothingWithoutATracker() {
        val v = TrackingVisibility(TrackingVisibility.Policy(floor = 50.0))
        val b = RgbBuffer(n)
        for (t in 0..50) assertEquals(0.0, v.apply(cloud, b, 1.0, sec(t * 0.1), TrackingSignal.OFF), 0.0)
        assertEquals(0, litCount(b))
    }

    @Test
    fun floorLightsADarkFrameOnlyAndOnlyTheChosenShare() {
        val v = TrackingVisibility(TrackingVisibility.Policy(floor = 40.0, minLit = 50, share = 0.5, findLevel = 0.0, floorEaseSec = 0.0))
        val dark = RgbBuffer(n)
        v.apply(cloud, dark, 1.0, sec(0.0), fixedAt(sec(0.0)))
        assertEquals(n * 0.5, litCount(dark).toDouble(), n * 0.05)
        // A bright frame (every LED lit) is left alone.
        val bright = RgbBuffer(n).also { b -> for (i in 0 until n) b.setLed(i, 10, 200, 10) }
        val before = bright.bytes.copyOf()
        v.apply(cloud, bright, 1.0, sec(0.1), fixedAt(sec(0.1)))
        assertTrue(before.contentEquals(bright.bytes))
    }

    @Test
    fun weightAndTintAreTheAnimations() {
        val v = TrackingVisibility(TrackingVisibility.Policy(floor = 60.0, findLevel = 0.0, floorEaseSec = 0.0))
        val b = RgbBuffer(n)
        v.apply(cloud, b, 1.0, sec(0.0), fixedAt(sec(0.0)), weight = { if (it < 100) 0.0 else 1.0 }, tint = { 0xFF0000 })
        for (i in 0 until 100) assertEquals(0, b.getRed(i))
        for (i in 100 until n) {
            assertTrue(b.getRed(i) in 59..61)
            assertEquals(0, b.getGreen(i))
        }
    }

    @Test
    fun findGlowRisesUntilTheFirstFixThenFalls() {
        val v = TrackingVisibility(TrackingVisibility.Policy(findLevel = 100.0, firstDelaySec = 1.0, firstRiseRate = 0.5))
        var level = 0.0
        for (k in 0..30) level = v.level(sec(k * 0.1), running)
        // 3 s in: 1 s delay, then 2 s at 0.5/s.
        assertEquals(1.0, level, 0.05)
        val b = RgbBuffer(n)
        v.apply(cloud, b, 0.5, sec(3.0), running)
        assertTrue("glow at full ramp, half brightness: ${b.getRed(0)}", b.getRed(0) in 49..51)
        // A fix at 3.1 s: it falls at 1/s.
        for (k in 31..40) level = v.level(sec(k * 0.1), fixedAt(sec(k * 0.1)))
        assertTrue("falls after a fix: $level", level < 0.2)
    }

    @Test
    fun aNewTrackerSessionStartsTheRampAgain() {
        val v = TrackingVisibility(TrackingVisibility.Policy(firstDelaySec = 0.5, firstRiseRate = 1.0))
        for (k in 0..20) v.level(sec(k * 0.1), running)
        assertTrue(v.level(sec(2.0), running) > 0.9)
        val next = TrackingSignal(true, 2, Long.MIN_VALUE)
        assertEquals(0.0, v.level(sec(2.1), next), 1e-9)
    }
}
