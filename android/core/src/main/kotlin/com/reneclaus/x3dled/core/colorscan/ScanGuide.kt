package com.reneclaus.x3dled.core.colorscan

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The tree as the scan page's guide views draw it (ALGORITHM_SCAN.md 6, "Guide views"): every LED's position in
 * a tree frame (z up, origin on the trunk axis at the foot of the tree; meters once the map's
 * scale is known) and the heading offset that turns the phone's game-rotation-vector heading
 * into a tree-frame azimuth, so the views can turn with the phone every frame although the map
 * itself lags a second or two behind.
 *
 * An LED with a point in the live map is drawn there; one without is placed along the strand
 * between its nearest placed neighbors, so LEDs not yet seen still show roughly where to look.
 */
class ScanGuide(
    val ledCount: Int,
    /** x, y, z per LED (3 * [ledCount]); NaN for an LED with no position. */
    val xyz: FloatArray,
    /** True where the position is the map's own point, false where it is interpolated. */
    val measured: BooleanArray,
    /** Horizontal radius holding most LEDs (95th percentile distance from the axis). */
    val radius: Float,
    /** Height of the top (98th percentile z). */
    val height: Float,
    /** Tree azimuth = game-rotation-vector azimuth + this (radians); NaN until known. */
    val headingOffset: Double
) {
    fun x(led: Int) = xyz[3 * led]
    fun y(led: Int) = xyz[3 * led + 1]
    fun z(led: Int) = xyz[3 * led + 2]
    fun placed(led: Int) = !xyz[3 * led].isNaN()

    /**
     * Tree-frame azimuth (radians, counterclockwise from +x seen from above) of the direction
     * the camera faces, from its camera -> world rotation; NaN when unknown or looking straight
     * up or down.
     */
    fun viewAzimuth(worldFromCamera: DoubleArray?): Double {
        if (headingOffset.isNaN() || worldFromCamera == null) return Double.NaN
        val a = forwardAzimuth(worldFromCamera)
        return if (a.isNaN()) Double.NaN else a + headingOffset
    }

    /** A keyframe's SfM pose (camera <- world rotation) and its IMU camera -> world rotation. */
    class View(val cameraFromWorld: DoubleArray, val worldFromCamera: DoubleArray)

    companion object {
        /** An LED this many strand steps from its nearest placed neighbor gets no position. */
        const val MAX_REACH = 20

        /** Heading offsets are averaged over this many of the latest oriented keyframes (the IMU heading drifts). */
        const val HEADING_KEYFRAMES = 20

        /**
         * Azimuth of the camera's forward axis (camera z) in the world of [worldFromCamera]
         * (row-major camera -> world, z up); NaN when it points nearly straight up or down.
         */
        fun forwardAzimuth(worldFromCamera: DoubleArray): Double {
            val fx = worldFromCamera[2]
            val fy = worldFromCamera[5]
            return if (hypot(fx, fy) < 0.1) Double.NaN else atan2(fy, fx)
        }

        /**
         * Builds the guide from map points (any similarity frame) with [up] (unit, that frame),
         * [metersPerUnit] (NaN: units kept) and the latest oriented keyframes for the heading.
         * Null when no LED has a point.
         */
        fun build(
            ledCount: Int,
            points: Map<Int, DoubleArray>,
            up: DoubleArray,
            metersPerUnit: Double = Double.NaN,
            views: List<View> = emptyList()
        ): ScanGuide? {
            val pts = points.filterKeys { it in 0 until ledCount }
            if (pts.isEmpty()) return null
            val e3 = unit(up) ?: return null
            val a = if (kotlin.math.abs(e3[0]) < 0.9) doubleArrayOf(1.0, 0.0, 0.0) else doubleArrayOf(0.0, 1.0, 0.0)
            val d = dot(a, e3)
            val e1 = unit(doubleArrayOf(a[0] - d * e3[0], a[1] - d * e3[1], a[2] - d * e3[2]))!!
            val e2 = CsMath.cross(e3, e1)
            val s = if (metersPerUnit.isNaN() || metersPerUnit <= 0) 1.0 else metersPerUnit

            val xyz = FloatArray(3 * ledCount) { Float.NaN }
            val measured = BooleanArray(ledCount)
            for ((led, p) in pts) {
                xyz[3 * led] = (dot(p, e1) * s).toFloat()
                xyz[3 * led + 1] = (dot(p, e2) * s).toFloat()
                xyz[3 * led + 2] = (dot(p, e3) * s).toFloat()
                measured[led] = true
            }
            // Origin: the axis through the median horizontal position, at the 2nd-percentile height.
            val xs = pts.keys.map { xyz[3 * it] }.sorted()
            val ys = pts.keys.map { xyz[3 * it + 1] }.sorted()
            val zs = pts.keys.map { xyz[3 * it + 2] }.sorted()
            val cx = xs[xs.size / 2]
            val cy = ys[ys.size / 2]
            val z0 = zs[(0.02 * (zs.size - 1)).toInt()]
            for (led in pts.keys) {
                xyz[3 * led] -= cx
                xyz[3 * led + 1] -= cy
                xyz[3 * led + 2] -= z0
            }
            fillAlongStrand(ledCount, xyz, measured)
            val radii = pts.keys.map { hypot(xyz[3 * it], xyz[3 * it + 1]) }.sorted()
            val radius = radii[(0.95 * (radii.size - 1)).toInt()]
            val height = zs[(0.98 * (zs.size - 1)).toInt()] - z0

            // Heading: the camera's forward axis in the tree frame against the IMU's.
            var c = 0.0
            var sn = 0.0
            for (v in views.takeLast(HEADING_KEYFRAMES)) {
                val r = v.cameraFromWorld
                val f = doubleArrayOf(r[6], r[7], r[8])
                val tx = dot(f, e1)
                val ty = dot(f, e2)
                val w = v.worldFromCamera
                val wt = min(hypot(tx, ty), hypot(w[2], w[5]))
                if (wt < 0.1) continue
                val off = atan2(ty, tx) - atan2(w[5], w[2])
                c += wt * kotlin.math.cos(off)
                sn += wt * kotlin.math.sin(off)
            }
            val heading = if (hypot(c, sn) < 0.3) Double.NaN else atan2(sn, c)
            return ScanGuide(ledCount, xyz, measured, radius.coerceAtLeast(1e-3f), height.coerceAtLeast(1e-3f), heading)
        }

        /**
         * Gives LEDs without a position one along the strand: between placed neighbors a < i < b
         * linearly (any gap), past the last placed LED on one side only its position, both within
         * [MAX_REACH] steps.
         */
        private fun fillAlongStrand(ledCount: Int, xyz: FloatArray, measured: BooleanArray) {
            val placed = (0 until ledCount).filter { measured[it] }
            if (placed.isEmpty()) return
            var k = 0
            for (i in 0 until ledCount) {
                if (measured[i]) continue
                while (k < placed.size && placed[k] < i) k++
                val a = if (k > 0) placed[k - 1] else -1
                val b = if (k < placed.size) placed[k] else -1
                val da = if (a >= 0) i - a else Int.MAX_VALUE
                val db = if (b >= 0) b - i else Int.MAX_VALUE
                if (min(da, db) > MAX_REACH) continue
                if (a >= 0 && b >= 0) {
                    val t = (i - a).toFloat() / (b - a)
                    for (c in 0 until 3) xyz[3 * i + c] = xyz[3 * a + c] + t * (xyz[3 * b + c] - xyz[3 * a + c])
                } else {
                    val j = if (a >= 0) a else b
                    for (c in 0 until 3) xyz[3 * i + c] = xyz[3 * j + c]
                }
            }
        }

        private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        private fun unit(a: DoubleArray): DoubleArray? {
            val n = sqrt(dot(a, a))
            return if (n < 1e-12) null else doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
        }
    }
}
