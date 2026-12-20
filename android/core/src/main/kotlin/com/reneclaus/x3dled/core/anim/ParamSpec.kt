package com.reneclaus.x3dled.core.anim

/**
 * [GIF] picks the projected picture: not a value in [AnimationParams]. [COLOR] is a hue and a
 * saturation, set separately: the values at [ParamSpec.hueKey] and [ParamSpec.saturationKey].
 * [PALETTE] picks a [ColorPalette] by id ([AnimationParams.palette]).
 */
enum class ParamKind { SLIDER, TOGGLE, PALETTE, GIF, COLOR }

/** How a slider value is shown next to its label. */
enum class ParamDisplay(val format: String, val scale: Float = 1f) {
    PERCENT("%.0f%%", 100f),
    MULTIPLIER("%.1fx"),
    PLAIN("%.2f"),
    INTEGER("%.0f"),
    SECONDS("%.0f s"),
    TENTHS_OF_SECONDS("%.1f s"),
    DEGREES("%.0f°"),
    TENTHS_OF_DEGREES("%.1f°"),
    PER_SECOND("%.1f /s"),
    CENTIMETERS("%.0f cm", 100f),
    CM_PER_SECOND("%.0f cm/s", 100f),
    M_PER_SECOND("%.1f m/s"),

    /** A share of the tree's height: shown in centimeters when the height is known. */
    TREE_HEIGHT_SHARE("%.0f%% of height", 100f)
}

/** Show a parameter only while the toggle at [key] is [on] (as for a beam's angle or diameter). */
data class ParamCondition(val key: String, val on: Boolean) {
    fun holds(params: AnimationParams): Boolean = (params.get(key) >= 0.5f) == on
}

/**
 * One user-tunable parameter of an animation: what the Play screen's parameters panel shows.
 * [key] addresses the value in [AnimationParams] via [AnimationParams.get] / [AnimationParams.with].
 * The panel groups parameters under their [section] (in the order they first appear), shows one
 * only while its [showIf] holds, and snaps a slider to multiples of [step] from [min] (0: any value).
 */
data class ParamSpec(
    val key: String,
    val label: String,
    val description: String,
    val kind: ParamKind = ParamKind.SLIDER,
    val min: Float = 0f,
    val max: Float = 1f,
    val display: ParamDisplay = ParamDisplay.PLAIN,
    val step: Float = 0f,
    val section: String? = null,
    val showIf: ParamCondition? = null
) {
    /** The value shown; [treeHeightM] (the tree's height in meters) turns a share of it into centimeters. */
    fun formatValue(value: Float, treeHeightM: Double? = null): String =
        if (display == ParamDisplay.TREE_HEIGHT_SHARE && treeHeightM != null) {
            java.lang.String.format(java.util.Locale.US, "%.0f cm", value * treeHeightM * 100)
        } else {
            java.lang.String.format(java.util.Locale.US, display.format, value * display.scale)
        }

    /** [raw] in range, snapped to [step]. */
    fun clamp(raw: Float): Float {
        val v = raw.coerceIn(min, max)
        if (step <= 0f) return v
        return (min + Math.round((v - min) / step) * step).coerceIn(min, max)
    }

    /** Shown in the panel for [params]. */
    fun shown(params: AnimationParams): Boolean = showIf?.holds(params) ?: true

    /** A [ParamKind.COLOR]'s hue (0..360°) and saturation (0..1). */
    val hueKey: String
        get() = "${key}Hue"
    val saturationKey: String
        get() = "${key}Saturation"

    companion object {
        val BRIGHTNESS =
            ParamSpec(
                "brightness",
                "Brightness",
                "Overall light output of the tree.",
                min = 0f,
                max = 1f,
                display = ParamDisplay.PERCENT
            )
        val SPEED =
            ParamSpec(
                "speed",
                "Speed",
                "How fast the animation moves.",
                min = 0.2f,
                max = 3f,
                display = ParamDisplay.MULTIPLIER
            )
        val SCALE =
            ParamSpec(
                "scale",
                "Spatial Scale",
                "Stretches or squeezes the pattern across the tree.",
                min = 0.3f,
                max = 3f,
                display = ParamDisplay.MULTIPLIER
            )
        val DENSITY =
            ParamSpec(
                "density",
                "Density",
                "How much of the tree is lit at once.",
                min = 0.05f,
                max = 1f,
                display = ParamDisplay.PERCENT
            )
        val PALETTE =
            ParamSpec(
                "palette",
                "Color Palette",
                "The colors the animation draws from.",
                kind = ParamKind.PALETTE
            )
    }
}
