package com.x3dled.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class LedStatus {
    MEASURED,
    INTERPOLATED,
    UNSEEN
}

@Serializable
data class LedPoint(
    val index: Int,
    val x: Double,
    val y: Double,
    val z: Double,
    val r: Double = 0.0,
    val theta: Double = 0.0,
    val zNorm: Double = 0.0,
    val status: LedStatus = LedStatus.UNSEEN,
    val confidence: Double = 0.0,
    val observationCount: Int = 0,
    val reprojectionErrorPx: Double = 0.0
) {
    fun position(): Vec3 = Vec3(x, y, z)
}

@Serializable
enum class SurfaceKind {
    FLOOR,
    WALL
}

@Serializable
data class RoomPlane(val kind: SurfaceKind, val polygon: List<Vec3>)

@Serializable
data class LedCloud(
    val schemaVersion: Int = 1,
    val treeId: String,
    val ledCount: Int,
    val coordinateFrame: String = "NORMALIZED_TREE_METERS",
    val leds: List<LedPoint>,
    val roomPlanes: List<RoomPlane> = emptyList()
) {
    val measuredCount: Int
        get() = leds.count { it.status == LedStatus.MEASURED }

    val interpolatedCount: Int
        get() = leds.count { it.status == LedStatus.INTERPOLATED }

    val unseenCount: Int
        get() = leds.count { it.status == LedStatus.UNSEEN }

    companion object {
        val jsonFormat: Json =
            Json {
                prettyPrint = true
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}

@Serializable
data class CodecConfig(
    val type: String = "SPARSE_ECC_V1",
    val slotDurationMs: Int = 120,
    val codeLength: Int = 16,
    val groupCount: Int = 4,
    val calibrationSlotDurationMs: Int = 75,
    val calibrationSlotCount: Int = 24
)

@Serializable
enum class ScanPhase {
    CALIBRATION,
    ENCODING
}

@Serializable
data class WledEvent(
    val sentTimestampMs: Double,
    val slotIndex: Int,
    val phase: ScanPhase,
    val groupIndex: Int = 0,
    val cycleIndex: Int = 0
)

@Serializable
data class ScanFrameMeta(
    val frameIndex: Int,
    val timestampMs: Double,
    val pose: CameraPose,
    val imagePath: String,
    val meanLuma: Double = 0.0,
    val trackingValid: Boolean = true,
    /** Camera exposure chosen by ARCore's auto-exposure for this frame (live scans only). */
    val exposureTimeNs: Long? = null,
    val sensitivityIso: Int? = null
)

@Serializable
data class ScanSession(
    val schemaVersion: Int = 1,
    val ledCount: Int,
    val intrinsics: CameraIntrinsics,
    val codec: CodecConfig = CodecConfig(),
    val wledEvents: List<WledEvent> = emptyList(),
    val frames: List<ScanFrameMeta> = emptyList(),
    val roomPlanes: List<RoomPlane> = emptyList(),
    val cycleLedMap: Map<Int, List<Int>> = emptyMap(),
    val experiments: ScanExperimentsRecord? = null,
    val brightnessCalibration: BrightnessCalibrationRecord? = null,
    val shortExposureFrames: List<ShortExposureFrameMeta> = emptyList()
) {
    companion object {
        val jsonFormat: Json = LedCloud.jsonFormat
    }
}
