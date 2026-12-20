package com.reneclaus.x3dled.core.colorscan

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.TreeNormalizer
import com.reneclaus.x3dled.core.model.Vec3
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Puts a color-scan reconstruction (arbitrary SfM frame and scale) into the app's tree frame:
 * meters, z up, then gap filling along the strand and [TreeNormalizer].
 *
 * - **Up**: preferably gravity (game rotation vector) at each keyframe, turned into world
 *   coordinates by the keyframe's pose and averaged. Without IMU data: the camera centers of a
 *   walk around the tree lie roughly on a horizontal circle, so their plane's normal is
 *   vertical; the phone's own "up" (portrait top) averaged over the keyframes gives its sign,
 *   and is the fallback when the walk is too short to span a plane.
 * - **Scale**: the median distance between neighboring LEDs on the strand, which the user's
 *   string fixes (Tree6: 9.3 cm, HISTORY.md 6.23).
 */
object ColorScanTreeFrame {
    /** Median distance between consecutive LEDs on the Tree6 string (Tree6 truth, 545 pairs). */
    const val DEFAULT_NEIGHBOR_SPACING_M = 0.093

    class Alignment(
        /** World (SfM) up, unit. */
        val up: DoubleArray,
        val upMethod: String,
        /** Angle between the path-plane normal and the mean phone-up (deg), NaN if not used. */
        val upDisagreementDeg: Double,
        /** Meters per SfM unit. */
        val scale: Double,
        val scaleMethod: String,
        /** SfM -> tree rotation (row-major 3x3), applied before [scale]. */
        val rotation: DoubleArray
    ) {
        fun apply(p: DoubleArray): DoubleArray {
            val q = CsMath.mulVec3(rotation, p)
            return doubleArrayOf(q[0] * scale, q[1] * scale, q[2] * scale)
        }
    }

    /**
     * [upCam] is the phone's up direction in camera coordinates (x right, y down along the
     * sensor rows): for a phone held in portrait, (-1, 0, 0) when SENSOR_ORIENTATION is 90 and
     * (1, 0, 0) when it is 270.
     */
    fun align(
        result: ColorScanSolve.Result,
        upCam: DoubleArray,
        neighborSpacingM: Double = DEFAULT_NEIGHBOR_SPACING_M,
        /** Measured up (unit, camera coordinates) per keyframe id, e.g. from [gravityUpCamera]. */
        gravityUpCam: Map<Long, DoubleArray> = emptyMap()
    ): Alignment {
        // Mean phone-up in world coordinates.
        val meanUp = DoubleArray(3)
        val centers = ArrayList<DoubleArray>()
        for (p in result.poses.values) {
            val u = CsMath.mulVec3(CsMath.transpose3(p.r), upCam)
            for (k in 0 until 3) meanUp[k] += u[k]
            centers.add(p.center())
        }
        val up0 = unit(meanUp) ?: doubleArrayOf(0.0, 0.0, 1.0)
        var up = up0
        var method = "phone-up"
        var disagreement = Double.NaN
        if (centers.size >= 10) {
            val m = DoubleArray(3)
            for (c in centers) for (k in 0 until 3) m[k] += c[k] / centers.size
            val cov = DoubleArray(9)
            for (c in centers) {
                for (r in 0 until 3) for (q in 0 until 3) cov[r * 3 + q] += (c[r] - m[r]) * (c[q] - m[q])
            }
            val (u, s, _) = CsMath.svd3(cov)
            // A plane, not a line: the walk spans an arc and stays near one height.
            if (s[1] > 0.05 * s[0] && s[2] < 0.25 * s[1]) {
                var n = doubleArrayOf(u[2], u[5], u[8])
                if (dot(n, up0) < 0) n = doubleArrayOf(-n[0], -n[1], -n[2])
                disagreement = Math.toDegrees(acos(dot(n, up0).coerceIn(-1.0, 1.0)))
                if (disagreement < 30.0) {
                    up = n
                    method = "path-plane"
                }
            }
        }
        val g = DoubleArray(3)
        var ng = 0
        for ((id, p) in result.poses) {
            val gc = gravityUpCam[id] ?: continue
            val w = CsMath.mulVec3(CsMath.transpose3(p.r), gc)
            for (k in 0 until 3) g[k] += w[k]
            ng++
        }
        if (ng >= 10) {
            unit(g)?.let {
                disagreement = Math.toDegrees(acos(dot(it, up).coerceIn(-1.0, 1.0)))
                up = it
                method = "gravity ($ng keyframes)"
            }
        }
        val rot = rotationTo(up, doubleArrayOf(0.0, 0.0, 1.0))

        // Scale from neighboring LEDs.
        val d = ArrayList<Double>()
        for ((i, p) in result.points) {
            val q = result.points[i + 1] ?: continue
            d.add(dist(p, q))
        }
        val scale: Double
        val scaleMethod: String
        if (d.size >= 10) {
            scale = neighborSpacingM / d.sorted()[d.size / 2]
            scaleMethod = "neighbor-spacing ${d.size} pairs"
        } else {
            // Fallback: the camera walked about 2 m from the LEDs.
            val pc = DoubleArray(3)
            for (p in result.points.values) for (k in 0 until 3) pc[k] += p[k] / result.points.size
            val r = centers.map { dist(it, pc) }.sorted()
            scale = if (r.isEmpty()) 1.0 else 2.0 / r[r.size / 2]
            scaleMethod = "camera-distance-2m"
        }
        return Alignment(up, method, disagreement, scale, scaleMethod, rot)
    }

