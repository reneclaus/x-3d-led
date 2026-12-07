package com.x3dled.core.model

import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/**
 * 3D vector in meters (world Z-up frame or camera optical frame).
 */
@Serializable
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    operator fun times(scalar: Double): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)

    operator fun div(scalar: Double): Vec3 = Vec3(x / scalar, y / scalar, z / scalar)

    fun dot(other: Vec3): Double = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )

    fun normSq(): Double = x * x + y * y + z * z

    fun norm(): Double = sqrt(normSq())

    fun normalized(): Vec3 {
        val len = norm()
        return if (len > 1e-12) this / len else Vec3(0.0, 0.0, 0.0)
    }

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
    }
}

/**
 * Unit quaternion representing a 3D rotation `(qx, qy, qz, qw)`.
 */
@Serializable
data class Quaternion(val qx: Double, val qy: Double, val qz: Double, val qw: Double) {
    fun normalized(): Quaternion {
        val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        return if (len > 1e-12) {
            Quaternion(qx / len, qy / len, qz / len, qw / len)
        } else {
            IDENTITY
        }
    }

    fun conjugate(): Quaternion = Quaternion(-qx, -qy, -qz, qw)

    /**
     * Converts this unit quaternion to a row-major 3x3 rotation matrix `DoubleArray(9)`.
     */
    fun toRotationMatrix(): DoubleArray {
        val n = normalized()
        val x = n.qx
        val y = n.qy
        val z = n.qz
        val w = n.qw
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val xw = x * w
        val yw = y * w
        val zw = z * w
        return doubleArrayOf(
            1.0 - 2.0 * (yy + zz),
            2.0 * (xy - zw),
            2.0 * (xz + yw),
            2.0 * (xy + zw),
            1.0 - 2.0 * (xx + zz),
            2.0 * (yz - xw),
            2.0 * (xz - yw),
            2.0 * (yz + xw),
            1.0 - 2.0 * (xx + yy)
        )
    }

    /**
     * Rotates vector [v] by this quaternion (`R * v`).
     */
    fun rotate(v: Vec3): Vec3 {
        val m = toRotationMatrix()
        return Vec3(
            m[0] * v.x + m[1] * v.y + m[2] * v.z,
            m[3] * v.x + m[4] * v.y + m[5] * v.z,
            m[6] * v.x + m[7] * v.y + m[8] * v.z
        )
    }

    /**
     * Rotates vector [v] by the inverse rotation (`R^T * v`).
     */
    fun rotateInverse(v: Vec3): Vec3 {
        val m = toRotationMatrix()
        return Vec3(
            m[0] * v.x + m[3] * v.y + m[6] * v.z,
            m[1] * v.x + m[4] * v.y + m[7] * v.z,
            m[2] * v.x + m[5] * v.y + m[8] * v.z
        )
    }

    operator fun times(other: Quaternion): Quaternion {
        val w1 = qw
        val x1 = qx
        val y1 = qy
        val z1 = qz
        val w2 = other.qw
        val x2 = other.qx
        val y2 = other.qy
        val z2 = other.qz
        return Quaternion(
            qx = w1 * x2 + x1 * w2 + y1 * z2 - z1 * y2,
            qy = w1 * y2 - x1 * z2 + y1 * w2 + z1 * x2,
            qz = w1 * z2 + x1 * y2 - y1 * x2 + z1 * w2,
            qw = w1 * w2 - x1 * x2 - y1 * y2 - z1 * z2
        ).normalized()
    }

    companion object {
        val IDENTITY = Quaternion(0.0, 0.0, 0.0, 1.0)

        /**
         * Creates a unit quaternion from a row-major 3x3 rotation matrix.
         */
        fun fromRotationMatrix(m: DoubleArray): Quaternion {
            require(m.size == 9) { "Rotation matrix must have 9 elements" }
            val trace = m[0] + m[4] + m[8]
            val qx: Double
            val qy: Double
            val qz: Double
            val qw: Double
            if (trace > 0.0) {
                val s = sqrt(trace + 1.0) * 2.0
                qw = 0.25 * s
                qx = (m[7] - m[5]) / s
                qy = (m[2] - m[6]) / s
                qz = (m[3] - m[1]) / s
            } else if (m[0] > m[4] && m[0] > m[8]) {
                val s = sqrt(1.0 + m[0] - m[4] - m[8]) * 2.0
                qw = (m[7] - m[5]) / s
                qx = 0.25 * s
                qy = (m[1] + m[3]) / s
                qz = (m[2] + m[6]) / s
            } else if (m[4] > m[8]) {
                val s = sqrt(1.0 + m[4] - m[0] - m[8]) * 2.0
                qw = (m[2] - m[6]) / s
                qx = (m[1] + m[3]) / s
                qy = 0.25 * s
                qz = (m[5] + m[7]) / s
            } else {
                val s = sqrt(1.0 + m[8] - m[0] - m[4]) * 2.0
                qw = (m[3] - m[1]) / s
                qx = (m[2] + m[6]) / s
                qy = (m[5] + m[7]) / s
                qz = 0.25 * s
            }
            return Quaternion(qx, qy, qz, qw).normalized()
        }
    }
}
