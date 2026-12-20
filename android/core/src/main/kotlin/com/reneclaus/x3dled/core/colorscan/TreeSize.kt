package com.reneclaus.x3dled.core.colorscan

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus

/**
 * A scanned tree's size (DECISIONS.md S15). The camera alone cannot tell how big the tree is:
 * the solve scales its map so that neighboring LEDs are a given spacing apart. When the user
 * gives the real height of the lights, the map is scaled to it and the spacing that height
 * implies is kept, for the tree's rescans and as the next tree's first guess.
 */
object TreeSize {
    /** Heights (m) accepted from the user. */
    const val MIN_HEIGHT_M = 0.1
    const val MAX_HEIGHT_M = 50.0

    /** A map and the LED spacing it was scaled with. */
    class Sized(val cloud: LedCloud, val neighborSpacingM: Double)

    /**
     * Height of the lights: from the lowest LEDs (z = 0, the tree frame's 2nd-percentile height)
     * to the 99th-percentile height of the measured LEDs; null without measured LEDs.
     */
    fun heightM(cloud: LedCloud): Double? {
        val zs = cloud.leds.filter { it.status == LedStatus.MEASURED }.map { it.z }.sorted()
        if (zs.isEmpty()) return null
        return zs[(zs.size * 0.99).toInt().coerceAtMost(zs.size - 1)]
    }

    /**
     * [cloud], scaled with [spacingM], resized so that its [heightM] is [heightM] (null, out of
     * range, or a map without height: kept as it is), with the spacing the new size implies.
     */
    fun resize(cloud: LedCloud, spacingM: Double, heightM: Double?): Sized {
        val estimate = heightM(cloud)
        if (heightM == null || heightM !in MIN_HEIGHT_M..MAX_HEIGHT_M || estimate == null || estimate <= 1e-6) {
            return Sized(cloud, spacingM)
        }
        val factor = heightM / estimate
        return Sized(cloud.scaled(factor), spacingM * factor)
    }
}
