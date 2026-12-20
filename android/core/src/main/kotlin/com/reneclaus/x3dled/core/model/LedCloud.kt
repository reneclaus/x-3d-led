package com.reneclaus.x3dled.core.model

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

/** A tree map: one point per LED in the tree frame (meters, z up, trunk at x = y = 0). */
@Serializable
data class LedCloud(
    val schemaVersion: Int = 1,
    val treeId: String,
    val ledCount: Int,
    val coordinateFrame: String = "NORMALIZED_TREE_METERS",
    val leds: List<LedPoint>
) {
    val measuredCount: Int
        get() = leds.count { it.status == LedStatus.MEASURED }

    val interpolatedCount: Int
        get() = leds.count { it.status == LedStatus.INTERPOLATED }

    val unseenCount: Int
        get() = leds.count { it.status == LedStatus.UNSEEN }

    /**
     * The same tree [factor] times larger: positions and radii scale about the origin (the trunk
     * axis at the foot of the lights); angles and normalized heights stay.
     */
    fun scaled(factor: Double): LedCloud =
        copy(leds = leds.map { it.copy(x = it.x * factor, y = it.y * factor, z = it.z * factor, r = it.r * factor) })

    companion object {
        val jsonFormat: Json =
            Json {
                prettyPrint = true
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}
