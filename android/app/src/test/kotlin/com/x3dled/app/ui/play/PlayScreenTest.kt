package com.x3dled.app.ui.play

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.AimSource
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
    fun swipesBetweenAnimationsAndOpensParameters() {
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

        val first = AnimationRegistry.all.first()
        composeRule.onNodeWithText(first.displayName).assertIsDisplayed()
        composeRule.onNodeWithText("Demo Tree (500 LEDs)").assertIsDisplayed()

        // Swiping the page left moves to the next animation.
        composeRule.onNodeWithTag("anim_pager").performTouchInput { swipeLeft() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            vm.uiState.value.playback.selectedAnimationId == AnimationRegistry.all[1].id
        }

        // Swiping up (or tapping the hint) opens the parameters for that animation.
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.onNodeWithTag("params_sheet").assertIsDisplayed()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("palette_chip_${ColorPalette.FIRE.id}")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(ColorPalette.FIRE.id, vm.uiState.value.playback.params.paletteId)
    }

    @Test
    fun fireworksParametersShowOneLineExplanationsAndToggle() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = WledRepository()
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> },
                aimSource = object : AimSource {
                    override fun start(cloud: com.x3dled.core.model.LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        val vm = PlayViewModel(store, repo, controller)
        vm.selectAnimation(Fireworks3DAnimation.id)

        composeRule.setContent {
            X3dLedTheme {
                PlayScreen(viewModel = vm)
            }
        }
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Max Firework Size").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("How many bursts launch per second.")
            .performScrollTo()
            .assertIsDisplayed()
        assertTrue(vm.uiState.value.playback.params.fireworkFadeWithSize)
        composeRule.onNodeWithTag("param_fireworkFadeWithSize")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        assertFalse(vm.uiState.value.playback.params.fireworkFadeWithSize)
    }

    @Test
    fun swipingDownOnTheParametersPanelClosesIt() {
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
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.onNodeWithTag("params_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("params_sheet").performTouchInput { swipeDown() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("params_sheet").fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun singlePlayButtonStartsAndStops() {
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
        composeRule.onNodeWithText("Play").assertIsDisplayed()
        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.isPlaying && vm.uiState.value.playback.frameSequence >= 2L
        }
        composeRule.onNodeWithText("Stop").assertIsDisplayed()

        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) { !vm.uiState.value.playback.isPlaying }
        composeRule.onNodeWithText("Play").assertIsDisplayed()
    }
}
