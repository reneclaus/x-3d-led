package com.x3dled.core.model

import kotlin.math.PI
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CoreModelsTest {
    @Test
    fun `camera pose projection and ray back-projection round-trip`() {
        val intrinsics =
            CameraIntrinsics(
                width = 640,
                height = 480,
                fx = 520.0,
                fy = 520.0,
                cx = 320.0,
                cy = 240.0
            )
        val eye = Vec3(0.0, -2.0, 1.0)
        val target = Vec3(0.0, 0.0, 1.0)
        val pose = CameraPose.lookAt(eye = eye, target = target)

        val worldPoint = Vec3(0.25, 0.10, 1.35)
        val projected = pose.projectWorldPoint(worldPoint, intrinsics)
        assertNotNull(projected)
        projected!!

        val ray = pose.backProjectRay(projected.u, projected.v, intrinsics)
        val expectedDir = (worldPoint - eye).normalized()
        assertEquals(eye.x, ray.origin.x, 1e-6)
        assertEquals(eye.y, ray.origin.y, 1e-6)
        assertEquals(eye.z, ray.origin.z, 1e-6)
        assertEquals(expectedDir.x, ray.direction.x, 1e-6)
        assertEquals(expectedDir.y, ray.direction.y, 1e-6)
        assertEquals(expectedDir.z, ray.direction.z, 1e-6)

        val behindCamera = Vec3(0.0, -3.5, 1.0)
        assertNull(pose.projectWorldPoint(behindCamera, intrinsics))
    }

    @Test
    fun `warp pixel compensates pure rotation across depth`() {
        val intrinsics = CameraIntrinsics(640, 480, 500.0, 500.0, 320.0, 240.0)
        val poseA = CameraPose.lookAt(Vec3(0.0, -2.0, 1.0), Vec3(0.0, 0.0, 1.0))
        val poseB = CameraPose.lookAt(Vec3(0.1, -2.0, 1.05), Vec3(0.0, 0.0, 1.0))
        val target = Vec3(0.15, 0.0, 1.2)
        val pxA = poseA.projectWorldPoint(target, intrinsics)!!
        val pxBExact = poseB.projectWorldPoint(target, intrinsics)!!
        val depth = (target - poseA.position()).norm()
        val pxBWarped = poseA.warpPixelTo(pxA.u, pxA.v, intrinsics, poseB, depth)!!
        assertEquals(pxBExact.u, pxBWarped.u, 1e-4)
        assertEquals(pxBExact.v, pxBWarped.v, 1e-4)
    }

    @Test
    fun `led cloud and scan session JSON round-trip`() {
        val cloud =
            LedCloud(
                treeId = "living-room-2026",
                ledCount = 2,
                leds =
                listOf(
                    LedPoint(
                        index = 0,
                        x = 0.312,
                        y = -0.104,
                        z = 0.145,
                        r = 0.329,
                        theta = -0.321,
                        zNorm = 0.081,
                        status = LedStatus.MEASURED,
                        confidence = 0.94,
                        observationCount = 14,
                        reprojectionErrorPx = 1.2
                    ),
                    LedPoint(
                        index = 1,
                        x = 0.29,
                        y = -0.05,
                        z = 0.21,
                        r = 0.294,
                        theta = -0.17,
                        zNorm = 0.12,
                        status = LedStatus.INTERPOLATED,
                        confidence = 0.65
                    )
                )
            )
        val encodedCloud = LedCloud.jsonFormat.encodeToString(LedCloud.serializer(), cloud)
        val decodedCloud = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), encodedCloud)
        assertEquals(cloud, decodedCloud)
        assertEquals(1, decodedCloud.measuredCount)
        assertEquals(1, decodedCloud.interpolatedCount)

        val session =
            ScanSession(
                ledCount = 500,
                intrinsics = CameraIntrinsics(640, 480, 520.0, 520.0, 320.0, 240.0),
                wledEvents =
                listOf(
                    WledEvent(
                        sentTimestampMs = 1000.0,
                        slotIndex = 0,
                        phase = ScanPhase.CALIBRATION
                    )
                ),
                frames =
                listOf(
                    ScanFrameMeta(
                        frameIndex = 0,
                        timestampMs = 1016.7,
                        pose = CameraPose.lookAt(Vec3(0.0, -2.1, 1.1), Vec3(0.0, 0.0, 1.0)),
                        imagePath = "frames/00000.png",
                        meanLuma = 18.4
                    )
                )
            )
        val encodedSession = ScanSession.jsonFormat.encodeToString(
            ScanSession.serializer(),
            session
        )
        val decodedSession = ScanSession.jsonFormat.decodeFromString(
            ScanSession.serializer(),
            encodedSession
        )
        assertEquals(session.ledCount, decodedSession.ledCount)
        assertEquals(session.frames.size, decodedSession.frames.size)
        assertEquals(session.wledEvents, decodedSession.wledEvents)
        assertTrueClose(session.frames.first().pose.qx, decodedSession.frames.first().pose.qx)
    }

    @Test
    fun `rgb buffer clamps values and grayscale frame computes mean`() {
        val rgb = RgbBuffer(3)
        rgb.setLed(0, 300, -10, 128)
        assertEquals(255, rgb.getRed(0))
        assertEquals(0, rgb.getGreen(0))
        assertEquals(128, rgb.getBlue(0))

        val frame = GrayscaleFrame(2, 2, byteArrayOf(0, 100, (-56).toByte(), (-1).toByte()))
        // unsigned bytes: 0, 100, 200, 255 -> mean 138.75
        assertEquals(138.75, frame.computeMeanLuma(), 1e-6)
        assertEquals(200, frame.getLuma(0, 1))
    }

    private fun assertTrueClose(a: Double, b: Double) {
        assertEquals(0.0, abs(a - b), 1e-9 + PI * 0.0)
    }
}