    /** Tree-frame [LedCloud]: measured LEDs plus [fillGaps] interpolation, normalized. */
    fun toLedCloud(
        result: ColorScanSolve.Result,
        alignment: Alignment,
        ledCount: Int,
        treeId: String
    ): LedCloud {
        val measured = HashMap<Int, LedPoint>()
        for ((i, p) in result.points) {
            if (i !in 0 until ledCount) continue
            val q = alignment.apply(p)
            val (obs, err) = result.ledStats[i] ?: (0 to 0.0)
            measured[i] =
                LedPoint(
                    index = i, x = q[0], y = q[1], z = q[2],
                    status = LedStatus.MEASURED,
                    confidence = (1.0 - err / 4.0).coerceIn(0.2, 1.0),
                    observationCount = obs,
                    reprojectionErrorPx = err
                )
        }
        return TreeNormalizer.normalize(treeId, fillGaps(ledCount, measured))
    }

    /**
     * Places LEDs that were not measured along the strand: between measured neighbors a < i < b
     * by Catmull-Rom through the next measured LEDs on each side (gaps up to 8) or linearly;
     * up to [MAX_EXTRAPOLATION] steps past either end along the last measured step; UNSEEN
     * beyond that (a WLED LED count larger than the string).
     */
    fun fillGaps(ledCount: Int, measured: Map<Int, LedPoint>): List<LedPoint> {
        val anchors = measured.keys.filter { it in 0 until ledCount }.sorted()
        fun pos(i: Int) = measured[i]!!.position()
        fun interpolated(i: Int, p: Vec3, gap: Int) =
            LedPoint(
                index = i, x = p.x, y = p.y, z = p.z, status = LedStatus.INTERPOLATED,
                confidence = (0.85 * Math.pow(0.9, gap - 1.0)).coerceIn(0.15, 0.85)
            )
        return (0 until ledCount).map { i ->
            measured[i]?.let { return@map it }
            if (anchors.isEmpty()) return@map LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
            val k = anchors.binarySearch(i).let { -it - 1 }
            when {
                k == 0 || k == anchors.size -> {
                    val (end, next) = if (k == 0) anchors[0] to anchors.getOrNull(1) else anchors.last() to anchors.getOrNull(anchors.size - 2)
                    val gap = kotlin.math.abs(i - end)
                    if (gap > MAX_EXTRAPOLATION) return@map LedPoint(index = i, x = 0.0, y = 0.0, z = 0.0, status = LedStatus.UNSEEN)
                    val step = if (next == null) Vec3.ZERO else (pos(end) - pos(next)) / kotlin.math.abs(end - next).toDouble()
                    interpolated(i, pos(end) + step * gap.toDouble(), gap)
                }
                else -> {
                    val a = anchors[k - 1]
                    val b = anchors[k]
                    val u = (i - a).toDouble() / (b - a)
                    val p =
                        if (k >= 2 && k + 1 < anchors.size && b - a <= 8) {
                            catmullRom(pos(anchors[k - 2]), pos(a), pos(b), pos(anchors[k + 1]), u)
                        } else {
                            pos(a) * (1 - u) + pos(b) * u
                        }
                    interpolated(i, p, b - a)
                }
            }
        }
    }

    private const val MAX_EXTRAPOLATION = 16

    private fun catmullRom(p0: Vec3, p1: Vec3, p2: Vec3, p3: Vec3, t: Double): Vec3 {
        val t2 = t * t
        val t3 = t2 * t
        val c0 = p1 * 2.0
        val c1 = (p2 - p0) * t
        val c2 = (p0 * 2.0 - p1 * 5.0 + p2 * 4.0 - p3) * t2
        val c3 = (p1 * 3.0 - p0 - p2 * 3.0 + p3) * t3
        return (c0 + c1 + c2 + c3) * 0.5
    }

