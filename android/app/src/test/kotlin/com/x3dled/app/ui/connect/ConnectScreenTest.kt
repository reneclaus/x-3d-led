package com.x3dled.app.ui.connect

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.WledDeviceStore
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledDiscoveryService
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.WledDevice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ConnectScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun discoveryOf(vararg devices: WledDevice) =
        object : WledDiscoveryService {
            override fun discover(): Flow<List<WledDevice>> = flowOf(devices.toList())
        }

    private fun waitForText(text: String) {
        composeRule.waitUntil(timeoutMillis = 3000) {
            try {
                composeRule.onNodeWithText(text).assertExists()
                true
            } catch (_: AssertionError) {
                false
            }
        }
    }

    @Test
    fun discoversOnOpenAndConnectsDemoMode() {
        val vm = ConnectViewModel(WledRepository(), discoveryOf(WledDevice(name = "LivingRoomTree", host = "192.168.1.42")))
        var continued = false

        composeRule.setContent {
            X3dLedTheme {
                ConnectScreen(viewModel = vm, onContinueToTrees = { continued = true })
            }
        }

        composeRule.onNodeWithText("Not connected").assertIsDisplayed()
        // Discovery runs when the screen opens; no button press needed.
        composeRule.onNodeWithText("LivingRoomTree").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithText("Demo Mode").performScrollTo().performClick()
        waitForText("Connected: Demo Virtual Tree")
        composeRule.onNodeWithText("Go to Trees").performScrollTo().performClick()
        assertTrue(continued)
    }

    @Test
    fun addedControllerConnectsRenamesAndDeletes() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(
                MockResponse().setBody(
                    """{"ver":"0.14.4","leds":{"count":500},"name":"LabTree","udpport":21324}"""
                )
            )
            server.start()

            val store = WledDeviceStore(null)
            val vm = ConnectViewModel(WledRepository(), discoveryOf(), store, clock = { 1234L })

            composeRule.setContent {
                X3dLedTheme {
                    ConnectScreen(viewModel = vm, onContinueToTrees = {})
                }
            }

            // Add a controller by address: it joins the list.
            composeRule.onNodeWithText("Add controller").performScrollTo().performClick()
            composeRule.onNodeWithText("WLED Host or IP").performTextReplacement(server.hostName)
            composeRule.onNodeWithText("HTTP Port").performTextReplacement(server.port.toString())
            composeRule.onNodeWithText("Add").performClick()
            composeRule.onNodeWithText(server.hostName).performScrollTo().assertIsDisplayed()

            // Tapping it connects; the first try fails, the second succeeds.
            composeRule.onNodeWithText(server.hostName).performClick()
            waitForText("Connection failed (${server.hostName})")
            composeRule.onNodeWithText(server.hostName).performClick()
            waitForText("Connected: LabTree")

            // Once connected it is known by the controller's name, and remembered as connected.
            val saved = store.devices.value.single()
            assertEquals("LabTree", saved.defaultName)
            assertEquals(1234L, saved.lastConnectedAt)

            // Rename from the ... menu.
            composeRule.onNodeWithContentDescription("More options for LabTree").performScrollTo().performClick()
            composeRule.onNodeWithText("Rename").performClick()
            composeRule.onNodeWithText("Name").performTextReplacement("Lab bench")
            composeRule.onNodeWithText("Save").performClick()
            composeRule.onNodeWithText("Lab bench").performScrollTo().assertIsDisplayed()

            // Manual controllers are deleted.
            composeRule.onNodeWithContentDescription("More options for Lab bench").performScrollTo().performClick()
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.onNodeWithText("Lab bench").assertDoesNotExist()
            assertTrue(store.devices.value.isEmpty())
        }
    }

    @Test
    fun discoveredControllersHideAndUnhide() {
        val vm = ConnectViewModel(WledRepository(), discoveryOf(WledDevice(name = "Garage", host = "192.168.1.30")))
        composeRule.setContent {
            X3dLedTheme { ConnectScreen(viewModel = vm, onContinueToTrees = {}) }
        }

        composeRule.onNodeWithContentDescription("More options for Garage").performScrollTo().performClick()
        composeRule.onNodeWithText("Hide").performClick()
        composeRule.onNodeWithText("Garage").assertDoesNotExist()

        composeRule.onNodeWithText("Show hidden (1)").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("More options for Garage").performScrollTo().performClick()
        composeRule.onNodeWithText("Unhide").performClick()
        composeRule.onNodeWithText("Show hidden (1)").assertDoesNotExist()
        composeRule.onNodeWithText("Garage").assertIsDisplayed()
    }
}
