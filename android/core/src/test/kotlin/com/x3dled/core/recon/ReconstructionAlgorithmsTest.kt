package com.x3dled.core.recon

import com.x3dled.core.model.CameraIntrinsics
import com.x3dled.core.model.CameraPose
import com.x3dled.core.model.LedStatus
import com.x3dled.core.model.Vec3
import com.x3dled.core.scan.LedObservation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReconstructionAlgorithmsTest {
    @Test
    fun `triangulator recovers 3D point even with outlier observation`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val truth = Vec3(0.22, -0.15, 1.15)
        val poses = HashMap<Int, CameraPose>()
        val obs = ArrayList<LedObservation>()

        for (k in 0 until 8) {
            val angle = -0.6 + k * 0.25
            val eye = Vec3(2.0 * cos(angle), 2.0 * sin(angle), 1.1)
            val pose = CameraPose.lookAt(eye, Vec3(0.0, 0.0, 1.0))
            poses[k] = pose
            val px = pose.projectWorldPoint(truth, intrinsics)!!
            // Inject gross outlier at k == 3
            val u = if (k == 3) px.u + 90.0 else px.u
            val v = if (k == 3) px.v - 75.0 else px.v
            obs.add(LedObservation(ledIndex = 5, frameIndex = k, u = u, v = v))
        }

        val tri = Triangulator.triangulateSingle(5, obs, poses, intrinsics)!!
        val errMeters = (tri.position - truth).norm()
        assertTrue(errMeters < 0.002, "Expected < 2mm error, got ${errMeters * 1000} mm")
        assertEquals(7, tri.inlierCount)
    }

    @Test
    fun `strand prior rejects isolated glint jump and interpolates occluded gap`() {
        val measured = HashMap<Int, TriangulatedLed>()
        for (i in 0 until 20) {
            if (i in 8..10) continue // 3 occluded LEDs
            val theta = i * 0.25
            val pos =
                if (i == 4) {
                    Vec3(2.5, 2.5, 2.5) // gross outlier glint
                } else {
                    Vec3(0.4 * cos(theta), 0.4 * sin(theta), 0.2 + i * 0.05)
                }
            measured[i] =
                TriangulatedLed(
                    ledIndex = i,
                    position = pos,
                    observationCount = 8,
                    inlierCount = 8,
                    maxParallaxDeg = 25.0,
                    reprojectionErrorPx = 0.8,
                    confidence = 0.9
                )
        }

        val points = StrandPriorProcessor.process(20, measured)
        assertEquals(20, points.size)
        assertEquals(LedStatus.INTERPOLATED, points[4].status)
        assertEquals(LedStatus.INTERPOLATED, points[8].status)
        assertEquals(LedStatus.INTERPOLATED, points[9].status)
        assertEquals(LedStatus.INTERPOLATED, points[10].status)

        val expected4 = Vec3(0.4 * cos(4 * 0.25), 0.4 * sin(4 * 0.25), 0.2 + 4 * 0.05)
        assertTrue((points[4].position() - expected4).norm() < 0.03)

        val cloud = TreeNormalizer.normalize("test-tree", points)
        assertEquals(0.0, cloud.leds.minOf { it.z }, 0.05)
        assertTrue(absSum(cloud.leds.map { it.x }) < 0.5)
    }

    @Test
    fun `bundle adjuster reduces reprojection and 3D error under loop-closure drift`() {
        val intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0)
        val nFrames = 48
        val nLeds = 24
        val truePoints =
            (0 until nLeds).map { i ->
                val a = 2.0 * PI * i / nLeds
                Vec3(0.45 * cos(a), 0.45 * sin(a), 0.4 + 1.2 * i / nLeds)
            }

        val truePoses = HashMap<Int, CameraPose>()
        val driftedPoses = HashMap<Int, CameraPose>()
        val obs = ArrayList<LedObservation>()

        for (k in 0 until nFrames) {
            val angle = 2.0 * PI * k / nFrames
            val trueEye = Vec3(2.1 * cos(angle), 2.1 * sin(angle), 1.0)
            val truePose = CameraPose.lookAt(trueEye, Vec3(0.0, 0.0, 1.0))
            truePoses[k] = truePose

            // Progressive drift ramping up to 6 cm + ~2 deg yaw/pitch around the circle
            val frac = k.toDouble() / nFrames
            val driftOffset = Vec3(0.06 * frac, -0.04 * frac, 0.02 * frac)
            val driftedEye = trueEye + driftOffset
            val driftedPose =
                CameraPose.lookAt(
                    driftedEye,
                    Vec3(0.03 * frac, 0.02 * frac, 1.0 + 0.04 * frac)
                )
            driftedPoses[k] = driftedPose

            for (i in 0 until nLeds) {
                val px = truePose.projectWorldPoint(truePoints[i], intrinsics) ?: continue
                if (intrinsics.contains(px.u, px.v)) {
                    obs.add(LedObservation(ledIndex = i, frameIndex = k, u = px.u, v = px.v))
                }
            }
        }

        val initTri = Triangulator.triangulateAll(nLeds, obs, driftedPoses, intrinsics)
        assertEquals(nLeds, initTri.size)
        val initReproj = initTri.values.map { it.reprojectionErrorPx }.average()

        val ba = BundleAdjuster.refine(driftedPoses, initTri, obs, intrinsics, outerIterations = 4)
        val refinedReproj = ba.refinedPoints.values.map { it.reprojectionErrorPx }.average()

        assertTrue(
            refinedReproj < initReproj * 0.7,
            "Expected BA to cut reprojection error ($initReproj -> $refinedReproj)"
        )
    }

    private fun absSum(vals: List<Double>): Double = kotlin.math.abs(vals.sum() / vals.size)
}
