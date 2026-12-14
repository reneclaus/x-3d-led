package com.x3dled.core.flashlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashlightPoseTest {
    // Phone upright, back camera looking along world +y.
    private val facingPlusY = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 1.0, 0.0)
    private val cam = CameraModel(tanHalfX = 0.62, tanHalfY = 0.47, sensorOrientation = 90)

    @Test
    fun startsInFrontOfTheTreeLookingAtIt() {
        val aim = FlashlightPose(1.8, cam).update(facingPlusY, null)
        assertEquals(0.0, aim.ox, 1e-9)
        assertEquals(-2.2, aim.oy, 1e-9)
        assertEquals(1.0, aim.dy, 1e-9)
        assertEquals(0.0, aim.dz, 1e-9)
    }

    @Test
    fun cameraBlobRefinesPhonePosition() {
        val pose = FlashlightPose(1.8, cam)
        // Truth: phone 1.5 m from the tree at 1.0 m height, looking horizontally at +y.
        val dist = 1.5
        val spanVert = 1.8 / (2 * cam.tanHalfX * dist)
        val offDown = (0.9 - 1.0) / (2 * cam.tanHalfX * dist) * -1.0
        val spanHoriz = 1.2 / (2 * cam.tanHalfY * dist)
        // Sensor orientation 90: device vertical = buffer x; the tree center is 0.1 m below the axis.
        val blob =
            TreeBlob(cx = offDown, cy = 0.0, spanX = spanVert, spanY = spanHoriz, touchesEdge = false)
        var aim = pose.update(facingPlusY, null)
        repeat(60) { aim = pose.update(facingPlusY, blob) }
        assertEquals(0.0, aim.ox, 0.05)
        assertEquals(-1.5, aim.oy, 0.05)
        assertEquals(1.0, aim.oz, 0.05)
    }

    @Test
    fun blobTouchingTheFrameIsIgnored() {
        val pose = FlashlightPose(1.8, cam)
        val blob = TreeBlob(0.0, 0.0, 0.9, 0.9, touchesEdge = true)
        val aim = pose.update(facingPlusY, blob)
        assertEquals(-2.2, aim.oy, 1e-9)
    }

    @Test
    fun detectorFindsABrightDotCloudAndItsExtent() {
        val w = 320
        val h = 240
        val img = ByteArray(w * h) { 8 }
        // Scattered 5 px dots over x 100..200, y 40..200 (the detector samples every 4th pixel).
        for (y in 40..200 step 6) {
            for (x in 100..200 step 6) {
                for (dy in 0..4) for (dx in 0..4) img[(y + dy) * w + x + dx] = 200.toByte()
            }
        }
        val blob = TreeBlobDetector.detect(img, w, h)
        assertNotNull(blob)
        assertEquals(150.0 / w - 0.5, blob!!.cx, 0.03)
        assertEquals(120.0 / h - 0.5, blob.cy, 0.03)
        assertEquals(100.0 / w, blob.spanX, 0.05)
        assertEquals(160.0 / h, blob.spanY, 0.05)
        assertTrue(!blob.touchesEdge)
    }

    @Test
    fun detectorReturnsNothingForAFlatImage() {
        assertNull(TreeBlobDetector.detect(ByteArray(160 * 120) { 30 }, 160, 120))
    }

    @Test
    fun calibrationPinsThePositionAndTurnsTheSensorFrame() {
        val pose = FlashlightPose(1.8, cam)
        // Sensor frame is turned 90 degrees about the vertical from the tree's: the phone, looking
        // along sensor +y, looks along the tree's -x.
        pose.calibrate(doubleArrayOf(2.0, 0.5, 1.1), Math.PI / 2)
        var aim = pose.update(facingPlusY, null)
        assertEquals(-1.0, aim.dx, 1e-9)
        assertEquals(0.0, aim.dy, 1e-9)
        assertEquals(2.0, aim.ox, 1e-9)
        // A blob no longer drags the position.
        val blob = TreeBlob(0.0, 0.0, 0.4, 0.3, touchesEdge = false)
        repeat(30) { aim = pose.update(facingPlusY, blob) }
        assertEquals(2.0, aim.ox, 1e-9)
        assertEquals(0.5, aim.oy, 1e-9)
        assertEquals(1.1, aim.oz, 1e-9)
    }

    @Test
    fun laterCalibrationsEaseIn() {
        val pose = FlashlightPose(1.8, cam)
        pose.calibrate(doubleArrayOf(0.0, -2.0, 1.2), 0.0)
        var aim = pose.update(facingPlusY, null, 0L)
        assertEquals(-2.0, aim.oy, 1e-9)
        pose.calibrate(doubleArrayOf(0.0, -1.0, 1.2), Math.toRadians(10.0))
        // One easing time constant later about 63 % of the way there, the heading too.
        aim = pose.update(facingPlusY, null, (pose.easeSec * 1e9).toLong())
        assertEquals(-2.0 + 0.632, aim.oy, 0.01)
        val turned = Math.toDegrees(kotlin.math.atan2(-aim.dx, aim.dy))
        assertEquals(6.3, turned, 0.2)
        for (k in 1..4) aim = pose.update(facingPlusY, null, k * 1_000_000_000L)
        assertEquals(-1.0, aim.oy, 1e-3)
    }
}
