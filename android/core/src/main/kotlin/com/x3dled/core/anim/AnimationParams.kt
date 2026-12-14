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
    val fireworkFadeWithSize: Boolean = true,
    val snakeCount: Int = 2,
    val snakeLength: Float = 0.45f,
    val flashlightConeDeg: Float = 20f,
    val flashlightAmbient: Float = 0.12f,
    val flashlightWarmth: Float = 0.35f,
    val snowWindIntervalSec: Float = 30f,
    val snowGustStrength: Float = 0.6f,
    /** Depth Slice: the slice's thickness (m), how fast a press pushes it (m/s) and the glow on the rest. */
    val sliceThickness: Float = 0.12f,
    val sliceSpeed: Float = 0.35f,
    val sliceGlow: Float = 0.08f,
    /** Target Practice and Hide and Seek: the target's radius (m). */
    val targetSize: Float = 0.12f,
    /** Target Practice: how long the beam must stay on a target to burst it (s). */
    val targetAimSec: Float = 2.5f,
    /** Hide and Seek: how far from the target (m) the beam starts to warm. */
    val seekRange: Float = 0.4f
) {
    /** Reads the value addressed by [key] (see [ParamSpec.key]); toggles read as 0 or 1. */
    fun get(key: String): Float =
        when (key) {
            "brightness" -> brightness
            "speed" -> speed
            "scale" -> scale
            "density" -> density
            "fireworkMaxSize" -> fireworkMaxSize
            "fireworkFrequency" -> fireworkFrequency
            "fireworkFadeWithSize" -> if (fireworkFadeWithSize) 1f else 0f
            "snakeCount" -> snakeCount.toFloat()
            "snakeLength" -> snakeLength
            "flashlightConeDeg" -> flashlightConeDeg
            "flashlightAmbient" -> flashlightAmbient
            "flashlightWarmth" -> flashlightWarmth
            "snowWindIntervalSec" -> snowWindIntervalSec
            "snowGustStrength" -> snowGustStrength
            "sliceThickness" -> sliceThickness
            "sliceSpeed" -> sliceSpeed
            "sliceGlow" -> sliceGlow
            "targetSize" -> targetSize
            "targetAimSec" -> targetAimSec
            "seekRange" -> seekRange
            else -> 0f
        }

    /** Returns a copy with the value addressed by [key] set, clamped to [spec]'s range if given. */
    fun with(key: String, raw: Float, spec: ParamSpec? = null): AnimationParams {
        val v = if (spec != null) raw.coerceIn(spec.min, spec.max) else raw
        return when (key) {
            "brightness" -> copy(brightness = v)
            "speed" -> copy(speed = v)
            "scale" -> copy(scale = v)
            "density" -> copy(density = v)
            "fireworkMaxSize" -> copy(fireworkMaxSize = v)
            "fireworkFrequency" -> copy(fireworkFrequency = v)
            "fireworkFadeWithSize" -> copy(fireworkFadeWithSize = v >= 0.5f)
            "snakeCount" -> copy(snakeCount = Math.round(v))
            "snakeLength" -> copy(snakeLength = v)
            "flashlightConeDeg" -> copy(flashlightConeDeg = v)
            "flashlightAmbient" -> copy(flashlightAmbient = v)
            "flashlightWarmth" -> copy(flashlightWarmth = v)
            "snowWindIntervalSec" -> copy(snowWindIntervalSec = v)
            "snowGustStrength" -> copy(snowGustStrength = v)
            "sliceThickness" -> copy(sliceThickness = v)
            "sliceSpeed" -> copy(sliceSpeed = v)
            "sliceGlow" -> copy(sliceGlow = v)
            "targetSize" -> copy(targetSize = v)
            "targetAimSec" -> copy(targetAimSec = v)
            "seekRange" -> copy(seekRange = v)
            else -> this
        }
    }
}
