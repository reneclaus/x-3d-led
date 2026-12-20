package com.reneclaus.x3dled.app.playback

import com.reneclaus.x3dled.core.model.LedCloud

/** What the phone tracker is doing, for the Play page. */
data class AimStatus(
    val cameraOn: Boolean,
    /** A fix in the last couple of seconds. */
    val located: Boolean,
    val message: String,
    /** Horizontal distance from the trunk at the last fix. */
    val distanceM: Double? = null,
    val recording: Boolean = false,
    val recordedFrames: Int = 0,
    /** The last frame's tracking or search time and how it ran. */
    val lastMs: Double = 0.0,
    val scorer: String = ""
)

/** Supplies the animations that follow the phone with its pose while one is playing ([PhoneTracker]). */
interface AimSource {
    fun start(cloud: LedCloud)

    fun stop()

    /** Records camera frames, sent frames and the tracker's results while tracking (for testing). */
    fun setRecording(on: Boolean) = Unit

    fun setStatusListener(listener: ((AimStatus?) -> Unit)?) = Unit
}
