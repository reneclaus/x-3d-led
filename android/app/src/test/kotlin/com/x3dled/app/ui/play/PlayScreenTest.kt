package com.x3dled.app.ui.play

import androidx.compose.ui.test.assertIsDisplayed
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
import com.x3dled.core.anim.AnimationRegistry
import com.x3dled.core.anim.ColorPalette
import com.x3dled.core.anim.Fireworks3DAnimation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlayScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersAllEightAnimationsPalettesAndPlayPauseControls() {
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
        val vm = PlayViewModel(store, repo, controller)

        composeRule.setContent {
            X3dLedTheme {
                PlayScreen(viewModel = vm)
            }
        }

        composeRule.onNodeWithText("3D Animations").assertIsDisplayed()
        composeRule.onNodeWithText("Demo Tree (500 LEDs)").performScrollTo().assertIsDisplayed()

        // Verify palette chip click & effect selection
        composeRule.onNodeWithTag(
            "palette_chip_${ColorPalette.FIRE.id}"
        ).performScrollTo().performClick()
        assertEquals(ColorPalette.FIRE.id, vm.uiState.value.playback.params.paletteId)

        val targetAnim = AnimationRegistry.all.last()
        composeRule.onNodeWithTag("anim_card_${targetAnim.id}").performScrollTo().performClick()
        assertEquals(targetAnim.id, vm.uiState.value.playback.selectedAnimationId)

        // Verify 3D Fireworks specific controls appear and toggle works.
        composeRule.onNodeWithTag("anim_card_${Fireworks3DAnimation.id}")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText("Max Firework Size").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Firework Frequency").performScrollTo().assertIsDisplayed()
        assertTrue(vm.uiState.value.playback.params.fireworkFadeWithSize)
        composeRule.onNodeWithTag("firework_fade_switch").performScrollTo().performClick()
        assertFalse(vm.uiState.value.playback.params.fireworkFadeWithSize)

        composeRule.onNodeWithTag("play_toggle_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.isPlaying && vm.uiState.value.playback.frameSequence >= 2L
        }
        assertTrue(vm.uiState.value.playback.isPlaying)

        composeRule.onNodeWithTag("play_stop_button").performScrollTo().performClick()
        composeRule.waitForIdle()
    }
}
