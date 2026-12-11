package com.x3dled.core.flashlight

import com.x3dled.core.colorscan.CsMath
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LockDecoderTest {
    private val w = 640
    private val h = 480
    private val cam0 = CameraModel(0.62, 0.47, 0)
    private val cam90 = CameraModel(0.47, 0.62, 90)

    /** A spiral cone of LEDs: 1.8 m tall, 0.6 m radius at the base. */
    private fun cone(n: Int = 450): LedCloud {
        val rnd = Random(3)
        val leds =
            (0 until n).map { i ->
                val f = i / (n - 1.0)
                val z = 0.05 + 1.75 * f
                val r = 0.6 * (1 - f) + 0.03 + rnd.nextDouble() * 0.03
                val a = 2 * PI * 14 * f
                LedPoint(i, r * cos(a), r * sin(a), z, status = LedStatus.MEASURED)
            }
        return LedCloud(treeId = "t", ledCount = n, leds = leds)
    }

    /** Camera at [c] looking at [target], upright; world->camera pose. */
    private fun lookAt(c: DoubleArray, target: DoubleArray): CamPose {
        val f = norm(doubleArrayOf(target[0] - c[0], target[1] - c[1], target[2] - c[2]))
        val right = norm(CsMath.cross(f, doubleArrayOf(0.0, 0.0, 1.0)))
        val down = CsMath.cross(f, right)
        val r = doubleArrayOf(right[0], right[1], right[2], down[0], down[1], down[2], f[0], f[1], f[2])
        val rc = CsMath.mulVec3(r, c)
        return CamPose(r, doubleArrayOf(-rc[0], -rc[1], -rc[2]))
    }

    private fun norm(v: DoubleArray): DoubleArray {
        val l = CsMath.norm(v)
        return doubleArrayOf(v[0] / l, v[1] / l, v[2] / l)
    }

    /** The sensor's device-to-world rotation for a camera pose and the given buffer orientation. */
    private fun sensorRot(p: CamPose, orientation: Int): DoubleArray {
        // Camera axes in world (rows of R): right, down, fwd.
        val right = doubleArrayOf(p.r[0], p.r[1], p.r[2])
        val down = doubleArrayOf(p.r[3], p.r[4], p.r[5])
        val fwd = doubleArrayOf(p.r[6], p.r[7], p.r[8])
        // Buffer (ax, ay) -> device (right, down) per orientation, see CameraGeometry.
        val devRight: DoubleArray
        val devDown: DoubleArray
        when (orientation) {
            90 -> { devRight = neg(down); devDown = right }
            else -> { devRight = right; devDown = down }
        }
        val up = neg(devDown)
        val out = neg(fwd)
        return doubleArrayOf(
            devRight[0], up[0], out[0],
            devRight[1], up[1], out[1],
            devRight[2], up[2], out[2]
        )
    }

    private fun neg(v: DoubleArray) = doubleArrayOf(-v[0], -v[1], -v[2])

    private fun render(
        cloud: LedCloud,
        pose: CamPose,
        cam: CameraModel,
        t: Double,
        lagSec: Double,
        rnd: Random
    ): ByteArray {
        val img = FloatArray(w * h) { 18f + rnd.nextFloat() * 3f }
        val zMax = LockSweep.treeHeight(cloud)
        val g = CameraGeometry(cam)
        for (i in cloud.leds.indices) {
            val inten = LockSweep.intensity(cloud, i, t - lagSec, zMax)
            if (inten <= 0.01) continue
            val led = cloud.leds[i]
            val q = pose.project(doubleArrayOf(led.x, led.y, led.z)) ?: continue
            // Pose is in the unrotated buffer's frame; for a sideways sensor the buffer is the rotated one.
            val px = (q[0] / (2 * cam.tanHalfX) + 0.5) * w
            val py = (q[1] / (2 * cam.tanHalfY) + 0.5) * h
            val amp = 180f * inten.toFloat()
            for (dy in -3..3) for (dx in -3..3) {
                val x = (px + 0.5).toInt() + dx
                val y = (py + 0.5).toInt() + dy
                if (x < 0 || y < 0 || x >= w || y >= h) continue
                val d2 = (x + 0.5 - px) * (x + 0.5 - px) + (y + 0.5 - py) * (y + 0.5 - py)
                img[y * w + x] += amp * exp(-d2 / (2 * 1.1 * 1.1)).toFloat()
            }
        }
        return ByteArray(w * h) { img[it].coerceIn(0f, 255f).toInt().toByte() }
    }

    private fun run(
        cam: CameraModel,
        eye: DoubleArray,
        jitterDeg: Double,
        lagSec: Double,
        useSensor: Boolean,
        gyroYaw: Double = 0.0
    ): LockResult? {
        val cloud = cone()
        val base = lookAt(eye, doubleArrayOf(0.0, 0.0, 0.9))
        val rnd = Random(11)
        val dec = LockDecoder(cloud, CameraGeometry(cam), w, h)
        var t = 0.0
        while (t < LockSweep.TOTAL_SEC) {
            // The hand shakes: rotate the camera about its centre by a small random amount.
            val jr = maxOf(jitterDeg, 1e-9) * PI / 180
            val rotJ = CsMath.rodrigues(doubleArrayOf(rnd.nextDouble(-jr, jr), rnd.nextDouble(-jr, jr), rnd.nextDouble(-jr, jr)))
            val r = CsMath.mul3(rotJ, base.r)
            val rc = CsMath.mulVec3(r, eye)
            val pose = CamPose(r, doubleArrayOf(-rc[0], -rc[1], -rc[2]))
            val frame = render(cloud, pose, cam, t, lagSec, rnd)
            // The sensor's frame is turned about the vertical by -gyroYaw from the tree's.
            val gyro = if (useSensor) CsMath.mul3(CsMath.rodrigues(doubleArrayOf(0.0, 0.0, -gyroYaw)), sensorRot(pose, cam.sensorOrientation)) else null
            dec.addFrame(t, frame, w, gyro)
            t += 1.0 / 30
        }
        return dec.solve()
    }

    @Test
    fun findsThePhoneFromAStillCamera() {
        val eye = doubleArrayOf(0.8, -3.0, 1.2)
        val res = run(cam0, eye, jitterDeg = 0.0, lagSec = 0.12, useSensor = false)
        assertNotNull(res)
        println(res)
        assertEquals(0.0, hypot(res!!.eye[0] - eye[0], hypot(res.eye[1] - eye[1], res.eye[2] - eye[2])), 0.08)
        assertEquals(0.12, res.latencySec, 0.04)
    }

    @Test
    fun findsThePhoneThroughHandShakeUsingTheSensor() {
        val eye = doubleArrayOf(-1.2, -2.6, 1.0)
        val res = run(cam0, eye, jitterDeg = 0.4, lagSec = 0.2, useSensor = true)
        assertNotNull(res)
        println(res)
        assertEquals(0.0, hypot(res!!.eye[0] - eye[0], hypot(res.eye[1] - eye[1], res.eye[2] - eye[2])), 0.12)
    }

    @Test
    fun reportsHowTheSensorsFrameIsTurnedFromTheTrees() {
        for ((cam, yaw) in listOf(cam0 to 0.9, cam90 to -2.2)) {
            val eye = doubleArrayOf(0.5, -3.0, 1.2)
            val res = run(cam, eye, jitterDeg = 0.2, lagSec = 0.1, useSensor = true, gyroYaw = yaw)
            assertNotNull(res)
            var d = res!!.yawRad!! - yaw
            d = Math.atan2(sin(d), cos(d))
            assertEquals(0.0, d, 0.03)
        }
    }

    @Test
    fun sidewaysSensorWorksToo() {
        val eye = doubleArrayOf(0.3, -3.4, 1.4)
        val res = run(cam90, eye, jitterDeg = 0.3, lagSec = 0.15, useSensor = true)
        assertNotNull(res)
        println(res)
        assertEquals(0.0, hypot(res!!.eye[0] - eye[0], hypot(res.eye[1] - eye[1], res.eye[2] - eye[2])), 0.12)
    }

    @Test
    fun darkSceneGivesNoLock() {
        val cloud = cone()
        val dec = LockDecoder(cloud, CameraGeometry(cam0), w, h)
        val rnd = Random(5)
        var t = 0.0
        while (t < LockSweep.TOTAL_SEC) {
            dec.addFrame(t, ByteArray(w * h) { (18 + rnd.nextInt(3)).toByte() }, w, null)
            t += 1.0 / 30
        }
        assertNull(dec.solve())
    }
}
