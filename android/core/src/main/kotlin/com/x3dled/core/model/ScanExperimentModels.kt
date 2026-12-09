package com.x3dled.core.model

import kotlinx.serialization.Serializable

/*
 * Session records for the exposure experiments (DECISIONS.md 6.19). Every field that references
 * these types is optional with an empty default, so removing an experiment means deleting its
 * record here and the matching optional field in [ScanSession].
 */

/** Which scan experiments were enabled for a recorded session. */
@Serializable
data class ScanExperimentsRecord(
    val sharedCamera: Boolean = false,
    val brightnessCalibration: Boolean = false,
    val shortExposureCapture: Boolean = false,
    val shortExposureIntervalMs: Long = 0L,
    val shortExposureEvStops: List<Double> = emptyList()
)

/** One OFF/ON measurement of the pre-scan LED brightness calibration. */
@Serializable
data class BrightnessCalibrationStep(
    val colorClass: String,
    val density: String,
    val litCount: Int,
    val level: Double,
    val rgb: Int,
    val offStartMs: Double,
    val onStartMs: Double,
    val offFrameIndices: List<Int>,
    val onFrameIndices: List<Int>,
    val blobCount: Int,
    val p50PeakLuma: Double,
    val p90PeakLuma: Double,
    val maxPeakLuma: Double,
    val saturatedFraction: Double,
    val offMeanLuma: Double,
    val onMeanLuma: Double,
    val medianExposureTimeNs: Long? = null,
    val medianSensitivityIso: Int? = null,
    val outcome: String
)

/**
 * Pre-scan LED brightness calibration result. [levels] maps each color class name to the cap
 * applied to its active flash color (fraction of the class's full-brightness base color).
 */
@Serializable
data class BrightnessCalibrationRecord(
    val syncDelayMs: Double,
    val holdMs: Int,
    val saturationLuma: Int,
    val maxSaturatedFraction: Double,
    val maxP90PeakLuma: Double,
    val levels: Map<String, Double>,
    val levelsByDensity: Map<String, Double> = emptyMap(),
    val steps: List<BrightnessCalibrationStep> = emptyList()
)

/**
 * A short-exposure frame captured with `CameraCaptureSession.capture()` alongside ARCore's own
 * frames. [pose] is interpolated from the neighbouring ARCore frames when the session is built.
 */
@Serializable
data class ShortExposureFrameMeta(
    val index: Int,
    val timestampMs: Double,
    val sensorTimestampNs: Long,
    val imagePath: String,
    val burstId: Int,
    val burstIndex: Int,
    val evStops: Double,
    val requestedExposureTimeNs: Long,
    val requestedSensitivityIso: Int,
    val referenceExposureTimeNs: Long,
    val referenceSensitivityIso: Int,
    val exposureTimeNs: Long? = null,
    val sensitivityIso: Int? = null,
    val frameDurationNs: Long? = null,
    val meanLuma: Double = 0.0,
    val pose: CameraPose? = null,
    val poseInterpolated: Boolean = false
)
