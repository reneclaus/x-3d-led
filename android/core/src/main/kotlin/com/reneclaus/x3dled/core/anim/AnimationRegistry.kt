package com.reneclaus.x3dled.core.anim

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
            DepthSliceAnimation,
            TargetPracticeAnimation,
            HideAndSeekAnimation,
            ProjectionAnimation
        )

    fun byId(id: String): LedAnimation = all.firstOrNull { it.id == id } ?: all.first()
}
