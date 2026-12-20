package com.reneclaus.x3dled.core.model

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
