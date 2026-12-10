package com.x3dled.app.ui.scan

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.colorscan.ScanKeyframes
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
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
    fun withoutCameraOrWledStartIsDisabledAndPointsToConnect() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vm = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        var openedConnect = 0
        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(viewModel = vm, onTreeSaved = {}, onOpenConnect = { openedConnect++ })
            }
        }

        composeRule.onNodeWithTag("scan_grant_camera").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_no_wled").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("scan_start").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("scan_open_connect").performScrollTo().performClick()
        assertEquals(1, openedConnect)
    }

    @Test
    fun keepRawRecordingSwitchIsPersisted() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vm = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(viewModel = vm, onTreeSaved = {}, onOpenConnect = {})
            }
        }

        composeRule.onNodeWithTag("scan_keep_raw").performScrollTo().assertIsOn().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scan_keep_raw").assertIsOff()
        assertFalse(vm.state.value.keepRawRecording)
        val reopened = ScanViewModel(ctx, WledRepository(), TreeProfileStore(ctx))
        assertFalse(reopened.state.value.keepRawRecording)
    }

    @Test
    fun rescanOfASavedTreeShowsItsProgressAndCanBeCancelled() {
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
                ScanScreen(viewModel = vm, onTreeSaved = {}, onOpenConnect = {})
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
}
