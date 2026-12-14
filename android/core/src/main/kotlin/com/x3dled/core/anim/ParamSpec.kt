package com.x3dled.core.anim

/** [GIF] picks the projected picture: not a value in [AnimationParams]. */
enum class ParamKind { SLIDER, TOGGLE, PALETTE, GIF }

/** How a slider value is shown next to its label. */
enum class ParamDisplay(val format: String, val scale: Float = 1f) {
    PERCENT("%.0f%%", 100f),
    MULTIPLIER("%.1fx"),
    PLAIN("%.2f"),
    INTEGER("%.0f"),
    SECONDS("%.0f s"),
    TENTHS_OF_SECONDS("%.1f s"),
    DEGREES("%.0f°"),
    PER_SECOND("%.1f /s"),
    CENTIMETRES("%.0f cm", 100f),
    CM_PER_SECOND("%.0f cm/s", 100f)
}

/**
 * One user-tunable parameter of an animation: what the Play screen's parameters panel shows.
 * [key] addresses the value in [AnimationParams] via [AnimationParams.get] / [AnimationParams.with].
 */
data class ParamSpec(
    val key: String,
    val label: String,
    val description: String,
    val kind: ParamKind = ParamKind.SLIDER,
    val min: Float = 0f,
    val max: Float = 1f,
    val display: ParamDisplay = ParamDisplay.PLAIN
) {
    fun formatValue(value: Float): String =
        java.lang.String.format(java.util.Locale.US, display.format, value * display.scale)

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
                "The colours the animation draws from.",
                kind = ParamKind.PALETTE
            )
    }
}
