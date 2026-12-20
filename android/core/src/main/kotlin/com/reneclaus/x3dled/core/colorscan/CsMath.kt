package com.reneclaus.x3dled.core.colorscan

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.ejml.data.DMatrixRMaj
import org.ejml.dense.row.CommonOps_DDRM
import org.ejml.dense.row.SingularOps_DDRM
import org.ejml.dense.row.factory.DecompositionFactory_DDRM
import org.ejml.dense.row.factory.LinearSolverFactory_DDRM

/**
 * Linear algebra for the color scan. Decompositions and solvers come from EJML; matrices are
 * row-major `DoubleArray`s (wrapped, not copied, where EJML allows). The 3-vector helpers and
 * Rodrigues rotation are kept here because EJML's core has no geometry utilities.
 */
object CsMath {
    /** Unit vector minimizing |A x| for A (rows x n), from the SVD's smallest singular value. */
    fun nullVector(a: DoubleArray, rows: Int, n: Int): DoubleArray {
        val m = DMatrixRMaj.wrap(rows, n, a.copyOf(rows * n))
        // A thin SVD needs rows >= n; pad with zero rows (they do not change the null space).
        val padded = if (rows >= n) m else DMatrixRMaj(n, n).also { CommonOps_DDRM.insert(m, it, 0, 0) }
        val svd = DecompositionFactory_DDRM.svd(padded.numRows, n, false, true, true)
        require(svd.decompose(padded)) { "SVD failed" }
        return SingularOps_DDRM.nullVector(svd, true, null).data.copyOf(n)
    }

    /**
     * Solves SPD [a] (n x n) x = [b] by Cholesky; the solution is written into [b]. Returns false
     * when [a] is not positive definite. [a] may be overwritten.
     */
    fun choleskySolve(a: DoubleArray, b: DoubleArray, n: Int): Boolean {
        val solver = LinearSolverFactory_DDRM.chol(n)
        if (!solver.setA(DMatrixRMaj.wrap(n, n, a))) return false
        val x = DMatrixRMaj(n, 1)
        solver.solve(DMatrixRMaj.wrap(n, 1, b.copyOf()), x)
        for (i in 0 until n) {
            if (x.data[i].isNaN()) return false
            b[i] = x.data[i]
        }
        return true
    }

    /** 3x3 SVD: (U, singular values descending, V) with A = U diag(s) V^T. */
    fun svd3(a: DoubleArray): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val svd = DecompositionFactory_DDRM.svd(3, 3, true, true, false)
        require(svd.decompose(DMatrixRMaj.wrap(3, 3, a.copyOf()))) { "SVD failed" }
        val u = svd.getU(null, false)
        val v = svd.getV(null, false)
        val w = svd.getW(null)
        SingularOps_DDRM.descendingOrder(u, false, w, v, false)
        return Triple(u.data.copyOf(), doubleArrayOf(w[0, 0], w[1, 1], w[2, 2]), v.data.copyOf())
    }

    /** Nearest rotation to [m] (polar decomposition through the SVD), det = +1. */
    fun orthonormalize(m: DoubleArray): DoubleArray {
        val (u, _, v) = svd3(m)
        var r = mul3(u, transpose3(v))
        if (det3(r) < 0) {
            val u2 = u.copyOf()
            u2[2] = -u2[2]
            u2[5] = -u2[5]
            u2[8] = -u2[8]
            r = mul3(u2, transpose3(v))
        }
        return r
    }

    fun mul3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val c = DMatrixRMaj(3, 3)
        CommonOps_DDRM.mult(DMatrixRMaj.wrap(3, 3, a), DMatrixRMaj.wrap(3, 3, b), c)
        return c.data
    }

    fun transpose3(a: DoubleArray) =
        doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

    fun det3(a: DoubleArray) = CommonOps_DDRM.det(DMatrixRMaj.wrap(3, 3, a.copyOf()))

    fun mulVec3(a: DoubleArray, x: DoubleArray) =
        doubleArrayOf(
            a[0] * x[0] + a[1] * x[1] + a[2] * x[2],
            a[3] * x[0] + a[4] * x[1] + a[5] * x[2],
            a[6] * x[0] + a[7] * x[1] + a[8] * x[2]
        )

    fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    fun norm(a: DoubleArray) = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])

    /** Rotation vector -> row-major rotation matrix (Rodrigues). */
    fun rodrigues(w: DoubleArray): DoubleArray {
        val th = norm(w)
        if (th < 1e-12) return doubleArrayOf(1.0, -w[2], w[1], w[2], 1.0, -w[0], -w[1], w[0], 1.0)
        val k = doubleArrayOf(w[0] / th, w[1] / th, w[2] / th)
        val c = cos(th)
        val s = sin(th)
        val t = 1 - c
        return doubleArrayOf(
            c + k[0] * k[0] * t, k[0] * k[1] * t - k[2] * s, k[0] * k[2] * t + k[1] * s,
            k[1] * k[0] * t + k[2] * s, c + k[1] * k[1] * t, k[1] * k[2] * t - k[0] * s,
            k[2] * k[0] * t - k[1] * s, k[2] * k[1] * t + k[0] * s, c + k[2] * k[2] * t
        )
    }

    /** Inverse of a 3x3, or null if singular. */
    fun invert3(m: DoubleArray): DoubleArray? {
        val out = DMatrixRMaj(3, 3)
        return if (CommonOps_DDRM.invert(DMatrixRMaj.wrap(3, 3, m.copyOf()), out)) out.data else null
    }
}
