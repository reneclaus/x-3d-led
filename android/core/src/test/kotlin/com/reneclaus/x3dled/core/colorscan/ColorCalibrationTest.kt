package com.reneclaus.x3dled.core.colorscan

import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ColorCalibrationTest {
    private val fields = TakeIo.BLOB_FIELDS

    /**
     * A string and camera unlike the defaults: green much brighter than red and blue (peak grows
     * as drive^(1/2.2), saturating at 255), and chromaticities off the default model's.
     */
    private class Camera(
        val brightness: DoubleArray = doubleArrayOf(24.0, 52.0, 20.0),
        val chroma: Array<DoubleArray> = arrayOf(doubleArrayOf(0.62, 0.22), doubleArrayOf(0.20, 0.62), doubleArrayOf(0.16, 0.18)),
        val blobs: IntArray = intArrayOf(150, 150, 150)
    ) {
        val rnd = Random(3)

        fun frame(color: Int, drive: Int, fields: List<String>): Pair<FloatArray, Int> {
            val n = blobs[color] + 10
            val data = FloatArray(n * fields.size)
            for (i in 0 until n) {
                val o = i * fields.size
                fun set(name: String, v: Double) { data[o + fields.indexOf(name)] = v.toFloat() }
                if (i >= blobs[color]) {
                    // a near-white light in the room
                    set("blurPeak", 250.0)
                    set("hr", 0.34); set("hg", 0.33); set("hb", 0.33)
                    continue
                }
                val peak = (brightness[color] * drive.toDouble().pow(1 / 2.2) * (0.75 + 0.5 * rnd.nextDouble())).coerceAtMost(255.0)
                set("blurPeak", peak)
                val x = chroma[color][0] + 0.02 * (rnd.nextDouble() - 0.5)
                val y = chroma[color][1] + 0.02 * (rnd.nextDouble() - 0.5)
                set("hr", x); set("hg", y); set("hb", 1 - x - y)
                set("r", x); set("g", y); set("b", 1 - x - y)
            }
            return data to n
        }
    }

    private fun calibrate(cam: Camera, start: ColorLevels = ColorLevels()): ColorCalibration.Result {
        val cal = ColorCalibration(start, fields)
        var phases = 0
        while (true) {
            val ph = cal.phase() ?: break
            repeat(4) {
                val (data, n) = cam.frame(ph.color, ph.drive, fields)
                cal.onFrame(data, n)
            }
            cal.endPhase()
            phases++
            assertTrue(phases <= 9, "too many phases")
        }
        return cal.result()
    }

    @Test
    fun drivesEachColorToTheTargetBrightness() {
        val res = calibrate(Camera())
        assertNull(res.warning, res.warning)
        for (c in 0 until 3) assertTrue(abs(res.medianPeaks[c] / 150.0 - 1) <= 0.15, "color $c median ${res.medianPeaks[c]}")
        // green is brighter on this string: it ends up driven least
        assertTrue(res.levels.drive(1) < res.levels.drive(0) && res.levels.drive(1) < res.levels.drive(2), "${res.levels}")
    }

    @Test
    fun fitsTheColorModelToTheCamerasColors() {
        val cam = Camera()
        val model = calibrate(cam).model
        assertNotNull(model)
        for (c in 0 until 3) {
            assertEquals(cam.chroma[c][0], model!!.mu[2 * c], 0.005)
            assertEquals(cam.chroma[c][1], model.mu[2 * c + 1], 0.005)
        }
        // and the fitted model tells the colors apart
        val m = model!!.model()
        for (c in 0 until 3) assertEquals(c + 1, m.classify(cam.chroma[c][0].toFloat(), cam.chroma[c][1].toFloat(), (1 - cam.chroma[c][0] - cam.chroma[c][1]).toFloat()))
    }

    @Test
    fun cutsASaturatedColorToAThird() {
        val cal = ColorCalibration(ColorLevels(level = 250), fields)
        val cam = Camera(brightness = doubleArrayOf(60.0, 60.0, 60.0))
        val ph = cal.phase()!!
        val (data, n) = cam.frame(ph.color, ph.drive, fields)
        cal.onFrame(data, n)
        cal.endPhase()
        assertEquals(83, cal.result().levels.drive(0))
    }

    @Test
    fun tooFewBlobsKeepsTheLevelAndTheDefaultModel() {
        val res = calibrate(Camera(blobs = intArrayOf(150, 150, 5)))
        assertNull(res.model)
        assertTrue(res.warning!!.contains("blue"), res.warning)
        // blue keeps its starting drive value (110)
        assertEquals(110, res.levels.drive(2))
    }

    @Test
    fun aStringTooDimForTheCameraSaysSo() {
        val res = calibrate(Camera(brightness = doubleArrayOf(4.0, 4.0, 4.0)))
        assertTrue(res.warning!!.contains("dim"), res.warning)
        assertEquals(255, res.levels.drive(0))
    }
}
