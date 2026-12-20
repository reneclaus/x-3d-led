package com.reneclaus.x3dled.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreModelsTest {
    @Test
    fun `led cloud JSON round-trip and old profiles with room planes still load`() {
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

        // Profiles saved by the ARCore scanner carried "roomPlanes"; they must still load.
        val legacy = encodedCloud.trimEnd().removeSuffix("}") + ", \"roomPlanes\": [{\"kind\": \"FLOOR\", \"polygon\": []}]}"
        assertEquals(cloud, LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), legacy))
    }

    @Test
    fun `tree normalizer puts the base at z 0 and the trunk at the origin`() {
        val pts = (0 until 50).map { i ->
            val h = i / 49.0
            val a = i * 0.7
            LedPoint(index = i, x = 1.0 + 0.4 * (1 - h) * kotlin.math.cos(a), y = -2.0 + 0.4 * (1 - h) * kotlin.math.sin(a), z = 3.0 + 1.5 * h, status = LedStatus.MEASURED)
        }
        val cloud = TreeNormalizer.normalize("t", pts)
        val zs = cloud.leds.map { it.z }
        assertEquals(0.0, zs.sorted()[1], 0.05)
        assertEquals(0.0, cloud.leds.map { it.x }.average(), 0.15)
        assertEquals(0.0, cloud.leds.map { it.y }.average(), 0.15)
        assertEquals(1.0, cloud.leds.maxOf { it.zNorm }, 1e-9)
    }

    @Test
    fun `rgb buffer clamps values`() {
        val rgb = RgbBuffer(3)
        rgb.setLed(0, 300, -10, 128)
        assertEquals(255, rgb.getRed(0))
        assertEquals(0, rgb.getGreen(0))
        assertEquals(128, rgb.getBlue(0))
    }
}

class ScanComparisonTest {
    private fun cloud(vararg pts: Pair<LedStatus, Double>) =
        LedCloud(
            treeId = "t",
            ledCount = pts.size,
            leds = pts.mapIndexed { i, (s, z) -> LedPoint(i, 0.0, 0.0, z, status = s) }
        )

    @Test
    fun `rescan classifies kept, new, moved and missing LEDs`() {
        val m = LedStatus.MEASURED
        val before = cloud(m to 0.0, LedStatus.INTERPOLATED to 0.1, m to 0.2, LedStatus.UNSEEN to 0.0, m to 0.4)
        val now = cloud(m to 0.01, m to 0.1, m to 0.5, LedStatus.INTERPOLATED to 0.3, LedStatus.UNSEEN to 0.0)
        val c = ScanComparison.compare(before, now)
        assertEquals(
            listOf(LedChange.KEPT, LedChange.NEW, LedChange.MOVED, LedChange.MISSING, LedChange.MISSING),
            c.changes
        )
        assertEquals(2, c.missing)
    }

    @Test
    fun `first scan has only found and missing LEDs`() {
        val c = ScanComparison.compare(null, cloud(LedStatus.MEASURED to 0.0, LedStatus.UNSEEN to 0.0))
        assertEquals(listOf(LedChange.KEPT, LedChange.MISSING), c.changes)
    }
}
