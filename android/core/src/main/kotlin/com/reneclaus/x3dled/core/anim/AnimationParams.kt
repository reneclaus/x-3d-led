package com.reneclaus.x3dled.core.anim

import kotlinx.serialization.Serializable

/**
 * Runtime tuning parameters for 3D spatial animations. Each animation keeps its own copy
 * (starting from its [LedAnimation.defaults]) and reads only the ones it lists.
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
    val snowWindIntervalSec: Float = 30f,
    val snowGustStrength: Float = 0.6f,
    /**
     * The phone's beam (Flashlight, Target Practice, Hide and Seek): a cone of [beamAngleDeg]
     * (full angle, edge to edge), or with [beamCylinder] a straight beam [beamDiameter] across (a
     * share of the tree's height); its level (0..1) and color.
     */
    val beamCylinder: Boolean = false,
    val beamAngleDeg: Float = 10f,
    val beamDiameter: Float = 0.125f,
    val beamBrightness: Float = 1f,
    val beamColorHue: Float = 35f,
    val beamColorSaturation: Float = 0.25f,
    /** The dim glow on the whole tree in every animation that follows the phone: level (0..1, brightest channel) and color. */
    val glowBrightness: Float = 0.07f,
    val glowColorHue: Float = 225f,
    val glowColorSaturation: Float = 0.75f,
    /** Depth Slice: the slice's thickness (m) and how fast a press pushes it (m/s). */
    val sliceThickness: Float = 0.12f,
    val sliceSpeed: Float = 0.35f,
    /** Target Practice and Hide and Seek: the target's radius (m) and level (0..1). */
    val targetSize: Float = 0.12f,
    val targetBrightness: Float = 1f,
    /** Hide and Seek: the found ball's color. */
    val targetColorHue: Float = 270f,
    val targetColorSaturation: Float = 0.16f,
    /** Target Practice: how long the beam must stay on a target to burst it (s). */
    val targetAimSec: Float = 2.5f,
    /** Target Practice: how far the burst's sparks fly (m), their level and palette. */
    val explosionSize: Float = 0.5f,
    val explosionBrightness: Float = 1f,
    val explosionPaletteId: String = "rainbow",
    /** Hide and Seek: how far from the target (m) the beam starts to warm. */
    val seekRange: Float = 0.4f,
    /** Hide and Seek: the search sphere sent out by a tap: level, color and speed (m/s). */
    val sphereBrightness: Float = 1f,
    val sphereColorHue: Float = 200f,
    val sphereColorSaturation: Float = 0.15f,
    val sphereSpeed: Float = 1.5f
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
            "snowWindIntervalSec" -> snowWindIntervalSec
            "snowGustStrength" -> snowGustStrength
            "beamCylinder" -> if (beamCylinder) 1f else 0f
            "beamAngleDeg" -> beamAngleDeg
            "beamDiameter" -> beamDiameter
            "beamBrightness" -> beamBrightness
            "beamColorHue" -> beamColorHue
            "beamColorSaturation" -> beamColorSaturation
            "glowBrightness" -> glowBrightness
            "glowColorHue" -> glowColorHue
            "glowColorSaturation" -> glowColorSaturation
            "sliceThickness" -> sliceThickness
            "sliceSpeed" -> sliceSpeed
            "targetSize" -> targetSize
            "targetBrightness" -> targetBrightness
            "targetColorHue" -> targetColorHue
            "targetColorSaturation" -> targetColorSaturation
            "targetAimSec" -> targetAimSec
            "explosionSize" -> explosionSize
            "explosionBrightness" -> explosionBrightness
            "seekRange" -> seekRange
            "sphereBrightness" -> sphereBrightness
            "sphereColorHue" -> sphereColorHue
            "sphereColorSaturation" -> sphereColorSaturation
            "sphereSpeed" -> sphereSpeed
            else -> 0f
        }

    /** Returns a copy with the value addressed by [key] set, clamped (and snapped) to [spec]'s range if given. */
    fun with(key: String, raw: Float, spec: ParamSpec? = null): AnimationParams {
        val v = spec?.clamp(raw) ?: raw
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
            "snowWindIntervalSec" -> copy(snowWindIntervalSec = v)
            "snowGustStrength" -> copy(snowGustStrength = v)
            "beamCylinder" -> copy(beamCylinder = v >= 0.5f)
            "beamAngleDeg" -> copy(beamAngleDeg = v)
            "beamDiameter" -> copy(beamDiameter = v)
            "beamBrightness" -> copy(beamBrightness = v)
            "beamColorHue" -> copy(beamColorHue = v)
            "beamColorSaturation" -> copy(beamColorSaturation = v)
            "glowBrightness" -> copy(glowBrightness = v)
            "glowColorHue" -> copy(glowColorHue = v)
            "glowColorSaturation" -> copy(glowColorSaturation = v)
            "sliceThickness" -> copy(sliceThickness = v)
            "sliceSpeed" -> copy(sliceSpeed = v)
            "targetSize" -> copy(targetSize = v)
            "targetBrightness" -> copy(targetBrightness = v)
            "targetColorHue" -> copy(targetColorHue = v)
            "targetColorSaturation" -> copy(targetColorSaturation = v)
            "targetAimSec" -> copy(targetAimSec = v)
            "explosionSize" -> copy(explosionSize = v)
            "explosionBrightness" -> copy(explosionBrightness = v)
            "seekRange" -> copy(seekRange = v)
            "sphereBrightness" -> copy(sphereBrightness = v)
            "sphereColorHue" -> copy(sphereColorHue = v)
            "sphereColorSaturation" -> copy(sphereColorSaturation = v)
            "sphereSpeed" -> copy(sphereSpeed = v)
            else -> this
        }
    }

    /** The palette id chosen by the [ParamKind.PALETTE] parameter [key]. */
    fun palette(key: String): String =
        when (key) {
            "explosionPalette" -> explosionPaletteId
            else -> paletteId
        }

    /** A copy with the [ParamKind.PALETTE] parameter [key] set to [id]. */
    fun withPalette(key: String, id: String): AnimationParams =
        when (key) {
            "explosionPalette" -> copy(explosionPaletteId = id)
            else -> copy(paletteId = id)
        }

    /** The [ParamKind.COLOR] parameter [key]'s color at full level (0..255 a channel), from its hue and saturation. */
    fun color(key: String): RgbColor = ColorPalette.hsvToRgb(get("${key}Hue").toDouble(), get("${key}Saturation").toDouble(), 1.0)
}
