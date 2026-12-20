package com.reneclaus.x3dled.core.colorscan

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.TreeNormalizer
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class TreeSizeTest {
    /** A 2 m spiral of 200 LEDs, normalized like a solved tree. */
    private fun tree(): LedCloud =
        TreeNormalizer.normalize(
            "t",
            List(200) { i ->
                val h = i / 199.0
                val a = i * 0.5
                val r = 0.6 * (1 - h)
                LedPoint(i, r * cos(a), r * sin(a), 2.0 * h, status = if (i % 10 == 3) LedStatus.INTERPOLATED else LedStatus.MEASURED)
            }
        )

    @Test
    fun aMeasuredHeightScalesTheMapAndTheSpacing() {
        val cloud = tree()
        val estimate = TreeSize.heightM(cloud)!!
        val sized = TreeSize.resize(cloud, 0.093, 1.5 * estimate)
        assertEquals(1.5 * estimate, TreeSize.heightM(sized.cloud)!!, 1e-9)
        assertEquals(1.5 * 0.093, sized.neighborSpacingM, 1e-12)
        val a = cloud.leds[57]
        val b = sized.cloud.leds[57]
        assertEquals(1.5 * a.x, b.x, 1e-12)
        assertEquals(1.5 * a.z, b.z, 1e-12)
        assertEquals(1.5 * a.r, b.r, 1e-12)
        assertEquals(a.theta, b.theta, 0.0)
        assertEquals(a.zNorm, b.zNorm, 0.0)
        assertEquals(a.status, b.status)
    }

    @Test
    fun noUsableHeightKeepsTheMap() {
        val cloud = tree()
        for (h in listOf(null, 0.0, 0.05, 80.0)) {
            val sized = TreeSize.resize(cloud, 0.05, h)
            assertSame(cloud, sized.cloud)
            assertEquals(0.05, sized.neighborSpacingM, 0.0)
        }
        assertNull(TreeSize.heightM(LedCloud(treeId = "e", ledCount = 0, leds = emptyList())))
    }
}
