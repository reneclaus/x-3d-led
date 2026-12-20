package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.CsMath
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A camera pose: `x_cam = R X + t` for a tree-frame point X, camera axes x right, y down, z
 * forward (the image buffer's axes). [r] is row-major 3x3.
 */
class CamPose(val r: DoubleArray, val t: DoubleArray) {
    /** The camera's position in the tree frame: -R^T t. */
    fun center(): DoubleArray {
        val c = CsMath.mulVec3(CsMath.transpose3(r), t)
        return doubleArrayOf(-c[0], -c[1], -c[2])
    }

    /** The image of [p] in normalized camera coordinates (x/z, y/z), or null behind the camera. */
    fun project(p: DoubleArray): DoubleArray? {
        val c = CsMath.mulVec3(r, p)
        val z = c[2] + t[2]
        if (z <= 1e-6) return null
        return doubleArrayOf((c[0] + t[0]) / z, (c[1] + t[1]) / z)
    }
}

/**
 * Perspective-n-point: the camera pose from known 3D points and where they appear in the image
 * (normalized camera coordinates, i.e. already divided by the focal length). DLT inside RANSAC,
 * then Gauss-Newton with a Huber loss on the inliers. The same method the scan solver uses for
 * registering keyframes, kept separate so the lock can call it on its own.
 */
object Pnp {
    class Result(val pose: CamPose, val inliers: IntArray, val rmsNorm: Double)

    /**
     * @param obj tree-frame points, one `DoubleArray(3)` each.
     * @param img matching image points, `2 * obj.size` values (x, y).
     * @param thr inlier radius in normalized units (pixels / focal length in pixels).
     */
    fun solve(
        obj: Array<DoubleArray>,
        img: DoubleArray,
        thr: Double,
        iterations: Int = 300,
        seed: Int = 1,
        minInliers: Int = 8
    ): Result? {
        val n = obj.size
        if (n < maxOf(6, minInliers)) return null
        val rng = Random(seed)
        var best: CamPose? = null
        var bestIn = 0
        val idx = IntArray(6)
        repeat(iterations) {
            sample(rng, n, idx)
            val p = dltPose(obj, img, idx) ?: return@repeat
            val c = countInliers(p, obj, img, thr)
            if (c > bestIn) {
                bestIn = c
                best = p
            }
        }
        var p = best ?: return null
        if (bestIn < minInliers) return null
        repeat(3) {
            val inl = inliers(p, obj, img, thr)
            if (inl.size < 6) return null
            p = refine(p, obj, img, inl, thr)
        }
        val inl = inliers(p, obj, img, thr)
        if (inl.size < minInliers) return null
        return Result(p, inl, rms(p, obj, img, inl))
    }

    fun inliers(p: CamPose, obj: Array<DoubleArray>, img: DoubleArray, thr: Double): IntArray =
        obj.indices.filter { err(p, obj[it], img[2 * it], img[2 * it + 1]) < thr }.toIntArray()

    fun rms(p: CamPose, obj: Array<DoubleArray>, img: DoubleArray, use: IntArray): Double {
        if (use.isEmpty()) return Double.MAX_VALUE
        var s = 0.0
        for (i in use) {
            val e = err(p, obj[i], img[2 * i], img[2 * i + 1])
            s += e * e
        }
        return sqrt(s / use.size)
    }

    private fun countInliers(p: CamPose, obj: Array<DoubleArray>, img: DoubleArray, thr: Double) =
        obj.indices.count { err(p, obj[it], img[2 * it], img[2 * it + 1]) < thr }

    private fun err(p: CamPose, x: DoubleArray, u: Double, v: Double): Double {
        val q = p.project(x) ?: return Double.MAX_VALUE
        val dx = q[0] - u
        val dy = q[1] - v
        return sqrt(dx * dx + dy * dy)
    }

    private fun sample(rng: Random, n: Int, out: IntArray) {
        var k = 0
        while (k < out.size) {
            val c = rng.nextInt(n)
            if ((0 until k).none { out[it] == c }) out[k++] = c
        }
    }

    /** DLT camera from >= 6 points (object points centered and scaled for conditioning). */
    private fun dltPose(obj: Array<DoubleArray>, img: DoubleArray, idx: IntArray): CamPose? {
        val c = DoubleArray(3)
        for (i in idx) for (k in 0 until 3) c[k] += obj[i][k] / idx.size
        var s = 0.0
        for (i in idx) for (k in 0 until 3) s += (obj[i][k] - c[k]) * (obj[i][k] - c[k])
        s = sqrt(s / idx.size).coerceAtLeast(1e-9)
        val a = DoubleArray(idx.size * 2 * 12)
        for ((row, i) in idx.withIndex()) {
            val x3 = (obj[i][0] - c[0]) / s
            val y3 = (obj[i][1] - c[1]) / s
            val z3 = (obj[i][2] - c[2]) / s
            val u = img[2 * i]
            val v = img[2 * i + 1]
            val o1 = (2 * row) * 12
            val o2 = (2 * row + 1) * 12
            a[o1] = x3; a[o1 + 1] = y3; a[o1 + 2] = z3; a[o1 + 3] = 1.0
            a[o1 + 8] = -u * x3; a[o1 + 9] = -u * y3; a[o1 + 10] = -u * z3; a[o1 + 11] = -u
            a[o2 + 4] = x3; a[o2 + 5] = y3; a[o2 + 6] = z3; a[o2 + 7] = 1.0
            a[o2 + 8] = -v * x3; a[o2 + 9] = -v * y3; a[o2 + 10] = -v * z3; a[o2 + 11] = -v
        }
        val p = runCatching { CsMath.nullVector(a, idx.size * 2, 12) }.getOrNull() ?: return null
        val mm = doubleArrayOf(p[0], p[1], p[2], p[4], p[5], p[6], p[8], p[9], p[10])
        val sign = if (CsMath.det3(mm) < 0) -1.0 else 1.0
        for (k in 0 until 9) mm[k] *= sign
        val r = CsMath.orthonormalize(mm)
        val t = solveTranslation(r, obj, img, idx) ?: return null
        // Reject the mirrored solution: points must lie in front of the camera.
        val front = idx.count { CsMath.mulVec3(r, obj[it])[2] + t[2] > 0 }
        return if (front >= idx.size - 1) CamPose(r, t) else null
    }

    /** Least-squares t for fixed R from x cross (R X + t) = 0. */
    private fun solveTranslation(r: DoubleArray, obj: Array<DoubleArray>, img: DoubleArray, idx: IntArray): DoubleArray? {
        val ata = DoubleArray(9)
        val atb = DoubleArray(3)
        for (i in idx) {
            val rx = CsMath.mulVec3(r, obj[i])
            val x = img[2 * i]
            val y = img[2 * i + 1]
            val rows = arrayOf(doubleArrayOf(1.0, 0.0, -x), doubleArrayOf(0.0, 1.0, -y))
            val rhs = doubleArrayOf(x * rx[2] - rx[0], y * rx[2] - rx[1])
            for (q in 0 until 2) {
                for (a in 0 until 3) {
                    atb[a] += rows[q][a] * rhs[q]
                    for (b in 0 until 3) ata[a * 3 + b] += rows[q][a] * rows[q][b]
                }
            }
        }
        return if (CsMath.choleskySolve(ata, atb, 3)) atb else null
    }

    /** Gauss-Newton (Huber) on a pose with a left rotation perturbation. */
    fun refine(p0: CamPose, obj: Array<DoubleArray>, img: DoubleArray, use: IntArray, huber: Double): CamPose {
        var r = p0.r.copyOf()
        val t = p0.t.copyOf()
        val h = DoubleArray(36)
        val g = DoubleArray(6)
        val j0 = DoubleArray(6)
        val j1 = DoubleArray(6)
        repeat(15) {
            h.fill(0.0)
            g.fill(0.0)
            for (i in use) {
                val o = obj[i]
                val rx0 = r[0] * o[0] + r[1] * o[1] + r[2] * o[2]
                val rx1 = r[3] * o[0] + r[4] * o[1] + r[5] * o[2]
                val rx2 = r[6] * o[0] + r[7] * o[1] + r[8] * o[2]
                val y0 = rx0 + t[0]
                val y1 = rx1 + t[1]
                val y2 = rx2 + t[2]
                if (y2 <= 1e-9) continue
                val iz = 1.0 / y2
                val ex = y0 * iz - img[2 * i]
                val ey = y1 * iz - img[2 * i + 1]
                val en = sqrt(ex * ex + ey * ey)
                val w = if (en <= huber) 1.0 else huber / en
                // dy/d(delta) = -[rx]x, dy/dt = I; de/dy = [1/z 0 -y0/z^2; 0 1/z -y1/z^2].
                val a = y0 * iz * iz
                val b = y1 * iz * iz
                // Rows of dy/d(params): dy0 = (0, rx2, -rx1, 1, 0, 0), dy1 = (-rx2, 0, rx0, 0, 1, 0),
                // dy2 = (rx1, -rx0, 0, 0, 0, 1).
                j0[0] = -a * rx1; j0[1] = iz * rx2 + a * rx0; j0[2] = -iz * rx1
                j0[3] = iz; j0[4] = 0.0; j0[5] = -a
                j1[0] = -iz * rx2 - b * rx1; j1[1] = b * rx0; j1[2] = iz * rx0
                j1[3] = 0.0; j1[4] = iz; j1[5] = -b
                for (p in 0 until 6) {
                    g[p] += w * (j0[p] * ex + j1[p] * ey)
                    for (q in p until 6) h[p * 6 + q] += w * (j0[p] * j0[q] + j1[p] * j1[q])
                }
            }
            for (p in 0 until 6) for (q in 0 until p) h[p * 6 + q] = h[q * 6 + p]
            for (k in 0 until 6) h[k * 6 + k] *= 1.0 + 1e-6
            if (!CsMath.choleskySolve(h, g, 6)) return CamPose(r, t)
            r = CsMath.mul3(CsMath.rodrigues(doubleArrayOf(-g[0], -g[1], -g[2])), r)
            for (k in 0 until 3) t[k] -= g[3 + k]
            if (g.all { abs(it) < 1e-9 }) return CamPose(r, t)
        }
        return CamPose(r, t)
    }
}
