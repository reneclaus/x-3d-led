package com.x3dled.core.anim

import kotlinx.serialization.Serializable

/**
 * Runtime tuning parameters for 3D spatial animations.
 */
@Serializable
data class AnimationParams(
    val speed: Float = 1.0f,
    val brightness: Float = 0.85f,
    val scale: Float = 1.0f,
    val density: Float = 0.35f,
    val paletteId: String = "rainbow",
    val primaryColor: Int = 0xFF22D3EE.toInt(),
    val secondaryColor: Int = 0xFFEF4444.toInt(),
    val axisAngleDeg: Float = 18.0f,
    val fireworkMaxSize: Float = 0.55f,
    val fireworkFrequency: Float = 1.5f,
    val fireworkFadeWithSize: Boolean = true
)
