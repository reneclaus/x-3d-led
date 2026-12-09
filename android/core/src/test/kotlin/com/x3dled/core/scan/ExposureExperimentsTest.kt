package com.x3dled.core.scan

import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ShortExposureFrameMeta
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Tests for the exposure experiments (DECISIONS.md 6.19). */
class ExposureExperimentsTest {
    @Test
    fun classifiesEveryLiveFlashColor() {
        assertEquals(
            LedColorClass.ORANGE,
            LedColorClass.classify(LiveLedState.TARGET_UNSEEN.activeRgb)
        )
        assertEquals(
            LedColorClass.MAGENTA,
            LedColorClass.classify(LiveLedState.TARGET_PARTIAL.activeRgb)
        )
        assertEquals(
            LedColorClass.GREEN,
            LedColorClass.classify(LiveLedState.TARGET_LOCKED.activeRgb)
        )
        assertEquals(
            LedColorClass.GREEN,
            LedColorClass.classify(LiveLedState.DRIFT_ANCHOR.activeRgb)
        )
        assertEquals(
            LedColorClass.WHITE,
            LedColorClass.classify(LiveLedState.ANCHOR_NEEDED.activeRgb)
        )
        assertEquals(
            LedColorClass.WHITE,
            LedColorClass.classify(LiveLedState.ANCHOR_LOCKED.activeRgb)
        )
        assertEquals(LedColorClass.WHITE, LedColorClass.classify(0xFFFFFF))
        assertNull(LedColorClass.classify(0x000000))
    }

    @Test
    fun capsScaleOnlyColorsBrighterThanTheCap() {
        val caps = BrightnessCaps(mapOf(LedColorClass.ORANGE to 0.5, LedColorClass.WHITE to 0.25))
        assertEquals(0x80380C, caps.apply(0xFF7018))
        // Gray 0x68 is 41% of white: above a 25% cap, so scaled to 25% of white.
        assertEquals(0x404040, caps.apply(0x686868))
        // Unknown hue and uncapped classes pass through.
        assertEquals(0x18B818, caps.apply(0x18B818))
        assertEquals(0x240030, caps.apply(0x240030))
        // Below the cap: unchanged.
        assertEquals(0x303030, caps.apply(0x303030))
        // Dim channels never round to zero.
        val tiny = BrightnessCaps(mapOf(LedColorClass.ORANGE to 0.06)).apply(0xFF7018)
        assertTrue(tiny and 0xFF > 0)
        assertEquals(BrightnessCaps.colorAt(LedColorClass.ORANGE, 1.0), 0xFF7018)
    }

    @Test
    fun litSubsetIsDistinctAndSpread() {
        val subset = LedBrightnessCalibrator.litSubset(600, 37)
        assertEquals(37, subset.size)
        assertEquals(37, subset.toSet().size)
        assertTrue(subset.all { it in 0 until 600 })
        assertEquals(240, CalibrationDensity.DENSE.litCount(1000))
        assertEquals(37, CalibrationDensity.SPARSE.litCount(600))
        assertEquals(4, CalibrationDensity.SPARSE.litCount(4))
    }

    @Test
    fun measureCountsLedsButNotStaticLamps() {
        val w = 160
        val h = 120
        val leds = listOf(20 to 20, 60 to 30, 100 to 50, 140 to 90, 40 to 100)
        val lamp = 80 to 80
        fun frame(ledPeak: Int?): GrayscaleFrame {
            val luma = ByteArray(w * h) { 20 }
            fun splat(cx: Int, cy: Int, peak: Int) {
                for (y in cy - 4..cy + 4) {
                    for (x in cx - 4..cx + 4) {
                        val d2 = ((x - cx) * (x - cx) + (y - cy) * (y - cy)).toDouble()
                        val v = (20 + (peak - 20) * exp(-d2 / 3.0)).toInt().coerceIn(0, 255)
                        val i = y * w + x
                        if (v > (luma[i].toInt() and 0xFF)) luma[i] = v.toByte()
                    }
                }
            }
            splat(lamp.first, lamp.second, 255)
            if (ledPeak != null) for ((x, y) in leds) splat(x, y, ledPeak)
            return GrayscaleFrame(w, h, luma)
        }
        val off = listOf(frame(null), frame(null))

        val saturated = LedBrightnessCalibrator.measure(List(3) { frame(400) }, off)
        assertNotNull(saturated)
        assertEquals(leds.size, saturated!!.blobCount)
        assertEquals(1.0, saturated.saturatedFraction, 1e-9)
        assertEquals(
            LedBrightnessCalibrator.Outcome.SATURATED,
            LedBrightnessCalibrator.evaluate(saturated, null)
        )

        val ok = LedBrightnessCalibrator.measure(List(3) { frame(150) }, off)
        assertEquals(leds.size, ok!!.blobCount)
        assertEquals(0.0, ok.saturatedFraction, 1e-9)
        assertEquals(150.0, ok.p90PeakLuma, 1.0)
        assertEquals(LedBrightnessCalibrator.Outcome.PASS, LedBrightnessCalibrator.evaluate(ok, 5))
        assertEquals(
            LedBrightnessCalibrator.Outcome.TOO_DIM,
            LedBrightnessCalibrator.evaluate(ok, 20)
        )

        assertNull(LedBrightnessCalibrator.measure(emptyList(), off))
        assertEquals(
            LedBrightnessCalibrator.Outcome.NO_DATA,
            LedBrightnessCalibrator.evaluate(null, null)
        )
    }

