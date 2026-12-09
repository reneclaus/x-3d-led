package com.x3dled.app.scan

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.RoomPlane
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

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
    val trackingHealth: TrackingHealth = TrackingHealth.TRACKING,
    /** Exposure ARCore's auto-exposure chose for this frame, when the camera reports it. */
    val exposureTimeNs: Long? = null,
    val sensitivityIso: Int? = null
)

/**
 * A manual short-exposure frame captured beside ARCore's stream (short-exposure experiment,
 * DECISIONS.md 6.19). It has no pose of its own; the orchestrator interpolates one later.
 */
data class ShortExposureCapture(
    val timestampMs: Double,
    val sensorTimestampNs: Long,
    val image: GrayscaleFrame,
    val burstId: Int,
    val burstIndex: Int,
    val evStops: Double,
    val requestedExposureTimeNs: Long,
    val requestedSensitivityIso: Int,
    val referenceExposureTimeNs: Long,
    val referenceSensitivityIso: Int,
    val exposureTimeNs: Long?,
    val sensitivityIso: Int?,
    val frameDurationNs: Long?
)

/**
 * Abstraction supplying timestamped grayscale camera frames + 6-DoF Z-up OpenCV poses from either
 * ARCore live capture or synthetic/disk replay sessions.
 */
interface FramePoseSource {
    val frames: Flow<CapturedFrame>

    /** Short-exposure frames, if this source captures them. */
    val shortExposureFrames: Flow<ShortExposureCapture> get() = emptyFlow()

    /** Whether frames come from ARCore in shared-camera mode (recorded in the session). */
    val usesSharedCamera: Boolean get() = false

    suspend fun start()

    suspend fun stop()

    fun snapshotRoomPlanes(): List<RoomPlane> = emptyList()
}
