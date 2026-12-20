package com.reneclaus.x3dled.app.ui.scan

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.scan.LiveColorScan
import com.reneclaus.x3dled.app.scan.ScanUiState
import com.reneclaus.x3dled.app.ui.components.ConnectButton
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ScanScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun withoutCameraOrWledStartIsDisabledAndTheConnectionButtonGlows() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vm = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        var openedConnect = 0
        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(
                    viewModel = vm,
                    onTreeSaved = {},
                    topBarActions = { ConnectButton(connected = false, onClick = { openedConnect++ }, glowing = true) }
                )
            }
        }

        composeRule.onNodeWithTag("scan_grant_camera").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_start").assertIsNotEnabled()
        composeRule.onNodeWithTag("scan_pause").assertIsNotEnabled()
        composeRule.onNodeWithTag("scan_inspect").assertIsNotEnabled()
        // No notice or button of its own: the connection button at the top right is the way.
        composeRule.onNodeWithTag("scan_no_wled").assertDoesNotExist()
        composeRule.onNodeWithTag("scan_open_connect").assertDoesNotExist()
        composeRule.onNodeWithTag("connect_button").performClick()
        assertEquals(1, openedConnect)
    }

    @Test
    fun closingRemovesTheCameraAtOnce() {
        // A SurfaceView ignores the page's fade-out: it must not outlive the close.
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        val vm = ScanViewModel(app, WledRepository(), TreeProfileStore(app))
        var closed = 0
        composeRule.setContent {
            X3dLedTheme { ScanScreen(viewModel = vm, onTreeSaved = {}, onClose = { closed++ }) }
        }
        composeRule.onNodeWithTag("scan_camera").assertExists()
        composeRule.onNodeWithTag("scan_close").performClick()
        assertEquals(1, closed)
        composeRule.onNodeWithTag("scan_camera").assertDoesNotExist()
    }

    @Test
    fun keepRawRecordingSwitchIsPersisted() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vm = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(viewModel = vm, onTreeSaved = {})
            }
        }

        composeRule.onNodeWithTag("scan_keep_raw").assertIsOn().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scan_keep_raw").assertIsOff()
        assertFalse(vm.state.value.keepRawRecording)
        val reopened = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        assertFalse(reopened.state.value.keepRawRecording)
    }

    @Test
    fun rescanOfASavedTreeShowsItsProgressAndCanBeCanceled() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val cloud =
            LedCloud(
                treeId = "t",
                ledCount = 3,
                leds = List(3) { LedPoint(it, 0.0, 0.0, it * 0.1, status = LedStatus.MEASURED) }
            )
        val kfs =
            ScanKeyframes(
                ledCount = 3,
                fxPixels = 1400.0,
                sensorOrientation = 90,
                takes = 1,
                keyframes = listOf(
                    ScanKeyframes.Keyframe(0L, intArrayOf(0, 1), DoubleArray(4), null)
                ),
                needViews = setOf(2)
            )
        val tree = store.saveProfile("Porch Fir", cloud, kfs)
        val vm = ScanViewModel(ctx, WledRepository(), store)
        store.requestRescan(tree.id)
        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(viewModel = vm, onTreeSaved = {})
            }
        }
        composeRule.waitUntil(5_000) { vm.state.value.rescan != null }
        val target = vm.state.value.rescan!!
        assertEquals(tree.id, target.treeId)
        assertEquals(1, target.needViews)
        composeRule.onNodeWithTag("scan_rescan_banner").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("scan_rescan_cancel").performScrollTo().performClick()
        composeRule.waitUntil(5_000) { vm.state.value.rescan == null }
        assertNull(store.rescanTarget.value)
        composeRule.onNodeWithTag("scan_rescan_banner").assertDoesNotExist()
    }

    private class RecordingActions : ScanActions {
        val calls = ArrayList<String>()
        override fun startScan() { calls.add("start") }
        override fun stopScan() { calls.add("finish") }
        override fun pauseScan() { calls.add("pause") }
        override fun resumeScan() { calls.add("resume") }
        override fun setInspecting(on: Boolean) { calls.add("inspect $on") }
        override fun setKeepRawRecording(keep: Boolean) = Unit
        override fun cancelRescan() = Unit
        override fun deleteTake(name: String) = Unit
    }

    @Test
    fun whileScanningPauseResumeInspectAndFinishDoWhatTheySay() {
        val actions = RecordingActions()
        var state by mutableStateOf(
            ScanUiState(previewing = true, scanning = true, wledLabel = "Tree · 3 LEDs", live = LiveColorScan.Snapshot(ledCount = 3, captured = 1, weak = 1, unseen = 1))
        )
        composeRule.setContent {
            X3dLedTheme { ScanPage(state = state, actions = actions, onClose = {}) }
        }
        // Scanning: the guide views and progress show, Inspect waits for a pause, the page can't be left.
        composeRule.onNodeWithTag("scan_side_view").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_top_view").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_progress").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_close").assertDoesNotExist()
        composeRule.onNodeWithTag("scan_inspect").assertIsNotEnabled()
        composeRule.onNodeWithTag("scan_pause").assertTextEquals("Pause").performClick()
        state = state.copy(paused = true)
        composeRule.onNodeWithTag("scan_pause").assertTextEquals("Resume")
        composeRule.onNodeWithTag("scan_inspect").assertIsEnabled().performClick()
        state = state.copy(inspecting = true)
        composeRule.onNodeWithTag("scan_inspect_key").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_inspect").performClick()
        composeRule.onNodeWithTag("scan_pause").performClick()
        composeRule.onNodeWithTag("scan_finish").performClick()
        assertEquals(listOf("pause", "inspect true", "inspect false", "resume", "finish"), actions.calls)
    }

    @Test
    fun cameraFallbacksShowBeforeTheScanAndTheCalibrationWhileItRuns() {
        val actions = RecordingActions()
        val warning = "The phone gives no lens calibration: a 70° view is assumed, so the tree may come out stretched or squashed."
        var state by mutableStateOf(ScanUiState(previewing = true, status = "Ready", wledLabel = "Tree · 3 LEDs", cameraWarnings = listOf(warning)))
        composeRule.setContent {
            X3dLedTheme { ScanPage(state = state, actions = actions, onClose = {}) }
        }
        composeRule.onNodeWithTag("scan_camera_warnings").assertIsDisplayed()
        composeRule.onNodeWithText(warning).assertIsDisplayed()
        composeRule.onNodeWithTag("scan_calibrating").assertDoesNotExist()
        // Start calibrates first: the tree flashes its colors, Start waits.
        state = state.copy(calibrating = true)
        composeRule.onNodeWithTag("scan_calibrating").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_start").assertIsNotEnabled()
        // A calibration that did not fully work says so while scanning.
        state = state.copy(
            calibrating = false,
            scanning = true,
            calibrationWarning = "The LEDs look dim to the camera: come closer to the tree.",
            live = LiveColorScan.Snapshot(ledCount = 3, captured = 1, weak = 1, unseen = 1)
        )
        composeRule.onNodeWithTag("scan_calibrating").assertDoesNotExist()
        composeRule.onNodeWithTag("scan_calibration_warning").assertIsDisplayed()
        state = state.copy(paused = true)
        composeRule.onNodeWithTag("scan_calibration_warning").assertDoesNotExist()
    }

    @Test
    fun inspectShowsLocalizedGreenPartialYellowAndTheRestRed() {
        val rgb = com.reneclaus.x3dled.app.scan.ScanController.inspectFrame(4, byteArrayOf(2, 1, 0))
        fun led(i: Int) = Triple(rgb[3 * i].toInt() and 255, rgb[3 * i + 1].toInt() and 255, rgb[3 * i + 2].toInt() and 255)
        assertEquals(Triple(0, 200, 30), led(0))
        assertEquals(Triple(230, 150, 0), led(1))
        assertEquals(Triple(230, 20, 0), led(2))
        assertEquals("no coverage yet: not found", Triple(230, 20, 0), led(3))
    }
}
