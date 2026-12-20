package com.reneclaus.x3dled.core.colorscan

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/**
 * Camera and LED parameters of a color scan (DECISIONS.md S1, S2): 1080p60 with manual
 * 1 ms exposure at ISO 400 and continuous autofocus (or the nearest the camera offers); every
 * LED on the RGB code at 30 Hz until the live map has localized it. The drive levels and the
 * color model are the scan's own calibration (DECISIONS.md S16).
 * Recorded in each take's meta.json.
 */
@Serializable
data class ColorScanSettings(
    val fps: Int = 60,
    val streamWidth: Int = 1920,
    val streamHeight: Int = 1080,
    val exposureUs: Int = 1000,
    val iso: Int = 400,
    /** LED code step rate; WLED shows at most ~42 frames/s, so 30 Hz keeps every step. */
    val stepHz: Double = 30.0,
    val colors: ColorLevels = ColorLevels(),
    val seed: Long = 1L,
    /** Blob detection threshold on the 5x5-blurred max(R,G,B), 0..255. */
    val blobThreshold: Int = 40,
    /**
     * LEDs localized by the live map go dark except every n-th along the strand, which stay lit
     * as tracking anchors (DECISIONS.md S9); 0 keeps every LED lit.
     */
    val anchorStride: Int = 4,
    /**
     * LED code ([ColorCodePattern.CODE_GOLAY] or [ColorCodePattern.CODE_RANDOM]); takes recorded
     * before it was added used the random code.
     */
    val code: String = ColorCodePattern.CODE_GOLAY,
    /** The color model the scan decodes with ([ColorCalibration]); null: [ColorModelParams.DEFAULT]. */
    val colorModel: ColorModelParams? = null
)

/** LED drive levels: peak channel value for a full-on symbol, per-channel gains. */
@Serializable
data class ColorLevels(
    val level: Int = 110,
    val redGain: Double = 1.0,
    val greenGain: Double = 0.55,
    val blueGain: Double = 1.0
) {
    /** Drive value (0..255) of color [c] (0 red, 1 green, 2 blue). */
    fun drive(c: Int): Int = (level * (if (c == 0) redGain else if (c == 1) greenGain else blueGain)).roundToInt().coerceIn(0, 255)

    companion object {
        /** Levels from the three drive values: the brightest is the level, the others gains of it. */
        fun of(drive: IntArray): ColorLevels {
            val top = drive.max().coerceAtLeast(1)
            return ColorLevels(top, drive[0] / top.toDouble(), drive[1] / top.toDouble(), drive[2] / top.toDouble())
        }
    }
}

/**
 * A scan's color calibration ([ColorCalibration], DECISIONS.md S16): the drive levels and the
 * color model it decoded with, kept with the tree and as the next scan's starting levels.
 */
@Serializable
data class ScanColors(
    val levels: ColorLevels,
    val model: ColorModelParams? = null
)
