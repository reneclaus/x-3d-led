package com.x3dled.app.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.RoomPlane
import kotlinx.coroutines.flow.Flow

enum class TrackingHealth(val label: String) {
    TRACKING("Tracking OK"),
    INSUFFICIENT_FEATURES("Low Light / Low Features"),
    EXCESSIVE_MOTION("Move Slower"),
    PAUSED("Tracking Paused"),
    UNAVAILABLE("ARCore Unavailable")
}

data class CapturedFrame(
    val frameIndex: Int,
    val timestampMs: Double,
    val pose: CameraPose,
    val intrinsics: CameraIntrinsics,
    val image: GrayscaleFrame,
    val trackingHealth: TrackingHealth = TrackingHealth.TRACKING
)

/**
 * Abstraction supplying timestamped grayscale camera frames + 6-DoF Z-up OpenCV poses from either
 * ARCore live capture or synthetic/disk replay sessions.
 */
interface FramePoseSource {
    val frames: Flow<CapturedFrame>

    suspend fun start()

    suspend fun stop()

    fun snapshotRoomPlanes(): List<RoomPlane> = emptyList()
}
