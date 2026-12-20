package com.reneclaus.x3dled.app.scan

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings
import kotlin.math.abs

/** An output size and the shortest frame time the camera gives it (ns; 0 when unknown). */
data class StreamOption(val width: Int, val height: Int, val minFrameNs: Long)

/**
 * What the camera offers for the scan, as plain values ([of] reads them from its
 * characteristics), for [CameraPlan.resolve].
 */
data class CameraCaps(
    val manualSensor: Boolean,
    val exposureRangeNs: LongRange?,
    val isoRange: IntRange?,
    val streams: List<StreamOption>,
    val aeFpsRanges: List<IntRange>,
    val aeCompensationRange: IntRange?,
    val awbModes: Set<Int>,
    val awbLock: Boolean,
    val afModes: Set<Int>,
    val oisModes: Set<Int>,
    val videoStabilizationModes: Set<Int>,
    val edgeModes: Set<Int>,
    val noiseReductionModes: Set<Int>,
    /** Sensor timestamps on the elapsedRealtimeNanos clock (else assumed on System.nanoTime's). */
    val realtimeTimestamps: Boolean,
    /** The camera reports its intrinsics (LENS_INTRINSIC_CALIBRATION). */
    val lensCalibration: Boolean
) {
    companion object {
        fun of(ch: CameraCharacteristics): CameraCaps {
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val streams =
                map?.getOutputSizes(SurfaceTexture::class.java)?.map { s ->
                    StreamOption(s.width, s.height, runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, s) }.getOrDefault(0L))
                }.orEmpty()
            fun ints(key: CameraCharacteristics.Key<IntArray>) = ch.get(key)?.toSet().orEmpty()
            return CameraCaps(
                manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
                exposureRangeNs = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { it.lower..it.upper },
                isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower..it.upper },
                streams = streams,
                aeFpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.map { it.lower..it.upper }.orEmpty(),
                aeCompensationRange = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { it.lower..it.upper },
                awbModes = ints(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES),
                awbLock = ch.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
                afModes = ints(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                oisModes = ints(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                videoStabilizationModes = ints(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                edgeModes = ints(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
                noiseReductionModes = ints(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                realtimeTimestamps = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
                lensCalibration = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) != null
            )
        }
    }
}

/**
 * How the camera is driven for the scan (DECISIONS.md S1): the settings asked for where the
 * camera offers them, else the nearest it does, with a warning for the scan page per fallback
 * that may cost LEDs ([resolve]).
 */
data class CameraPlan(
    /** The settings to use: stream size, frame rate, exposure and ISO as the camera allows. */
    val settings: ColorScanSettings,
    /** Manual exposure and ISO; without it auto exposure runs at its lowest compensation. */
    val manualExposure: Boolean,
    val aeCompensation: Int,
    val aeFpsRange: IntRange?,
    val awbMode: Int,
    /** Lock the white balance once the scan starts (auto white balance only). */
    val lockAwbAtStart: Boolean,
    /** Null: leave the default (a fixed-focus camera). */
    val afMode: Int?,
    val oisOff: Boolean,
    val videoStabilizationOff: Boolean,
    val edgeOff: Boolean,
    val noiseReductionFast: Boolean,
    val warnings: List<String>
) {
    companion object {
        private const val FRAME_SLACK = 1.02

        /**
         * The plan for [desired] on a camera with [caps]. With [chooseStream] the stream size and
         * frame rate are picked too: the size asked for at its frame rate, else the largest size of
         * that aspect (no wider) that keeps the frame rate, else the size asked for (or the
         * nearest of its aspect) at the fastest rate it has. Without it they stay (the caller's
         * surface is already that size).
         */
        fun resolve(caps: CameraCaps, desired: ColorScanSettings, chooseStream: Boolean = true): CameraPlan {
            val warnings = ArrayList<String>()
            var s = desired

            if (chooseStream && caps.streams.isNotEmpty()) {
                val frameNs = 1_000_000_000L / desired.fps
                fun fast(o: StreamOption) = o.minFrameNs in 1..(frameNs * FRAME_SLACK).toLong()
                fun sameAspect(o: StreamOption) = abs(o.width.toLong() * desired.streamHeight - o.height.toLong() * desired.streamWidth) <= o.height / 50
                val asked = caps.streams.firstOrNull { it.width == desired.streamWidth && it.height == desired.streamHeight }
                val pick: StreamOption
                val fps: Int
                if (asked != null && fast(asked)) {
                    pick = asked
                    fps = desired.fps
                } else {
                    val smaller = caps.streams.filter { sameAspect(it) && it.width <= desired.streamWidth && it.width >= 640 && fast(it) }.maxByOrNull { it.width }
                    if (smaller != null) {
                        pick = smaller
                        fps = desired.fps
                    } else {
                        pick = asked ?: caps.streams.filter { sameAspect(it) && it.width <= desired.streamWidth }.maxByOrNull { it.width }
                            ?: caps.streams.minBy { abs(it.width - desired.streamWidth) }
                        fps = if (pick.minFrameNs > 0) (1e9 / pick.minFrameNs).toInt().coerceIn(1, desired.fps) else 30.coerceAtMost(desired.fps)
                    }
                }
                if (pick.width != desired.streamWidth || pick.height != desired.streamHeight || fps != desired.fps) {
                    warnings.add(
                        "The camera can't film ${desired.streamHeight}p at ${desired.fps} fps: using ${pick.height}p at $fps fps" +
                            (if (fps < desired.fps) ", so move more slowly." else ", so distant LEDs are harder to see.")
                    )
                }
                s = s.copy(streamWidth = pick.width, streamHeight = pick.height, fps = fps)
            }

            val manual = caps.manualSensor && caps.exposureRangeNs != null && caps.isoRange != null
            if (manual) {
                val wantNs = desired.exposureUs * 1000L
                val expNs = wantNs.coerceIn(caps.exposureRangeNs!!.first, caps.exposureRangeNs.last)
                val iso = desired.iso.coerceIn(caps.isoRange!!.first, caps.isoRange.last)
                if (expNs > 2 * wantNs) {
                    warnings.add("The camera's shortest exposure is ${"%.1f".format(expNs / 1e6)} ms: LEDs may smear and look too bright.")
                }
                s = s.copy(exposureUs = (expNs / 1000L).toInt(), iso = iso)
            } else {
                warnings.add("The camera has no manual exposure: LEDs may look too bright, and fewer may be found.")
            }
            val aeFps =
                caps.aeFpsRanges.firstOrNull { it.first == s.fps && it.last == s.fps }
                    ?: caps.aeFpsRanges.filter { it.last == s.fps }.maxByOrNull { it.first }
                    ?: caps.aeFpsRanges.filter { it.last >= s.fps }.minByOrNull { it.last }

            val daylight = CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT in caps.awbModes
            val afMode =
                listOf(
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                ).firstOrNull { it in caps.afModes }

            if (!daylight && !caps.awbLock) {
                warnings.add("The camera can't fix its white balance: colors may drift, and fewer LEDs may be found.")
            }
            if (!caps.lensCalibration) {
                warnings.add("The phone gives no lens calibration: a 70° view is assumed, so the tree may come out stretched or squashed.")
            }
            return CameraPlan(
                settings = s,
                manualExposure = manual,
                aeCompensation = caps.aeCompensationRange?.first ?: 0,
                aeFpsRange = aeFps,
                awbMode = if (daylight) CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT else CameraMetadata.CONTROL_AWB_MODE_AUTO,
                lockAwbAtStart = !daylight && caps.awbLock,
                afMode = afMode,
                oisOff = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF in caps.oisModes,
                videoStabilizationOff = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF in caps.videoStabilizationModes,
                edgeOff = CameraMetadata.EDGE_MODE_OFF in caps.edgeModes,
                noiseReductionFast = CameraMetadata.NOISE_REDUCTION_MODE_FAST in caps.noiseReductionModes,
                warnings = warnings
            )
        }
    }
}
