package com.reneclaus.x3dled.core.phonetrack

import kotlin.math.sqrt

/**
 * How the camera sees: [tanHalfX] / [tanHalfY] are tan(half the field of view) along the image
 * buffer's x / y axes, and [sensorOrientation] is the clockwise rotation (0/90/180/270) that turns
 * the buffer upright on a phone held in its natural orientation.
 */
data class CameraModel(val tanHalfX: Double, val tanHalfY: Double, val sensorOrientation: Int)

/**
 * Converts between the image buffer's normalized coordinates (x/z, y/z with x right and y down in
 * the buffer) and world directions, given the phone's rotation sensor reading. Shared by the
 * phone tracker's search and the lock: both turn camera pixels into directions in the gyro's frame.
 */
class CameraGeometry(val camera: CameraModel) {
    /** Unit world direction through buffer point ([ax], [ay]) (tangent-plane units). */
    fun toWorld(rot: DoubleArray, ax: Double, ay: Double): DoubleArray {
        val (right, down) =
            when (orientation()) {
                90 -> -ay to ax
                180 -> -ax to -ay
                270 -> ay to -ax
                else -> ax to ay
            }
        // Device frame: x right, y up, z out of the screen; the camera looks along -z.
        val dx = right
        val dy = -down
        val dz = -1.0
        val wx = rot[0] * dx + rot[1] * dy + rot[2] * dz
        val wy = rot[3] * dx + rot[4] * dy + rot[5] * dz
        val wz = rot[6] * dx + rot[7] * dy + rot[8] * dz
        val l = sqrt(wx * wx + wy * wy + wz * wz).coerceAtLeast(1e-12)
        return doubleArrayOf(wx / l, wy / l, wz / l)
    }

    /**
     * The buffer point (tangent-plane units) that world direction [w] falls on, or null when it
     * points away from the camera. Inverse of [toWorld].
     */
    fun fromWorld(rot: DoubleArray, w: DoubleArray): DoubleArray? {
        val dx = rot[0] * w[0] + rot[3] * w[1] + rot[6] * w[2]
        val dy = rot[1] * w[0] + rot[4] * w[1] + rot[7] * w[2]
        val dz = rot[2] * w[0] + rot[5] * w[1] + rot[8] * w[2]
        val fwd = -dz
        if (fwd <= 1e-6) return null
        val right = dx / fwd
        val down = -dy / fwd
        return when (orientation()) {
            90 -> doubleArrayOf(down, -right)
            180 -> doubleArrayOf(-right, -down)
            270 -> doubleArrayOf(-down, right)
            else -> doubleArrayOf(right, down)
        }
    }

    /**
     * [fromWorld] without allocating, for per-pixel use: writes (ax, ay) of the direction
     * ([wx], [wy], [wz]) into [out]; false when it points away from the camera.
     */
    fun fromWorldInto(rot: DoubleArray, wx: Double, wy: Double, wz: Double, out: DoubleArray): Boolean {
        val dx = rot[0] * wx + rot[3] * wy + rot[6] * wz
        val dy = rot[1] * wx + rot[4] * wy + rot[7] * wz
        val fwd = -(rot[2] * wx + rot[5] * wy + rot[8] * wz)
        if (fwd <= 1e-6) return false
        val right = dx / fwd
        val down = -dy / fwd
        when (orientation()) {
            90 -> { out[0] = down; out[1] = -right }
            180 -> { out[0] = -right; out[1] = -down }
            270 -> { out[0] = -down; out[1] = right }
            else -> { out[0] = right; out[1] = down }
        }
        return true
    }

    /**
     * The camera's axes in the sensor's world frame: a row-major 3x3 whose columns are the world
     * directions of the buffer's x (right), y (down) and the viewing direction, so a buffer point
     * (ax, ay) looks along `M (ax, ay, 1)`. Its transpose is the world-to-camera rotation.
     */
    fun axes(rot: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (col in 0 until 3) {
            val ax = if (col == 0) 1.0 else 0.0
            val ay = if (col == 1) 1.0 else 0.0
            val (right, down) =
                when (orientation()) {
                    90 -> -ay to ax
                    180 -> -ax to -ay
                    270 -> ay to -ax
                    else -> ax to ay
                }
            val dx = right
            val dy = -down
            val dz = if (col == 2) -1.0 else 0.0
            out[col] = rot[0] * dx + rot[1] * dy + rot[2] * dz
            out[3 + col] = rot[3] * dx + rot[4] * dy + rot[5] * dz
            out[6 + col] = rot[6] * dx + rot[7] * dy + rot[8] * dz
        }
        return out
    }

    /** Buffer position as a fraction of the image (-0.5..0.5) to tangent-plane units. */
    fun ax(nx: Double) = 2.0 * nx * camera.tanHalfX

    fun ay(ny: Double) = 2.0 * ny * camera.tanHalfY

    private fun orientation() = ((camera.sensorOrientation % 360) + 360) % 360
}