    @Test
    fun levelSearchFindsBrightestUnsaturatedLevel() {
        // Simulated LED: raw peak = 400 * level, saturated above 240.
        val search = LedBrightnessCalibrator.LevelSearch()
        val tried = ArrayList<Double>()
        while (true) {
            val level = search.nextLevel() ?: break
            tried.add(level)
            val outcome =
                if (400 * level > 240) {
                    LedBrightnessCalibrator.Outcome.SATURATED
                } else {
                    LedBrightnessCalibrator.Outcome.PASS
                }
            search.record(outcome, 20)
        }
        assertEquals(0.5, search.resultLevel, 1e-9)
        assertTrue(search.conclusive)
        assertTrue(tried.size <= 5, "tried $tried")
        assertEquals(1.0, tried.first(), 1e-9)
    }

    @Test
    fun levelSearchStopsWhenLedsAreNotVisible() {
        val search = LedBrightnessCalibrator.LevelSearch()
        search.record(LedBrightnessCalibrator.Outcome.NO_DATA, 0)
        assertTrue(search.isDone)
        assertFalse(search.conclusive)
        assertEquals(1.0, search.resultLevel, 1e-9)
    }

    @Test
    fun levelSearchPrefersVisibleOverInvisible() {
        // Saturates at every level down to 0.18, invisible below that.
        val search = LedBrightnessCalibrator.LevelSearch()
        while (true) {
            val level = search.nextLevel() ?: break
            val outcome =
                if (level >= 0.18) {
                    LedBrightnessCalibrator.Outcome.SATURATED
                } else {
                    LedBrightnessCalibrator.Outcome.TOO_DIM
                }
            search.record(outcome, 20)
        }
        assertEquals(0.18, search.resultLevel, 1e-9)
    }

    @Test
    fun combineLevelsTakesLowestConclusiveDensity() {
        fun searchResult(passAt: Double?): LedBrightnessCalibrator.LevelSearch {
            val s = LedBrightnessCalibrator.LevelSearch()
            while (true) {
                val level = s.nextLevel() ?: break
                val outcome =
                    when {
                        passAt == null -> LedBrightnessCalibrator.Outcome.NO_DATA
                        level <= passAt -> LedBrightnessCalibrator.Outcome.PASS
                        else -> LedBrightnessCalibrator.Outcome.SATURATED
                    }
                s.record(outcome, 20)
            }
            return s
        }
        val levels =
            LedBrightnessCalibrator.combineLevels(
                mapOf(
                    (LedColorClass.ORANGE to CalibrationDensity.SPARSE) to searchResult(0.35),
                    (LedColorClass.ORANGE to CalibrationDensity.DENSE) to searchResult(0.7),
                    (LedColorClass.GREEN to CalibrationDensity.SPARSE) to searchResult(null),
                    (LedColorClass.GREEN to CalibrationDensity.DENSE) to searchResult(0.5)
                )
            )
        assertEquals(0.35, levels[LedColorClass.ORANGE]!!, 1e-9)
        assertEquals(0.5, levels[LedColorClass.GREEN]!!, 1e-9)
        assertEquals(1.0, levels[LedColorClass.WHITE]!!, 1e-9)
    }

    @Test
    fun shortExposurePosesAreInterpolatedBetweenTrackedFrames() {
        fun yaw(angle: Double, x: Double): CameraPose =
            CameraPose(x, 0.0, 1.0, 0.0, 0.0, sin(angle / 2), cos(angle / 2))
        val ar =
            listOf(
                ScanFrameMeta(0, 0.0, yaw(0.0, 0.0), "a"),
                ScanFrameMeta(1, 66.0, yaw(PI / 6, 0.6), "b"),
                ScanFrameMeta(2, 500.0, yaw(0.0, 1.0), "c")
            )
        fun short(i: Int, t: Double) = ShortExposureFrameMeta(
            index = i,
            timestampMs = t,
            sensorTimestampNs = 0L,
            imagePath = "s$i",
            burstId = 0,
            burstIndex = 0,
            evStops = 2.0,
            requestedExposureTimeNs = 1L,
            requestedSensitivityIso = 100,
            referenceExposureTimeNs = 4L,
            referenceSensitivityIso = 100
        )
        val out = ShortExposurePoses.attach(
            ar,
            listOf(short(0, 33.0), short(1, 300.0), short(2, 520.0))
        )

        val mid = out[0].pose!!
        assertTrue(out[0].poseInterpolated)
        assertEquals(0.3, mid.tx, 1e-9)
        val expected = Quaternion(0.0, 0.0, sin(PI / 24), cos(PI / 24))
        assertEquals(expected.qz, mid.qz, 1e-9)
        assertEquals(expected.qw, mid.qw, 1e-9)

        // 434 ms gap: too wide to interpolate, and no frame within 40 ms.
        assertNull(out[1].pose)
        // Past the end but within 40 ms of the last frame: nearest pose.
        assertFalse(out[2].poseInterpolated)
        assertTrue(abs(out[2].pose!!.tx - 1.0) < 1e-12)
    }
}
