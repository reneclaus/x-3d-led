package com.reneclaus.x3dled.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.core.model.WledDevice
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WledDeviceStoreTest {
    private fun manual(host: String, lastConnectedAt: Long = 0) =
        SavedWledDevice(
            id = WledDeviceStore.manualId(host, 80),
            manual = true,
            defaultName = host,
            host = host,
            lastConnectedAt = lastConnectedAt
        )

    @Test
    fun mergesRememberedAndDiscoveredMostRecentlyConnectedFirst() {
        val saved =
            listOf(
                manual("10.0.0.5", lastConnectedAt = 100),
                manual("10.0.0.9"),
                // Connected before at an old address, and renamed.
                SavedWledDevice(
                    id = WledDeviceStore.discoveredId("Porch"),
                    manual = false,
                    defaultName = "Porch",
                    customName = "Front porch",
                    host = "192.168.1.20",
                    lastConnectedAt = 300
                ),
                SavedWledDevice(
                    id = WledDeviceStore.discoveredId("Garage"),
                    manual = false,
                    defaultName = "Garage",
                    host = "192.168.1.30",
                    hidden = true
                )
            )
        val discovered =
            listOf(
                WledDevice(name = "Porch", host = "192.168.1.21"),
                WledDevice(name = "Attic", host = "192.168.1.40"),
                WledDevice(name = "Garage", host = "192.168.1.30")
            )

        val list = WledDeviceStore.merge(saved, discovered)
        assertEquals(listOf("Front porch", "10.0.0.5", "10.0.0.9", "Attic"), list.map { it.name })
        // The discovered address wins over the remembered one.
        assertEquals("192.168.1.21", list[0].host)
        assertTrue(list[0].online)
        assertFalse(list[1].online)

        val withHidden = WledDeviceStore.merge(saved, discovered, includeHidden = true)
        assertEquals(5, withHidden.size)
        assertTrue(withHidden.single { it.name == "Garage" }.hidden)
    }

    @Test
    fun keepsDevicesBetweenOpenings() {
        val file = File(Files.createTempDirectory("wled").toFile(), WledDeviceStore.FILE_NAME)
        val store = WledDeviceStore(file)
        store.put(manual("10.0.0.5"))
        store.put(manual("10.0.0.6"))
        store.put(manual("10.0.0.5", lastConnectedAt = 42))
        store.remove(WledDeviceStore.manualId("10.0.0.6", 80))

        val reopened = WledDeviceStore(file)
        assertEquals(listOf(manual("10.0.0.5", lastConnectedAt = 42)), reopened.devices.value)
    }
}
