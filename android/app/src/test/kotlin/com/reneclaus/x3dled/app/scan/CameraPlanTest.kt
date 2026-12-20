package com.reneclaus.x3dled.app.scan

import android.hardware.camera2.CameraMetadata
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraPlanTest {
    private val frame60 = 1_000_000_000L / 60
    private val frame30 = 1_000_000_000L / 30

    /** About what a Pixel 8a's main camera reports. */
    private val pixel = CameraCaps(
        manualSensor = true,
        exposureRangeNs = 13_000L..680_000_000_000L,
        isoRange = 50..6400,
        streams = listOf(
            StreamOption(4000, 3000, frame30),
            StreamOption(1920, 1080, frame60),
            StreamOption(1280, 720, frame60),
            StreamOption(640, 480, frame60)
        ),
        aeFpsRanges = listOf(15..30, 30..30, 15..60, 60..60),
        aeCompensationRange = -12..12,
        awbModes = setOf(CameraMetadata.CONTROL_AWB_MODE_AUTO, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
        awbLock = true,
        afModes = setOf(CameraMetadata.CONTROL_AF_MODE_OFF, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO),
        oisModes = setOf(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON),
        videoStabilizationModes = setOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
        edgeModes = setOf(CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST),
        noiseReductionModes = setOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST),
        realtimeTimestamps = true,
        lensCalibration = true
    )
    private val want = ColorScanSettings()

    @Test
    fun aCapableCameraGetsTheSettingsAskedForWithoutWarnings() {
        val p = CameraPlan.resolve(pixel, want)
        assertEquals(want, p.settings)
        assertTrue(p.warnings.toString(), p.warnings.isEmpty())
        assertTrue(p.manualExposure)
        assertEquals(60..60, p.aeFpsRange)
        assertEquals(CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, p.awbMode)
        assertFalse(p.lockAwbAtStart)
        assertEquals(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO, p.afMode)
        assertTrue(p.oisOff && p.videoStabilizationOff && p.edgeOff && p.noiseReductionFast)
    }

    @Test
    fun withoutTheFrameRateAtTheSizeASmallerSizeKeepsTheRate() {
        val caps = pixel.copy(streams = pixel.streams.map { if (it.width == 1920) it.copy(minFrameNs = frame30) else it })
        val p = CameraPlan.resolve(caps, want)
        assertEquals(1280, p.settings.streamWidth)
        assertEquals(720, p.settings.streamHeight)
        assertEquals(60, p.settings.fps)
        assertTrue(p.warnings.toString(), p.warnings.single().contains("720p at 60 fps"))
    }

    @Test
    fun withoutTheFrameRateAtAnyUsableSizeTheRateDrops() {
        val caps = pixel.copy(streams = pixel.streams.map { it.copy(minFrameNs = frame30) }, aeFpsRanges = listOf(15..30, 30..30))
        val p = CameraPlan.resolve(caps, want)
        assertEquals(1920, p.settings.streamWidth)
        assertEquals(30, p.settings.fps)
        assertEquals(30..30, p.aeFpsRange)
        assertTrue(p.warnings.toString(), p.warnings.single().contains("move more slowly"))
    }

    @Test
    fun withoutStreamChoiceTheSizeStays() {
        val caps = pixel.copy(streams = pixel.streams.map { it.copy(minFrameNs = frame30) })
        val p = CameraPlan.resolve(caps, want, chooseStream = false)
        assertEquals(want.streamWidth, p.settings.streamWidth)
        assertEquals(want.fps, p.settings.fps)
    }

    @Test
    fun exposureAndIsoAreClampedToTheCamerasRange() {
        val p = CameraPlan.resolve(pixel.copy(exposureRangeNs = 4_000_000L..1_000_000_000L, isoRange = 100..800), want.copy(iso = 50))
        assertEquals(4000, p.settings.exposureUs)
        assertEquals(100, p.settings.iso)
        assertTrue(p.warnings.toString(), p.warnings.single().contains("shortest exposure is 4.0 ms"))
    }

    @Test
    fun withoutManualSensorAutoExposureRunsAtItsLowest() {
        val p = CameraPlan.resolve(pixel.copy(manualSensor = false), want)
        assertFalse(p.manualExposure)
        assertEquals(-12, p.aeCompensation)
        assertTrue(p.warnings.toString(), p.warnings.single().contains("no manual exposure"))
    }

    @Test
    fun withoutDaylightWhiteBalanceItIsLockedAtTheStart() {
        val p = CameraPlan.resolve(pixel.copy(awbModes = setOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)), want)
        assertEquals(CameraMetadata.CONTROL_AWB_MODE_AUTO, p.awbMode)
        assertTrue(p.lockAwbAtStart)
        assertTrue(p.warnings.toString(), p.warnings.isEmpty())
        val neither = CameraPlan.resolve(pixel.copy(awbModes = setOf(CameraMetadata.CONTROL_AWB_MODE_AUTO), awbLock = false), want)
        assertFalse(neither.lockAwbAtStart)
        assertTrue(neither.warnings.toString(), neither.warnings.single().contains("white balance"))
    }

    @Test
    fun noLensCalibrationIsWarnedAbout() {
        val p = CameraPlan.resolve(pixel.copy(lensCalibration = false), want)
        assertTrue(p.warnings.toString(), p.warnings.single().contains("no lens calibration"))
    }

    @Test
    fun aFixedFocusCameraLeavesFocusAlone() {
        assertNull(CameraPlan.resolve(pixel.copy(afModes = setOf(CameraMetadata.CONTROL_AF_MODE_OFF)), want).afMode)
    }
}
