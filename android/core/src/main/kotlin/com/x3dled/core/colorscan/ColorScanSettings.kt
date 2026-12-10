package com.x3dled.core.colorscan

import kotlinx.serialization.Serializable

/**
 * Camera and LED parameters of a colour scan (DECISIONS.md 6.22-6.24): 1080p60 with manual
 * 1 ms exposure at ISO 400 and continuous autofocus; every LED on the RGB code at 30 Hz until
 * the live map has localised it.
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
     * LEDs localised by the live map go dark except every n-th along the strand, which stay lit
     * as tracking anchors (DECISIONS.md 6.29); 0 keeps every LED lit (all localised ones dimmed).
     */
    val anchorStride: Int = 4,
    /**
     * Drive level of localised anchors relative to [ColorLevels.level], so that LEDs still to
     * be scanned stand out on the tree (6.29: tracking held down to 0.35 in replay; 0.25 began
     * to lose keyframes).
     */
    val anchorLevel: Double = 0.4
)

/** LED drive levels: peak channel value for a full-on symbol, per-channel gains. */
@Serializable
data class ColorLevels(
    val level: Int = 110,
    val redGain: Double = 1.0,
    val greenGain: Double = 0.55,
    val blueGain: Double = 1.0
)
