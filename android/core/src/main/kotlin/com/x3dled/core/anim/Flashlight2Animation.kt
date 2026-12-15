package com.x3dled.core.anim

import com.x3dled.core.flashlight.LockState
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.RgbBuffer
import com.x3dled.core.phonetrack.PhoneTracking
import com.x3dled.core.phonetrack.TrackingVisibility

/**
 * Flashlight2: the same beam and glow as [FlashlightAnimation], driven by the shared phone tracker
 * (`PhoneTracker` in the app: GPU spot detection on every camera frame, LED identities carried
 * from frame to frame, the search only to find the tree again; its pose in [PhoneTracking]). Kept
 * beside the original so the two can be compared; it is meant to replace it.
 */
object Flashlight2Animation : LedAnimation {
    override val id: String = "flashlight2"
    override val displayName: String = "Flashlight 2"
    override val description: String = "Your phone is a flashlight: wherever its beam falls, the tree lights up. This version tracks the phone frame by frame."

    override val usesPhonePose: Boolean = true

    /**
     * The flashlight draws its own glow, raised with the find ramp alone (as the original's
     * [FlashlightAnimation.findBoost]): the glow is the beam's background, so it rises on every LED.
     */
    val visibility = TrackingVisibility(TrackingVisibility.Policy())

    override val parameters: List<ParamSpec> get() = FlashlightAnimation.parameters

    override fun reset() = visibility.reset()

    override fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer) {
        if (cloud.leds.isEmpty() || outBuffer.ledCount == 0) return
        if (LockState.renderSweep(cloud, outBuffer)) return
        val now = System.nanoTime()
        val signal = PhoneTracking.signal()
        // No beam while the tracker looks for the phone: a guessed one points anywhere.
        val a = PhoneTracking.pose?.toAim() ?: if (signal.running) null else FlashlightAnimation.demoAim(TreeBounds.of(cloud), timeSec)
        FlashlightAnimation.renderBeam(cloud, params, a, visibility.level(now, signal), outBuffer)
    }
}