    /**
     * Up direction in camera coordinates (x along sensor columns, y along rows, z forward) from
     * an Android game-rotation-vector sample (x, y, z[, w]) for the back camera with the given
     * SENSOR_ORIENTATION (90: sensor x is the device's down, 270: its up).
     */
    fun gravityUpCamera(rv: FloatArray, sensorOrientation: Int): DoubleArray {
        val q1 = rv[0].toDouble()
        val q2 = rv[1].toDouble()
        val q3 = rv[2].toDouble()
        val q0 = if (rv.size > 3 && rv[3] != 0f) rv[3].toDouble() else sqrt((1 - q1 * q1 - q2 * q2 - q3 * q3).coerceAtLeast(0.0))
        // Third row of SensorManager.getRotationMatrixFromVector: world up in device coordinates.
        val dx = 2 * q1 * q3 - 2 * q2 * q0
        val dy = 2 * q2 * q3 + 2 * q1 * q0
        val dz = 1 - 2 * q1 * q1 - 2 * q2 * q2
        return if (sensorOrientation == 270) doubleArrayOf(dy, dx, -dz) else doubleArrayOf(-dy, -dx, -dz)
    }

    /**
     * Camera orientation (row-major camera -> world rotation; world z up, heading arbitrary but
     * consistent within a session) from a game-rotation-vector sample, for the back camera with
     * the given SENSOR_ORIENTATION. Consistent with [gravityUpCamera].
     */
    fun worldFromCamera(rv: FloatArray, sensorOrientation: Int): DoubleArray {
        val q1 = rv[0].toDouble()
        val q2 = rv[1].toDouble()
        val q3 = rv[2].toDouble()
        val q0 = if (rv.size > 3 && rv[3] != 0f) rv[3].toDouble() else sqrt((1 - q1 * q1 - q2 * q2 - q3 * q3).coerceAtLeast(0.0))
        // SensorManager.getRotationMatrixFromVector: world <- device.
        val d = doubleArrayOf(
            1 - 2 * q2 * q2 - 2 * q3 * q3, 2 * q1 * q2 - 2 * q3 * q0, 2 * q1 * q3 + 2 * q2 * q0,
            2 * q1 * q2 + 2 * q3 * q0, 1 - 2 * q1 * q1 - 2 * q3 * q3, 2 * q2 * q3 - 2 * q1 * q0,
            2 * q1 * q3 - 2 * q2 * q0, 2 * q2 * q3 + 2 * q1 * q0, 1 - 2 * q1 * q1 - 2 * q2 * q2
        )
        // device <- camera: orientation 90 has camera (x, y, z) = device (-y, -x, -z); 270: (y, x, -z).
        val s = if (sensorOrientation == 270) 1.0 else -1.0
        val m = doubleArrayOf(0.0, s, 0.0, s, 0.0, 0.0, 0.0, 0.0, -1.0)
        return CsMath.mul3(d, m)
    }

    private fun unit(a: DoubleArray): DoubleArray? {
        val n = CsMath.norm(a)
        return if (n < 1e-12) null else doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
    }

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun dist(a: DoubleArray, b: DoubleArray): Double {
        val x = a[0] - b[0]
        val y = a[1] - b[1]
        val z = a[2] - b[2]
        return sqrt(x * x + y * y + z * z)
    }

    /** Rotation (row-major) taking unit [a] to unit [b]. */
    internal fun rotationTo(a: DoubleArray, b: DoubleArray): DoubleArray {
        val axis = CsMath.cross(a, b)
        val s = CsMath.norm(axis)
        val c = dot(a, b)
        if (s < 1e-12) {
            if (c > 0) return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
            // 180 degrees about any axis perpendicular to a.
            val p = unit(CsMath.cross(a, if (kotlin.math.abs(a[0]) < 0.9) doubleArrayOf(1.0, 0.0, 0.0) else doubleArrayOf(0.0, 1.0, 0.0)))!!
            return DoubleArray(9) { 2 * p[it / 3] * p[it % 3] - if (it / 3 == it % 3) 1.0 else 0.0 }
        }
        val ang = kotlin.math.atan2(s, c)
        return CsMath.rodrigues(doubleArrayOf(axis[0] / s * ang, axis[1] / s * ang, axis[2] / s * ang))
    }
}
