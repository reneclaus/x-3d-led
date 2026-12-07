package com.x3dled.core.model

import kotlinx.serialization.Serializable

/**
 * 2D pixel coordinate `(u, v)`.
 */
data class PixelPoint(val u: Double, val v: Double)

/**
 * World-space 3D viewing ray `(origin, direction)`.
 */
data class Ray3(val origin: Vec3, val direction: Vec3)

/**
 * Pinhole camera intrinsics.
 */
@Serializable
data class CameraIntrinsics(
    val width: Int,
    val height: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double
) {
    /**
     * Converts pixel `(u, v)` into normalized camera coordinates `(x, y, 1)`.
     */
    fun pixelToNormalizedCamera(u: Double, v: Double): Vec3 =
        Vec3((u - cx) / fx, (v - cy) / fy, 1.0)

    /**
     * Projects a 3D point in camera optical frame (`+X` right, `+Y` down, `+Z` forward).
     * Returns `null` if behind the camera (`z <= 1e-6`).
     */
    fun projectCameraPoint(pCam: Vec3): PixelPoint? {
        if (pCam.z <= 1e-6) return null
        return PixelPoint(
            u = fx * (pCam.x / pCam.z) + cx,
            v = fy * (pCam.y / pCam.z) + cy
        )
    }

    fun contains(u: Double, v: Double): Boolean =
        u >= 0.0 && u < width.toDouble() && v >= 0.0 && v < height.toDouble()
}

/**
 * Camera-to-world 6-DoF pose `(R_c2w, t_c2w)`.
 * World frame is right-handed Z-up in meters; camera optical frame is OpenCV (`+X` right, `+Y` down, `+Z` forward).
 */
@Serializable
data class CameraPose(
    val tx: Double,
    val ty: Double,
    val tz: Double,
    val qx: Double,
    val qy: Double,
    val qz: Double,
    val qw: Double
) {
    fun position(): Vec3 = Vec3(tx, ty, tz)

    fun orientation(): Quaternion = Quaternion(qx, qy, qz, qw).normalized()

    /**
     * Transforms a world-space point into the camera optical frame: `R^T * (pWorld - t)`.
     */
    fun worldToCamera(pWorld: Vec3): Vec3 = orientation().rotateInverse(pWorld - position())

    /**
     * Transforms a camera-space point into the world frame: `R * pCam + t`.
     */
    fun cameraToWorld(pCam: Vec3): Vec3 = orientation().rotate(pCam) + position()

    /**
     * Projects a world-space 3D point into pixel coordinates using [intrinsics].
     */
    fun projectWorldPoint(pWorld: Vec3, intrinsics: CameraIntrinsics): PixelPoint? =
        intrinsics.projectCameraPoint(worldToCamera(pWorld))

    /**
     * Back-projects pixel `(u, v)` to a world-space unit ray originating at the camera center.
     */
    fun backProjectRay(u: Double, v: Double, intrinsics: CameraIntrinsics): Ray3 {
        val dirCam = intrinsics.pixelToNormalizedCamera(u, v).normalized()
        val dirWorld = orientation().rotate(dirCam).normalized()
        return Ray3(origin = position(), direction = dirWorld)
    }

    /**
     * Warps a pixel `(u, v)` from `this` pose to [targetPose] assuming approximate scene [depthMeters].
     */
    fun warpPixelTo(
        u: Double,
        v: Double,
        intrinsics: CameraIntrinsics,
        targetPose: CameraPose,
        depthMeters: Double
    ): PixelPoint? {
        val dirCam = intrinsics.pixelToNormalizedCamera(u, v).normalized()
        val pWorld = cameraToWorld(dirCam * depthMeters)
        return targetPose.projectWorldPoint(pWorld, intrinsics)
    }

    companion object {
        val IDENTITY = CameraPose(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)

        fun fromPositionAndOrientation(position: Vec3, orientation: Quaternion): CameraPose {
            val q = orientation.normalized()
            return CameraPose(position.x, position.y, position.z, q.qx, q.qy, q.qz, q.qw)
        }

        /**
         * Builds a camera-to-world pose at [eye] looking toward [target] with world `+Z` up.
         */
        fun lookAt(eye: Vec3, target: Vec3, worldUp: Vec3 = Vec3(0.0, 0.0, 1.0)): CameraPose {
            val zAxis = (target - eye).normalized()
            val xAxis = zAxis.cross(worldUp).normalized()
            val yAxis = zAxis.cross(xAxis).normalized()
            // Columns of R_c2w are xAxis, yAxis, zAxis in world frame
            val rot =
                doubleArrayOf(
                    xAxis.x,
                    yAxis.x,
                    zAxis.x,
                    xAxis.y,
                    yAxis.y,
                    zAxis.y,
                    xAxis.z,
                    yAxis.z,
                    zAxis.z
                )
            return fromPositionAndOrientation(eye, Quaternion.fromRotationMatrix(rot))
        }
    }
}
