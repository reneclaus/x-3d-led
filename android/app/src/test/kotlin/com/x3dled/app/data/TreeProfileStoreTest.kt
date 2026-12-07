package com.x3dled.app.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        assertEquals(500, store.activeProfile.value.cloud.ledCount)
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
        assertEquals(saved.id, store.activeProfile.value.id)
        assertTrue(
            store.exportJson(saved.id)!!.contains(" Hallway") ||
                store.exportJson(saved.id)!!.contains("NORMALIZED_TREE_METERS")
        )

        assertTrue(store.rename(saved.id, "Den Pine"))
        assertEquals("Den Pine", store.profiles.value.first { it.id == saved.id }.name)

        val updatedCloud =
            sampleCloud.copy(
                leds =
                listOf(
                    sampleCloud.leds[0],
                    sampleCloud.leds[1],
                    LedPoint(2, -0.1, 0.0, 0.9, status = LedStatus.MEASURED)
                )
            )
        val updated = store.updateProfileCloud(saved.id, updatedCloud)
        assertNotNull(updated)
        assertEquals(3, updated!!.cloud.measuredCount)

        // Reload from disk in fresh instance
        val reloaded = TreeProfileStore(ctx)
        val found = reloaded.profiles.value.firstOrNull { it.id == saved.id }
        assertNotNull(found)
        assertEquals("Den Pine", found!!.name)
        assertEquals(saved.id, reloaded.activeProfile.value.id)

        assertTrue(reloaded.delete(saved.id))
        assertEquals(TreeProfileStore.DEMO_TREE_ID, reloaded.activeProfile.value.id)
    }
}
