package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.hypot

/**
 * The tree's outline as a radius per height: in bands of height, the radius that [share] of the
 * band's LEDs lie within (so a few stray branch tips do not widen it), linear between the bands'
 * middles and held at the ends; nothing above the top LED.
 */
class TreeCone(points: Array<DoubleArray>, bands: Int = 8, share: Double = 0.9) {
    private val zs: DoubleArray
    private val rs: DoubleArray
    private val top: Double

    init {
        if (points.isEmpty()) {
            zs = doubleArrayOf(0.0)
            rs = doubleArrayOf(0.0)
            top = 0.0
        } else {
            val z0 = points.minOf { it[2] }
            top = points.maxOf { it[2] }
            val h = (top - z0).coerceAtLeast(1e-6) / bands
            val z = ArrayList<Double>()
            val r = ArrayList<Double>()
            for (b in 0 until bands) {
                val lo = z0 + b * h
                val hi = if (b == bands - 1) top + 1e-9 else lo + h
                val band = points.filter { it[2] >= lo && it[2] < hi }.map { hypot(it[0], it[1]) }.sorted()
                if (band.isEmpty()) continue
                z.add(lo + h / 2)
                r.add(band[((band.size - 1) * share).toInt()])
            }
            zs = z.toDoubleArray()
            rs = r.toDoubleArray()
        }
    }

    /** The outline's radius at height [z] (0 above the top LED). */
    fun radiusAt(z: Double): Double {
        if (z > top) return 0.0
        if (z <= zs[0]) return rs[0]
        for (i in 1 until zs.size) {
            if (z <= zs[i]) return rs[i - 1] + (rs[i] - rs[i - 1]) * (z - zs[i - 1]) / (zs[i] - zs[i - 1])
        }
        return rs.last()
    }
}
