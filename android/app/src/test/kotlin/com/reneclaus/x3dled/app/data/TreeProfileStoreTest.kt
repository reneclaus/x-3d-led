package com.reneclaus.x3dled.app.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.core.colorscan.ColorLevels
import com.reneclaus.x3dled.core.colorscan.ColorModelParams
import com.reneclaus.x3dled.core.colorscan.ColorScanTreeFrame
import com.reneclaus.x3dled.core.colorscan.ScanColors
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TreeProfileStoreTest {
    @Test
    fun initializesWithDemoTreeAndPersistsCrudProfiles() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)

        assertEquals(TreeProfileStore.DEMO_TREE_ID, store.activeProfile.value.id)
        assertEquals(600, store.activeProfile.value.cloud.ledCount)
        // The demo set backs Play while nothing is scanned; it is not a tree to manage.
        assertTrue(store.profiles.value.isEmpty())
        assertFalse(store.delete(TreeProfileStore.DEMO_TREE_ID))

        val sampleCloud =
            LedCloud(
                treeId = "temp",
                ledCount = 3,
                leds =
                listOf(
                    LedPoint(0, 0.1, 0.0, 0.1, status = LedStatus.MEASURED),
                    LedPoint(1, 0.0, 0.1, 0.5, status = LedStatus.MEASURED),
                    LedPoint(2, -0.1, 0.0, 0.9, status = LedStatus.INTERPOLATED)
                )
            )

        val saved = store.saveProfile("Hallway Spruce", sampleCloud)
        assertEquals("Hallway Spruce", saved.name)
        assertTrue(saved.scannedAtEpochMs > 0L)
        assertEquals(listOf(saved.id), store.profiles.value.map { it.id })
        assertEquals(saved.id, store.activeProfile.value.id)
        assertTrue(
            store.exportJson(saved.id)!!.contains(" Hallway") ||
                store.exportJson(saved.id)!!.contains("NORMALIZED_TREE_METERS")
        )

        assertTrue(store.rename(saved.id, "Den Pine"))
        assertEquals("Den Pine", store.profiles.value.first { it.id == saved.id }.name)

        // Reload from disk in fresh instance
        val reloaded = TreeProfileStore(ctx)
        val found = reloaded.profiles.value.firstOrNull { it.id == saved.id }
        assertNotNull(found)
        assertEquals("Den Pine", found!!.name)
        assertEquals(saved.id, reloaded.activeProfile.value.id)

        assertTrue(reloaded.delete(saved.id))
        assertEquals(TreeProfileStore.DEMO_TREE_ID, reloaded.activeProfile.value.id)
    }

    @Test
    fun demoTreeIsABranchedConeFromItsCoordinateList() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val demo = TreeProfileStore(ctx).activeProfile.value
        assertTrue(demo.isDemo)
        assertEquals("Demo Tree (600 LEDs)", demo.name)
        val leds = demo.cloud.leds
        assertEquals((0 until 600).toList(), leds.map { it.index })
        assertTrue(leds.all { it.status == LedStatus.MEASURED })
        // 1.75 m tall, trunk on the axis, wide at the bottom and narrow at the top.
        assertEquals(1.75, leds.maxOf { it.z } - leds.minOf { it.z }, 0.05)
        assertTrue(leds.take(34).all { it.r < 0.08 })
        val lowR = leds.filter { it.zNorm < 0.3 }.maxOf { it.r }
        val highR = leds.filter { it.zNorm > 0.8 }.maxOf { it.r }
        assertTrue("low $lowR high $highR", lowR > 0.45 && highR < 0.25)
    }

    @Test
    fun keepsScanKeyframesForRescan() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val cloud =
            LedCloud(
                treeId = "temp",
                ledCount = 2,
                leds =
                listOf(
                    LedPoint(0, 0.1, 0.0, 0.1, status = LedStatus.MEASURED),
                    LedPoint(1, 0.0, 0.1, 0.5, status = LedStatus.INTERPOLATED)
                )
            )
        val plain = store.saveProfile("No views", cloud)
        assertFalse(store.hasScanData(plain.id))
        store.requestRescan(plain.id)
        assertNull(store.rescanTarget.value)

        val kfs = keyframes(takes = 1, needViews = setOf(1))
        val saved = store.saveProfile("Porch Fir", cloud, kfs)
        assertEquals(1, saved.scanCount)
        // Saved without a spacing (older profiles): solved with the default, which stays the last.
        assertEquals(ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M, saved.solveSpacingM, 0.0)
        assertTrue(store.hasScanData(saved.id))
        assertEquals(setOf(1), store.loadKeyframes(saved.id)!!.needViews)
        store.requestRescan(saved.id)
        assertEquals(saved.id, store.rescanTarget.value)

        val rescanned = cloud.copy(leds = cloud.leds.map { it.copy(status = LedStatus.MEASURED) })
        val updated = store.updateFromRescan(
            saved.id,
            rescanned,
            keyframes(takes = 2, needViews = emptySet()),
            neighborSpacingM = 0.05
        )!!
        assertEquals("Porch Fir", updated.name)
        assertEquals(0.05, updated.solveSpacingM, 0.0)
        assertEquals(2, updated.scanCount)
        assertEquals(2, updated.cloud.measuredCount)
        assertEquals(2, TreeProfileStore(ctx).loadKeyframes(saved.id)!!.takes)

        assertTrue(store.delete(saved.id))
        assertFalse(store.hasScanData(saved.id))
        assertNull(store.rescanTarget.value)
    }

    @Test
    fun savedSpacingIsKeptPerTreeAndAsTheNextScansGuess() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        assertEquals(ColorScanTreeFrame.DEFAULT_NEIGHBOR_SPACING_M, store.lastNeighborSpacingM, 0.0)
        val cloud = LedCloud(treeId = "x", ledCount = 1, leds = listOf(LedPoint(0, 0.0, 0.0, 1.0, status = LedStatus.MEASURED)))
        val saved = store.saveProfile("Strip Tree", cloud, neighborSpacingM = 0.0167)
        assertEquals(0.0167, saved.solveSpacingM, 0.0)
        assertEquals(0.0167, TreeProfileStore(ctx).lastNeighborSpacingM, 1e-6)
        assertEquals(0.0167, TreeProfileStore(ctx).profiles.value.first { it.id == saved.id }.solveSpacingM, 0.0)
    }

    @Test
    fun scanColorsAreKeptWithTheTreeAndThroughARescanWithoutNewOnes() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val cloud = LedCloud(
            treeId = "x",
            ledCount = 2,
            leds = listOf(LedPoint(0, 0.0, 0.0, 1.0, status = LedStatus.MEASURED), LedPoint(1, 0.0, 0.1, 1.0, status = LedStatus.MEASURED))
        )
        val colors = ScanColors(ColorLevels(level = 140, redGain = 0.9, greenGain = 0.4, blueGain = 1.0), ColorModelParams.DEFAULT)
        val saved = store.saveProfile("Calibrated", cloud, keyframes(takes = 1, needViews = emptySet()), scanColors = colors)
        assertEquals(colors, TreeProfileStore(ctx).profiles.value.first { it.id == saved.id }.scanColors)
        val kept = store.updateFromRescan(saved.id, cloud, keyframes(takes = 2, needViews = emptySet()), neighborSpacingM = 0.05)!!
        assertEquals(colors, kept.scanColors)
        val newer = ScanColors(ColorLevels(level = 90))
        assertEquals(newer, store.updateFromRescan(saved.id, cloud, keyframes(takes = 3, needViews = emptySet()), neighborSpacingM = 0.05, scanColors = newer)!!.scanColors)
    }

    private fun keyframes(takes: Int, needViews: Set<Int>) = ScanKeyframes(
        ledCount = 2,
        fxPixels = 1400.0,
        sensorOrientation = 90,
        takes = takes,
        keyframes = listOf(
            ScanKeyframes.Keyframe(
                0L,
                intArrayOf(0, 1),
                doubleArrayOf(0.1, 0.2, -0.1, 0.0),
                null
            )
        ),
        needViews = needViews
    )
}
