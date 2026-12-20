package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.CsMath
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * One camera frame's spots for the phone tracker: where each lit dot is (buffer pixels and undistorted
 * normalized camera coordinates, x right and y down in the buffer), how bright and what color,
 * with the rotation sensor's reading for the frame.
 */
class SpotFrame(
    /** Mid-exposure time (System.nanoTime clock). */
    val timeNs: Long,
    val exposureNs: Long,
    /** Rows are read this long apart from top to bottom (rolling shutter). */
    val rollingSkewNs: Long,
    /** The rotation sensor (device to sensor world, row-major) at mid-exposure. */
    val rot: DoubleArray,
    val n: Int,
    val px: FloatArray,
    val py: FloatArray,
    val x: DoubleArray,
    val y: DoubleArray,
    /** Brightest channel at the spot, 0..255. */
    val peak: FloatArray,
    /** Detector strength (curvature); spots come strongest first. */
    val strength: FloatArray,
    /** The spot's color (halo of unsaturated pixels where there is one), 0..255. */
    val r: FloatArray,
    val g: FloatArray,
    val b: FloatArray,
    /** Focal length in buffer pixels, and the buffer's size. */
    val fxPx: Double,
    val width: Int,
    val height: Int
) {
    companion object {
        /** A frame from raw spots (buffer pixels), undistorted with [k]. */
        fun of(
            timeNs: Long,
            exposureNs: Long,
            rollingSkewNs: Long,
            rot: DoubleArray,
            spots: RawSpots,
            k: ColorScanSession.Intrinsics,
            width: Int,
            height: Int
        ): SpotFrame {
            val n = spots.n
            val x = DoubleArray(n)
            val y = DoubleArray(n)
            for (i in 0 until n) {
                val (a, b) = ColorScanSession.undistort(spots.px[i].toDouble(), spots.py[i].toDouble(), k)
                x[i] = a
                y[i] = b
            }
            return SpotFrame(
                timeNs, exposureNs, rollingSkewNs, rot, n, spots.px, spots.py, x, y, spots.peak, spots.strength,
                spots.r, spots.g, spots.b, k.fx, width, height
            )
        }
    }
}

/** Spots as a detector reports them: buffer pixels, strongest first. */
class RawSpots(
    val n: Int,
    val px: FloatArray,
    val py: FloatArray,
    val peak: FloatArray,
    val strength: FloatArray,
    val r: FloatArray,
    val g: FloatArray,
    val b: FloatArray
) {
    companion object {
        val NONE = RawSpots(0, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
    }
}

/** Small rotation helpers (row-major 3x3). */
internal object Rot3 {
    /** The rotation vector of [r] (axis times angle). */
    fun log(r: DoubleArray): DoubleArray {
        val tr = (r[0] + r[4] + r[8] - 1) / 2
        val th = acos(tr.coerceIn(-1.0, 1.0))
        val vx = r[7] - r[5]
        val vy = r[2] - r[6]
        val vz = r[3] - r[1]
        if (th < 1e-9) return doubleArrayOf(vx / 2, vy / 2, vz / 2)
        val s = 2 * kotlin.math.sin(th)
        if (s < 1e-6) {
            // Near 180 degrees: from the diagonal.
            val ax = sqrt(((r[0] + 1) / 2).coerceAtLeast(0.0))
            val ay = sqrt(((r[4] + 1) / 2).coerceAtLeast(0.0)) * (if (r[1] < 0) -1 else 1)
            val az = sqrt(((r[8] + 1) / 2).coerceAtLeast(0.0)) * (if (r[2] < 0) -1 else 1)
            return doubleArrayOf(ax * th, ay * th, az * th)
        }
        return doubleArrayOf(vx / s * th, vy / s * th, vz / s * th)
    }

    fun angle(a: DoubleArray, b: DoubleArray): Double = CsMath.norm(log(CsMath.mul3(a, CsMath.transpose3(b))))

    fun mul(a: DoubleArray, b: DoubleArray) = CsMath.mul3(a, b)

    fun t(a: DoubleArray) = CsMath.transpose3(a)

    fun exp(w: DoubleArray) = CsMath.rodrigues(w)

    /** Angle (radians) between two vectors. */
    fun vecAngle(a: DoubleArray, b: DoubleArray): Double {
        val d = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (CsMath.norm(a) * CsMath.norm(b)).coerceAtLeast(1e-12)
        return acos(d.coerceIn(-1.0, 1.0))
    }
}
