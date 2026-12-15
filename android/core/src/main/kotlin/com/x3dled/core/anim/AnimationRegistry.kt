package com.x3dled.core.anim

/**
 * Central registry of all built-in 3D animations.
 */
object AnimationRegistry {
    val all: List<LedAnimation> =
        listOf(
            RainbowPlaneAnimation,
            HelixSpiralAnimation,
            ExpandingSpheresAnimation,
            VolumetricPlasmaAnimation,
            VolumetricFireAnimation,
            SnowdriftAnimation,
            RadarSweepAnimation,
            Fireworks3DAnimation,
            SnakeAnimation,
            FlashlightAnimation,
            Flashlight2Animation,
            ProjectionAnimation,
            DepthSliceAnimation,
            TargetPracticeAnimation,
            HideAndSeekAnimation
        )

    fun byId(id: String): LedAnimation = all.firstOrNull { it.id == id } ?: all.first()
}
