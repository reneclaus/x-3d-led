package com.x3dled.app.ui.trees

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.PlaybackController
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.colorscan.ScanKeyframes
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TreesScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun displaysDemoAndSavedTreesSwitchesActiveAndTogglesStatusOnTree() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = WledRepository()
        runBlocking { repo.connectDemo(500) }
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> }
            )
        val saved =
            store.saveProfile(
                "Balcony Cedar",
                LedCloud(
                    treeId = "c",
                    ledCount = 2,
                    leds =
                    listOf(
                        LedPoint(0, 0.0, 0.0, 0.0, status = LedStatus.MEASURED),
                        LedPoint(1, 0.1, 0.0, 0.5, status = LedStatus.MEASURED)
                    )
                )
            )
        store.setActive(TreeProfileStore.DEMO_TREE_ID)
        val vm = TreesViewModel(store, repo, controller)

        composeRule.setContent {
            X3dLedTheme {
                TreesScreen(viewModel = vm)
            }
        }

        composeRule.onNodeWithText("Tree Profiles").assertIsDisplayed()
        composeRule.onNodeWithTag("led_strip_status_bar").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("trees_show_status_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(vm.uiState.value.isShowingStatusOnTree)
        composeRule.onNodeWithTag("trees_show_status_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertFalse(vm.uiState.value.isShowingStatusOnTree)

        composeRule.onNodeWithText("Demo Tree (500 LEDs)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Balcony Cedar").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("tree_activate_${saved.id}").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(saved.id, store.activeProfile.value.id)
        // Saved before scans kept their keyframes: no rescan.
        composeRule.onNodeWithTag("trees_rescan_button").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun rescanButtonSelectsTheTreeAndOpensTheScan() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = WledRepository()
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> }
            )
        val saved =
            store.saveProfile(
                "Garden Spruce",
                LedCloud(
                    treeId = "c",
                    ledCount = 2,
                    leds = List(2) { LedPoint(it, 0.0, 0.0, it * 0.5, status = LedStatus.MEASURED) }
                ),
                ScanKeyframes(
                    2,
                    1400.0,
                    90,
                    1,
                    listOf(ScanKeyframes.Keyframe(0L, intArrayOf(0, 1), DoubleArray(4), null))
                )
            )
        val vm = TreesViewModel(store, repo, controller)
        var opened = 0
        composeRule.setContent {
            X3dLedTheme {
                TreesScreen(viewModel = vm, onRescan = { opened++ })
            }
        }
        composeRule.onNodeWithText("Inspecting: Garden Spruce").assertIsDisplayed()
        composeRule.onNodeWithTag(
            "trees_rescan_button"
        ).performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, opened)
        assertEquals(saved.id, store.rescanTarget.value)
    }
}
