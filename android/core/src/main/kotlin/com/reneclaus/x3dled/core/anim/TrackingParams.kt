package com.reneclaus.x3dled.core.anim

import com.reneclaus.x3dled.core.model.LedCloud

/**
 * The parameters the animations that follow the phone share (the beam, the glow), as
 * [ParamSpec]s for each to list with its own descriptions, and the sections they are shown in.
 */
object TrackingParams {
    const val OVERALL = "Overall"
    const val BEAM = "Beam"
    const val GLOW = "Glow"

    fun brightness(description: String) = ParamSpec.BRIGHTNESS.copy(description = description, section = OVERALL)

    fun beamCylinder(description: String) =
        ParamSpec("beamCylinder", "Cylindrical Beam", description, kind = ParamKind.TOGGLE, section = BEAM)

    fun beamAngle(description: String) =
        ParamSpec(
            "beamAngleDeg",
            "Beam Angle",
            description,
            min = 1f,
            max = 40f,
            step = 0.5f,
            display = ParamDisplay.TENTHS_OF_DEGREES,
            section = BEAM,
            showIf = ParamCondition("beamCylinder", on = false)
        )

    fun beamDiameter(description: String) =
        ParamSpec(
            "beamDiameter",
            "Beam Diameter",
            description,
            min = 0.02f,
            max = 0.5f,
            step = 0.005f,
            display = ParamDisplay.TREE_HEIGHT_SHARE,
            section = BEAM,
            showIf = ParamCondition("beamCylinder", on = true)
        )

    fun beamBrightness(description: String) =
        ParamSpec("beamBrightness", "Beam Brightness", description, display = ParamDisplay.PERCENT, section = BEAM)

    fun beamColor(description: String) = ParamSpec("beamColor", "Beam Color", description, kind = ParamKind.COLOR, section = BEAM)

    /** The beam's shape: the toggle, then the angle (cone) or the diameter (cylinder). */
    fun beamShape(cylinder: String, angle: String, diameter: String): List<ParamSpec> =
        listOf(beamCylinder(cylinder), beamAngle(angle), beamDiameter(diameter))

    fun glowBrightness(description: String) =
        ParamSpec("glowBrightness", "Glow Brightness", description, max = 0.3f, display = ParamDisplay.PERCENT, section = GLOW)

    fun glowColor(description: String) = ParamSpec("glowColor", "Glow Color", description, kind = ParamKind.COLOR, section = GLOW)

    /** The glow's level per channel (0..255, before the overall brightness). */
    fun glowRgb(params: AnimationParams): DoubleArray {
        val c = params.color("glowColor")
        val l = params.glowBrightness.toDouble().coerceIn(0.0, 1.0)
        return doubleArrayOf(c.r * l, c.g * l, c.b * l)
    }

    /** The glow's color as 0xRRGGBB (full level), to tint a [com.reneclaus.x3dled.core.phonetrack.TrackingVisibility] glow. */
    fun glowTint(params: AnimationParams): Int {
        val c = params.color("glowColor")
        return (c.r shl 16) or (c.g shl 8) or c.b
    }

    /** The tree's height (m), for showing a [ParamDisplay.TREE_HEIGHT_SHARE] in centimeters. */
    fun treeHeight(cloud: LedCloud): Double = TreeBounds.of(cloud).zMax
}
