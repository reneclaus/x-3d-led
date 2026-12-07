package com.x3dled.app.scan

import com.x3dled.core.model.Vec3
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArCorePoseConversionTest {
    @Test
    fun identityArCorePoseMapsToZUpForwardYWithUpwardGravity() {
        // ARCore identity at (0, +1.5m Y-up, +2.0m toward user) looking along -Z_arWorld
        val pose =
            ArCorePoseConverter.convert(
                arTx = 0.0,
                arTy = 1.5,
                arTz = 2.0,
                arQx = 0.0,
                arQy = 0.0,
                arQz = 0.0,
                arQw = 1.0
            )

        // World Z-up position: (x, -z, y) = (0, -2.0, 1.5)
        assertEquals(0.0, pose.tx, 1e-6)
        assertEquals(-2.0, pose.ty, 1e-6)
        assertEquals(1.5, pose.tz, 1e-6)

        // Camera optical +Z forward should point toward +Y in Z-up world (i.e. toward origin at y=0)
        val fwdWorld = pose.orientation().rotate(Vec3(0.0, 0.0, 1.0))
        assertTrue(abs(fwdWorld.x) < 1e-6)
        assertEquals(1.0, fwdWorld.y, 1e-6)
        assertTrue(abs(fwdWorld.z) < 1e-6)

        // Camera optical -Y (pixel up) should align with +Z world gravity up
        val upWorld = pose.orientation().rotate(Vec3(0.0, -1.0, 0.0))
        assertTrue(abs(upWorld.x) < 1e-6)
        assertTrue(abs(upWorld.y) < 1e-6)
        assertEquals(1.0, upWorld.z, 1e-6)
    }

    @Test
    fun rotatedArCorePose90YawProducesRightLookingCamera() {
        // +90 deg around ARCore +Y turns -Z_ar forward to -X_ar (left), so let's rotate -90 deg around +Y -> +X
        val s = sqrt(0.5)
        val pose =
            ArCorePoseConverter.convert(
                arTx = -2.0,
                arTy = 1.0,
                arTz = 0.0,
                arQx = 0.0,
                arQy = -s,
                arQz = 0.0,
                arQw = s
            )
        val fwdWorld = pose.orientation().rotate(Vec3(0.0, 0.0, 1.0))
        assertEquals(1.0, fwdWorld.x, 1e-5)
        assertEquals(0.0, fwdWorld.y, 1e-5)
        assertEquals(0.0, fwdWorld.z, 1e-5)
    }
}
