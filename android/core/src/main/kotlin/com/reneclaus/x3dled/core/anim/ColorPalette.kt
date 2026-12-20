package com.reneclaus.x3dled.core.anim

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

data class RgbColor(val r: Int, val g: Int, val b: Int)

/**
 * Curated color palettes and fast zero-allocation HSV/gradient sampling for 3D animations.
 */
data class ColorPalette(val id: String, val displayName: String, val stops: List<RgbColor>) {
    fun sample(t: Double, cyclic: Boolean = false): RgbColor {
        if (stops.isEmpty()) return RgbColor(0, 0, 0)
        if (stops.size == 1) return stops[0]

        val u =
            if (cyclic) {
                val frac = t - floor(t)
                frac.coerceIn(0.0, 1.0)
            } else {
                t.coerceIn(0.0, 1.0)
            }

        val span = if (cyclic) stops.size.toDouble() else (stops.size - 1).toDouble()
        val pos = u * span
        val i0 = floor(pos).toInt().coerceIn(0, stops.lastIndex)
        val i1 =
            if (cyclic) {
                (i0 + 1) % stops.size
            } else {
                (i0 + 1).coerceAtMost(stops.lastIndex)
            }
        val f = pos - i0
        val c0 = stops[i0]
        val c1 = stops[i1]
        return RgbColor(
            r = (c0.r + (c1.r - c0.r) * f).roundToInt().coerceIn(0, 255),
            g = (c0.g + (c1.g - c0.g) * f).roundToInt().coerceIn(0, 255),
            b = (c0.b + (c1.b - c0.b) * f).roundToInt().coerceIn(0, 255)
        )
    }

    companion object {
        val CLASSIC_HOLIDAY =
            ColorPalette(
                id = "classic_holiday",
                displayName = "Classic Holiday",
                stops =
                listOf(
                    RgbColor(220, 24, 24),
                    RgbColor(245, 196, 48),
                    RgbColor(22, 168, 56),
                    RgbColor(245, 240, 220)
                )
            )
        val RAINBOW =
            ColorPalette(
                id = "rainbow",
                displayName = "Rainbow",
                stops =
                listOf(
                    RgbColor(255, 0, 0),
                    RgbColor(255, 210, 0),
                    RgbColor(0, 235, 80),
                    RgbColor(0, 210, 255),
                    RgbColor(60, 60, 255),
                    RgbColor(225, 0, 225)
                )
            )
        val AURORA =
            ColorPalette(
                id = "aurora",
                displayName = "Aurora",
                stops =
                listOf(
                    RgbColor(12, 32, 90),
                    RgbColor(16, 185, 129),
                    RgbColor(56, 189, 248),
                    RgbColor(168, 85, 247)
                )
            )
        val FIRE =
            ColorPalette(
                id = "fire",
                displayName = "Fire",
                stops =
                listOf(
                    RgbColor(20, 0, 0),
                    RgbColor(185, 28, 0),
                    RgbColor(255, 128, 0),
                    RgbColor(255, 245, 160)
                )
            )
        val ICE =
            ColorPalette(
                id = "ice",
                displayName = "Ice",
                stops =
                listOf(
                    RgbColor(10, 25, 85),
                    RgbColor(37, 99, 235),
                    RgbColor(56, 189, 248),
                    RgbColor(224, 248, 255)
                )
            )
        val CANDY_CANE =
            ColorPalette(
                id = "candy_cane",
                displayName = "Candy Cane",
                stops =
                listOf(
                    RgbColor(235, 20, 35),
                    RgbColor(255, 250, 250),
                    RgbColor(235, 20, 35),
                    RgbColor(255, 140, 150)
                )
            )
        val NEON_CYBER =
            ColorPalette(
                id = "neon_cyber",
                displayName = "Neon Cyber",
                stops =
                listOf(
                    RgbColor(255, 0, 128),
                    RgbColor(128, 0, 255),
                    RgbColor(0, 245, 255),
                    RgbColor(0, 255, 145)
                )
            )

        val ALL: List<ColorPalette> =
            listOf(
                CLASSIC_HOLIDAY,
                RAINBOW,
                AURORA,
                FIRE,
                ICE,
                CANDY_CANE,
                NEON_CYBER
            )

        fun byId(id: String): ColorPalette = ALL.firstOrNull { it.id == id } ?: RAINBOW

        fun hsvToRgb(hDeg: Double, s: Double, v: Double): RgbColor {
            val h = ((hDeg % 360.0) + 360.0) % 360.0
            val sat = s.coerceIn(0.0, 1.0)
            val valC = v.coerceIn(0.0, 1.0)
            val c = valC * sat
            val x = c * (1.0 - abs((h / 60.0) % 2.0 - 1.0))
            val m = valC - c
            val (r1, g1, b1) =
                when {
                    h < 60.0 -> Triple(c, x, 0.0)
                    h < 120.0 -> Triple(x, c, 0.0)
                    h < 180.0 -> Triple(0.0, c, x)
                    h < 240.0 -> Triple(0.0, x, c)
                    h < 300.0 -> Triple(x, 0.0, c)
                    else -> Triple(c, 0.0, x)
                }
            return RgbColor(
                r = ((r1 + m) * 255.0).roundToInt().coerceIn(0, 255),
                g = ((g1 + m) * 255.0).roundToInt().coerceIn(0, 255),
                b = ((b1 + m) * 255.0).roundToInt().coerceIn(0, 255)
            )
        }
    }
}
