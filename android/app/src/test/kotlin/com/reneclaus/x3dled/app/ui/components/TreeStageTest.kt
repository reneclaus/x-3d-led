package com.reneclaus.x3dled.app.ui.components

import androidx.compose.ui.geometry.Offset
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeStageTest {
    /** A cone of LEDs 1.8 m tall, 0.6 m in radius at the bottom, one estimated and one not found. */
    private val cloud =
        LedCloud(
            treeId = "t",
            ledCount = 200,
            leds =
            List(200) {
                val z = 1.8 * it / 199
                val r = 0.6 * (1 - z / 1.8)
                val a = it * 2.4
                LedPoint(
                    it,
                    r * cos(a),
                    r * sin(a),
                    z,
                    status =
                    when (it) {
                        10 -> LedStatus.INTERPOLATED
                        11 -> LedStatus.UNSEEN
                        else -> LedStatus.MEASURED
                    }
                )
            }
        )
    private val stage = TreeStage.of(cloud)!!

    private fun view(azimuth: Float, elevation: Float) =
        stage.view(1000f, 1400f, azimuth, elevation, 1f, Offset.Zero)

    @Test
    fun theBaseSitsJustBelowTheLowestLedAndIsWiderThanTheTree() {
        assertTrue(stage.baseZ < 0.0)
        assertTrue(stage.baseZ > -0.2)
        assertTrue(stage.baseRadius > 0.55)
        assertTrue(stage.wallRadius > stage.baseRadius)
    }

    @Test
    fun theStageFillsTheViewAtTheDefaultAngle() {
        val v = view(TreeStage.DEFAULT_AZIMUTH, TreeStage.DEFAULT_ELEVATION)
        val p = FloatArray(3)
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (k in 0 until 64) {
            val a = 2 * PI * k / 64
            assertTrue(v.projectLocal(stage.baseRadius * cos(a), stage.baseRadius * sin(a), stage.baseZ, p))
            minU = minOf(minU, p[0])
            maxU = maxOf(maxU, p[0])
            minV = minOf(minV, p[1])
            maxV = maxOf(maxV, p[1])
        }
        assertTrue(v.projectLocal(0.0, 0.0, stage.treeTop, p))
        minV = minOf(minV, p[1])
        // One dimension fills to its margin, the other fits; the stage is centered.
        val width = (maxU - minU) / 1000f
        val height = (maxV - minV) / 1400f
        assertTrue(abs(width - 0.96f) < 0.01f || abs(height - 0.94f) < 0.01f)
        assertTrue(width <= 0.961f && height <= 0.941f)
        assertEquals(500f, (minU + maxU) / 2, 2f)
        assertEquals(700f, (minV + maxV) / 2, 2f)
    }

    @Test
    fun theWallIsAlwaysTheFarHalf() {
        for (az in listOf(0f, 0.55f, 2f, -2.5f)) {
            val v = view(az, 0.3f)
            val angles = TreeStage.wallAngles(v.cameraBearing, 10)
            val mid = angles[5]
            val diff = atan2(sin(mid - v.cameraBearing), cos(mid - v.cameraBearing))
            assertEquals(PI, abs(diff), 1e-9)
            val wall = FloatArray(3)
            val trunk = FloatArray(3)
            v.projectLocal(0.0, 0.0, 0.5, trunk)
            // Its middle is behind the trunk by the wall's radius; its cut edges are level with it.
            v.projectLocal(stage.wallRadius * cos(mid), stage.wallRadius * sin(mid), 0.5, wall)
            assertEquals(trunk[2] + stage.wallRadius.toFloat() * cos(0.3f), wall[2], 1e-3f)
            v.projectLocal(stage.wallRadius * cos(angles[0]), stage.wallRadius * sin(angles[0]), 0.5, wall)
            assertEquals(trunk[2], wall[2], 1e-3f)
        }
    }

    @Test
    fun theBaseHidesWhenTheCameraGoesBelowIt() {
        val above = view(0f, TreeStage.DEFAULT_ELEVATION)
        val below = view(0f, TreeStage.MIN_ELEVATION)
        assertTrue(above.cameraZ > stage.treeTop)
        assertEquals(1f, above.baseVisibility)
        assertTrue(below.cameraZ < stage.baseZ)
        assertEquals(0f, below.baseVisibility)
    }

    @Test
    fun noPlacedLedsMeansNoStage() {
        val empty =
            LedCloud(
                treeId = "e",
                ledCount = 2,
                leds = List(2) { LedPoint(it, 0.0, 0.0, 0.0, status = LedStatus.UNSEEN) }
            )
        assertNull(TreeStage.of(empty))
    }
}
