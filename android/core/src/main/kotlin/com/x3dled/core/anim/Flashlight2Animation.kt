package com.x3dled.core.anim

import com.x3dled.core.flashlight.LockState
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.RgbBuffer

/**
 * Flashlight2: the same beam and glow as [FlashlightAnimation], driven by the frame-by-frame
 * tracker (`Flashlight2Tracker` in the app: GPU spot detection on every camera frame, LED
 * identities carried from frame to frame, the search only to find the tree again). Kept beside
 * the original so the two can be compared; it is meant to replace it.
 */
object Flashlight2Animation : LedAnimation {
    override val id: String = "flashlight2"
    override val displayName: String = "Flashlight 2"
    override val description: String = "Point your phone at the tree and light it up like a torch (frame-by-frame tracking)."

    /** Latest phone pose from the tracker; null when no tracker is running or it is still looking. */
    @Volatile var aim: FlashlightAim? = null

    /** A tracker is running but has not found the phone yet: glow only, no beam. */
    @Volatile var searching: Boolean = false

    /** How far the tracker has raised the glow to find the tree (see [FlashlightAnimation.findBoost]). */
    @Volatile var findBoost: com.x3dled.core.flashlight.GlowBoost? = null

    override val parameters: List<ParamSpec> get() = FlashlightAnimation.parameters

    override fun render(cloud: LedCloud, timeSec: Double, params: AnimationParams, outBuffer: RgbBuffer) {
        if (cloud.leds.isEmpty() || outBuffer.ledCount == 0) return
        if (LockState.renderSweep(cloud, outBuffer)) return
        val a = aim ?: if (searching) null else FlashlightAnimation.demoAim(TreeBounds.of(cloud), timeSec)
        FlashlightAnimation.renderBeam(cloud, params, a, findBoost?.levelAt(System.nanoTime()) ?: 0.0, outBuffer)
    }
}
