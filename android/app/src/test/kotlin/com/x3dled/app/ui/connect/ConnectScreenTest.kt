package com.x3dled.app.ui.connect

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledDiscoveryService
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.WledDevice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

    @Test
    fun showsDiscoveredDeviceManualConnectAndDemoMode() {
        val fakeDiscovery =
            object : WledDiscoveryService {
                override fun discover(): Flow<List<WledDevice>> =
                    flowOf(listOf(WledDevice(name = "LivingRoomTree", host = "192.168.1.42")))
            }
        val repo = WledRepository()
        val vm = ConnectViewModel(repo, fakeDiscovery)
        var continued = false

        composeRule.setContent {
            X3dLedTheme {
                ConnectScreen(
                    viewModel = vm,
                    onContinueToTrees = { continued = true }
                )
            }
        }

        composeRule.onNodeWithText("Not connected").assertIsDisplayed()
        composeRule.onNodeWithText("Discover").performScrollTo().performClick()
        composeRule.onNodeWithText("LivingRoomTree").performScrollTo().assertIsDisplayed()

        // Connect in Demo Mode and navigate
        composeRule.onNodeWithText("Demo Mode").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(
            "Connected: Demo Virtual Tree"
        ).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Go to Trees").performScrollTo().performClick()
        assertTrue(continued)
    }

    @Test
    fun displaysErrorBannerWhenHostUnreachableAndConnectsToMockServer() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(
                MockResponse().setBody(
                    """{"ver":"0.14.4","leds":{"count":500},"name":"LabTree","udpport":21324}"""
                )
            )
            server.start()

            val emptyDiscovery =
                object : WledDiscoveryService {
                    override fun discover(): Flow<List<WledDevice>> = flowOf(emptyList())
                }
            val vm = ConnectViewModel(WledRepository(), emptyDiscovery)

            composeRule.setContent {
                X3dLedTheme {
                    ConnectScreen(viewModel = vm, onContinueToTrees = {})
                }
            }

            composeRule.onNodeWithText("WLED Host or IP").performTextReplacement(server.hostName)
            composeRule.onNodeWithText("HTTP Port").performTextReplacement(server.port.toString())
            composeRule.onNodeWithText("Connect").performClick()
            composeRule.waitUntil(timeoutMillis = 3000) {
                try {
                    composeRule.onNodeWithText(
                        "Connection failed (${server.hostName})"
                    ).assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }

            composeRule.onNodeWithText("Connect").performClick()
            composeRule.waitUntil(timeoutMillis = 3000) {
                try {
                    composeRule.onNodeWithText("Connected: LabTree").assertIsDisplayed()
                    true
                } catch (_: AssertionError) {
                    false
                }
            }
        }
    }
}
