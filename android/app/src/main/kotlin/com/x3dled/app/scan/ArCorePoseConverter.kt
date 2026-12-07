package com.x3dled.app.scan

import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.Quaternion
import com.x3dled.core.model.Vec3
import kotlin.math.sqrt

/**
 * Converts ARCore 6-DoF camera-to-world poses into `x-3d-led`'s Z-up world / OpenCV optical frame.
 *
 * - ARCore world frame: `+X` right, `+Y` up (gravity), `-Z` initial forward.
 * - ARCore camera frame: `+X` right, `+Y` up, `-Z` forward.
 * - `x-3d-led` world frame: `+X` right, `+Y` forward, `+Z` up (gravity).
 * - `x-3d-led` camera optical frame: `+X` right, `+Y` down, `+Z` forward (OpenCV).
 */
object ArCorePoseConverter {
    private val s = sqrt(0.5)

    // Rx(+90 deg): maps (x, y, z)_arWorld -> (x, -z, y)_zUp
    private val qArWorldToZUp = Quaternion(s, 0.0, 0.0, s)

    // Rx(180 deg): maps (x, y, z)_cvCam -> (x, -y, -z)_arCam
    private val qCvCamToArCam = Quaternion(1.0, 0.0, 0.0, 0.0)

    fun convertPoint(arX: Double, arY: Double, arZ: Double): Vec3 = Vec3(arX, -arZ, arY)

    fun convert(
        arTx: Double,
        arTy: Double,
        arTz: Double,
        arQx: Double,
        arQy: Double,
        arQz: Double,
        arQw: Double
    ): CameraPose {
        val tAr = Vec3(arTx, arTy, arTz)
        val tZUp = qArWorldToZUp.rotate(tAr)
        val qArC2W = Quaternion(arQx, arQy, arQz, arQw).normalized()
        val qZUpCv = (qArWorldToZUp * qArC2W * qCvCamToArCam).normalized()
        return CameraPose.fromPositionAndOrientation(tZUp, qZUpCv)
    }
}
