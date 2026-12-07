package com.x3dled.app.ui.scan

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledRepository
import org.junit.Assert.assertTrue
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
    fun runsDemoScanShowsResultAndSavesTreeProfile() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val vm =
            ScanViewModel(
                appContext = ctx,
                wledRepository = WledRepository(),
                treeProfileStore = store,
                demoFrameIntervalMs = 0L
            )
        var savedCallbackCalled = false

        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(
                    viewModel = vm,
                    onTreeSaved = { savedCallbackCalled = true }
                )
            }
        }

        composeRule.onNodeWithText("3D Tree Scan").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_start_demo_button").performScrollTo().performClick()

        try {
            composeRule.waitUntil(timeoutMillis = 20_000L) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                vm.uiState.value.result != null || vm.uiState.value.errorMessage != null
            }
        } catch (e: Throwable) {
            val st = vm.uiState.value
            throw AssertionError(
                "Timed out: error=${st.errorMessage}, isRecon=${st.isReconstructing}, " +
                    "stage=${st.reconStage}, frames=${st.diagnostics.frameCount}, " +
                    "scanning=${st.diagnostics.isScanning}",
                e
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Reconstruction Complete").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("scan_save_profile_button").performScrollTo().performClick()

        composeRule.onNodeWithTag("save_profile_name_input").performTextReplacement("Patio Pine")
        composeRule.onNodeWithTag("confirm_save_profile_button").performClick()

        composeRule.waitForIdle()
        assertTrue(savedCallbackCalled)
        assertTrue(store.profiles.value.any { it.name == "Patio Pine" })
    }

    @Test
    fun rescanBannerDisplaysMissingLedColorLegend() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val demoProfile = store.profiles.value.first()
        store.requestMergeForProfile(demoProfile.id)
        val vm =
            ScanViewModel(
                appContext = ctx,
                wledRepository = WledRepository(),
                treeProfileStore = store,
                demoFrameIntervalMs = 0L
            )

        composeRule.setContent {
            X3dLedTheme {
                ScanScreen(viewModel = vm)
            }
        }

        composeRule.onNodeWithTag("scan_merge_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Missing").assertIsDisplayed()
        composeRule.onNodeWithText("Move for 3D").assertIsDisplayed()
        composeRule.onNodeWithText("Locked").assertIsDisplayed()
        composeRule.onNodeWithText("Anchor").assertIsDisplayed()
    }
}
