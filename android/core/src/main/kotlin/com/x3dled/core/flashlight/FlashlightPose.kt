package com.x3dled.core.flashlight

import com.x3dled.core.anim.FlashlightAim
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * How the camera sees: [tanHalfX] / [tanHalfY] are tan(half the field of view) along the image
 * buffer's x / y axes, and [sensorOrientation] is the clockwise rotation (0/90/180/270) that turns
 * the buffer upright on a phone held in its natural orientation.
 */
data class CameraModel(val tanHalfX: Double, val tanHalfY: Double, val sensorOrientation: Int)

/**
 * Tracks where the phone is, and which way it points, in the tree's frame (meters, z up, trunk on
 * x = y = 0).
 *
 * The rotation sensor gives the phone's orientation; its heading is arbitrary, so the tree frame
 * is defined by the first reading: the phone starts [standoff] meters from the tree, facing it,
 * and that side becomes the tree's front. After that the camera refines the position: the lit tree
 * appears at some place and size in the image, which fixes the phone's bearing from the tree and
 * its distance (the tree's height is known). When the tree is out of view the last position holds
 * and only the orientation keeps tracking.
 */
class FlashlightPose(
    private val treeHeight: Double,
    private val camera: CameraModel,
    private val standoff: Double = 2.2,
    private val eyeHeight: Double = 1.3
) {
    private var px = 0.0
    private var py = 0.0
    private var pz = eyeHeight
    private var initialized = false
    /** Whether [calibrate] has pinned the position (else it is a guess from the first reading). */
    var calibrated = false
        private set
    private var cosYaw = 1.0
    private var sinYaw = 0.0
    // Where [calibrate] last put the phone; [update] eases towards it (see [easeSec]).
    private val target = DoubleArray(3)
    private var targetCos = 1.0
    private var targetSin = 0.0
    private var lastUpdateNs = Long.MIN_VALUE
    // Correction to the sensor's tilt (see PassiveLocalizer.Fix.tilt), eased like the rest.
    private val tilt = DoubleArray(3)
    private val targetTilt = DoubleArray(3)

    /**
     * After the first, a new calibration is eased in over about this long rather than jumping
     * the beam: each camera fix moves the position and heading a little.
     */
    var easeSec = 0.25

    /**
     * Pins the phone at [eye] (tree frame) with the rotation sensor's frame turned by [yawRad]
     * about the vertical from the tree's, as found by a lock. After that the position is held (the
     * viewer sits still and waves the phone) and only the orientation follows the sensor.
     */
    fun calibrate(eye: DoubleArray, yawRad: Double) {
        target[0] = eye[0]
        target[1] = eye[1]
        target[2] = eye[2]
        targetCos = kotlin.math.cos(yawRad)
        targetSin = kotlin.math.sin(yawRad)
        if (!calibrated || easeSec <= 0) {
            px = eye[0]
            py = eye[1]
            pz = eye[2]
            cosYaw = targetCos
            sinYaw = targetSin
        }
        calibrated = true
        initialized = true
    }

    /**
     * Corrects the sensor's tilt by the rotation vector [t] (radians, sensor world frame: the
     * phone's true orientation is `rodrigues(t) * rot`), as the camera measured it.
     */
    fun setTilt(t: DoubleArray) {
        for (i in 0 until 3) targetTilt[i] = t[i]
    }

    /**
     * @param rot the device-to-world rotation, row-major 3x3 (as Android's rotation matrix).
     * @param timeNs now (any monotonic clock), for easing towards the last calibration.
     */
    fun update(rawRot: DoubleArray, blob: TreeBlob?, timeNs: Long = System.nanoTime()): FlashlightAim {
        if (calibrated && easeSec > 0) {
            val dt = if (lastUpdateNs == Long.MIN_VALUE) 0.0 else ((timeNs - lastUpdateNs) / 1e9).coerceIn(0.0, 1.0)
            val a = 1 - kotlin.math.exp(-dt / easeSec)
            for (i in 0 until 3) tilt[i] += (targetTilt[i] - tilt[i]) * a
            px += (target[0] - px) * a
            py += (target[1] - py) * a
            pz += (target[2] - pz) * a
            val c = cosYaw + (targetCos - cosYaw) * a
            val s = sinYaw + (targetSin - sinYaw) * a
            val l = hypot(c, s).coerceAtLeast(1e-9)
            cosYaw = c / l
            sinYaw = s / l
        }
        lastUpdateNs = timeNs
        val rot =
            if (tilt[0] == 0.0 && tilt[1] == 0.0 && tilt[2] == 0.0) rawRot
            else com.x3dled.core.colorscan.CsMath.mul3(com.x3dled.core.colorscan.CsMath.rodrigues(tilt), rawRot)
        // The back camera looks along -z of the device frame.
        val gx = -rot[2]
        val gy = -rot[5]
        val fx = cosYaw * gx - sinYaw * gy
        val fy = sinYaw * gx + cosYaw * gy
        val fz = -rot[8]
        if (!initialized) {
            val h = hypot(fx, fy)
            val hx = if (h > 1e-3) fx / h else 0.0
            val hy = if (h > 1e-3) fy / h else 1.0
            px = -standoff * hx
            py = -standoff * hy
            pz = eyeHeight
            initialized = true
        }
        if (!calibrated && blob != null && !blob.touchesEdge) {
            // The tree's height runs along the device's vertical axis, which is the buffer's x axis
            // for a sideways-mounted sensor.
            val sideways = camera.sensorOrientation % 180 != 0
            val spanVert = if (sideways) blob.spanX else blob.spanY
            val tanVert = if (sideways) camera.tanHalfX else camera.tanHalfY
            if (spanVert > 0.12) {
                val dist = (treeHeight / (spanVert * 2.0 * tanVert)).coerceIn(0.8, 8.0)
                val ray = worldRay(rot, blob.cx, blob.cy)
                val ox = -dist * ray[0]
                val oy = -dist * ray[1]
                val oz = treeHeight * 0.5 - dist * ray[2]
                px += (ox - px) * BLEND
                py += (oy - py) * BLEND
                pz += (oz - pz) * BLEND
            }
        }
        val len = sqrt(fx * fx + fy * fy + fz * fz).coerceAtLeast(1e-9)
        return FlashlightAim(px, py, pz, fx / len, fy / len, fz / len)
    }

    /** Unit ray in the world frame through the image point ([nx], [ny]) (center-relative, 0.5 = edge). */
    fun worldRay(rot: DoubleArray, nx: Double, ny: Double): DoubleArray {
        val ax = 2.0 * nx * camera.tanHalfX
        val ay = 2.0 * ny * camera.tanHalfY
        val (right, down) =
            when (((camera.sensorOrientation % 360) + 360) % 360) {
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
        val l = sqrt(wx * wx + wy * wy + wz * wz).coerceAtLeast(1e-9)
        return doubleArrayOf(wx / l, wy / l, wz / l)
    }

    companion object {
        private const val BLEND = 0.15
    }
}
