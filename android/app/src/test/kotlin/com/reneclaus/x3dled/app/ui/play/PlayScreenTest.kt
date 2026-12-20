package com.reneclaus.x3dled.app.ui.play

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.AimSource
import com.reneclaus.x3dled.app.playback.AimStatus
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.anim.AnimationRegistry
import com.reneclaus.x3dled.core.anim.ColorPalette
import com.reneclaus.x3dled.core.anim.DepthSliceAnimation
import com.reneclaus.x3dled.core.anim.Fireworks3DAnimation
import com.reneclaus.x3dled.core.anim.FlashlightAnimation
import com.reneclaus.x3dled.core.anim.TargetPracticeAnimation
import com.reneclaus.x3dled.core.anim.TrackingParams
import com.reneclaus.x3dled.core.anim.VolumetricFireAnimation
import kotlinx.coroutines.launch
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
class PlayScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun swipesBetweenAnimationsAndOpensParameters() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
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

        // Swiping the page left moves to the next animation.
        composeRule.onNodeWithTag("anim_pager").performTouchInput { swipeLeft() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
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
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(ColorPalette.FIRE.id, vm.uiState.value.playback.params.paletteId)
    }

    @Test
    fun fireworksParametersShowOneLineExplanationsAndToggle() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> },
                phoneTracker = object : AimSource {
                    override fun start(cloud: com.reneclaus.x3dled.core.model.LedCloud) = Unit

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
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertFalse(vm.uiState.value.playback.params.fireworkFadeWithSize)
    }

    @Test
    fun swipingDownOnTheParametersPanelClosesIt() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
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
        val repo = fakeWledRepository()
        runBlocking { repo.connectFake(500).getOrThrow() }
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
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            !vm.uiState.value.playback.isPlaying
        }
        composeRule.onNodeWithText("Play").assertIsDisplayed()
        runBlocking { repo.disconnect() }
    }

    @Test
    fun aButtonAnimationShowsItsButtonInsteadOfTheTreeWhilePlayingAndHoldsWithoutSwiping() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        runBlocking { repo.connectFake(500).getOrThrow() }
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> },
                phoneTracker = object : AimSource {
                    override fun start(cloud: com.reneclaus.x3dled.core.model.LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        val vm = PlayViewModel(store, repo, controller)
        vm.selectAnimation(DepthSliceAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.waitForIdle()
        // Stopped: the preview of the tree, no button.
        composeRule.onNodeWithTag("tree_canvas").assertIsDisplayed()
        composeRule.onAllNodesWithTag("press_button").assertCountEquals(0)
        // Playing: the button instead of the tree.
        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.isPlaying
        }
        composeRule.waitForIdle()
        val button = composeRule.onNodeWithTag("press_button")
        button.assertIsDisplayed().assertIsEnabled()
        composeRule.onAllNodesWithTag("tree_canvas").assertCountEquals(0)

        // Held from the moment the finger goes down, not when it lifts.
        button.performTouchInput { down(center) }
        assertTrue(DepthSliceAnimation.held())
        // A finger sliding sideways or up while holding neither lets go nor swipes the page.
        button.performTouchInput {
            moveBy(Offset(-width * 0.4f, 0f))
            moveBy(Offset(0f, -height * 0.4f))
        }
        composeRule.waitForIdle()
        assertTrue(DepthSliceAnimation.held())
        button.performTouchInput { up() }
        composeRule.waitForIdle()
        assertFalse(DepthSliceAnimation.held())
        assertEquals(DepthSliceAnimation.id, vm.uiState.value.playback.selectedAnimationId)
        composeRule.onAllNodesWithTag("params_sheet").assertCountEquals(0)

        // Stopped again: back to the preview.
        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            !vm.uiState.value.playback.isPlaying
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tree_canvas").assertIsDisplayed()
        composeRule.onAllNodesWithTag("press_button").assertCountEquals(0)
        runBlocking { repo.disconnect() }
    }

    @Test
    fun withoutATreeThePreviewAnimatesButPlayIsOff() {
        val vm = viewModel()
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithTag("play_toggle_button").assertIsNotEnabled()
        // The 3D view runs on its own while the page shows, without playing to a tree.
        val start = vm.uiState.value.playback.frameSequence
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.frameSequence >= start + 3L
        }
        assertFalse(vm.uiState.value.playback.isPlaying)
        assertFalse(vm.uiState.value.playback.isStreamingToWled)
    }

    @Test
    fun theStripWrapsAroundBothWays() {
        val vm = viewModel()
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        val all = AnimationRegistry.all
        // Right from the first animation is the last one.
        composeRule.onNodeWithTag("anim_pager").performTouchInput { swipeRight() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.selectedAnimationId == all.last().id
        }
        // And left from the last is the first again.
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("anim_pager").performTouchInput { swipeLeft() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.selectedAnimationId == all.first().id
        }
    }

    @Test
    fun tappingADotJumpsStraightToThatAnimation() {
        val vm = viewModel()
        val seen = mutableListOf<String>()
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        val all = AnimationRegistry.all
        val target = all.size - 3
        val collector =
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                lastController.state.collect { synchronized(seen) { seen += it.selectedAnimationId } }
            }
        composeRule.onNodeWithTag("page_dot_$target").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.selectedAnimationId == all[target].id
        }
        composeRule.waitForIdle()
        collector.cancel()
        composeRule.onNodeWithText(all[target].displayName).assertIsDisplayed()
        // Straight there: none of the animations in between was selected on the way.
        assertEquals(listOf(all.first().id, all[target].id), synchronized(seen) { seen.distinct() })
        // Back to the first one.
        composeRule.onNodeWithTag("page_dot_0").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.selectedAnimationId == all.first().id
        }
    }

    @Test
    fun theNameDropdownPicksAnAnimationByName() {
        val vm = viewModel()
        var actionsShown = false
        composeRule.setContent {
            X3dLedTheme { PlayScreen(viewModel = vm, topBarActions = { actionsShown = true }) }
        }
        assertTrue(actionsShown)
        val all = AnimationRegistry.all
        val target = all.size / 2
        composeRule.onNodeWithTag("anim_picker").performClick()
        composeRule.onNodeWithTag("anim_option_$target").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.selectedAnimationId == all[target].id
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("anim_menu").assertDoesNotExist()
        composeRule.onNodeWithText(all[target].displayName).assertIsDisplayed()
    }

    @Test
    fun theParametersPanelShowsOnlyWhatTheAnimationUses() {
        val vm = viewModel()
        vm.selectAnimation(VolumetricFireAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Flame Height").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Color Palette").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun theFlashlightsParametersComeInSectionsWithTheBeamsAngleOrDiameterAndAColorPicker() {
        val vm = viewModel()
        vm.selectAnimation(FlashlightAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.waitForIdle()
        for (heading in listOf("Overall", "Beam", "Glow")) composeRule.onNodeWithText(heading).performScrollTo().assertIsDisplayed()
        // A cone: its angle shows, not the cylinder's diameter.
        composeRule.onNodeWithTag("param_beamAngleDeg").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("10.0°").assertExists()
        assertTrue(composeRule.onAllNodesWithTag("param_beamDiameter").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("param_beamCylinder").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        composeRule.waitForIdle()
        assertTrue(vm.uiState.value.playback.params.beamCylinder)
        composeRule.onNodeWithTag("param_beamDiameter").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("param_beamAngleDeg").fetchSemanticsNodes().isEmpty())
        // The diameter shows in centimeters of the tree in use.
        val spec = FlashlightAnimation.parameters.first { it.key == "beamDiameter" }
        val height = TrackingParams.treeHeight(vm.uiState.value.activeProfile.cloud)
        composeRule.onNodeWithText(spec.formatValue(0.125f, height)).assertExists()
        // The beam's color: hue and saturation set apart.
        composeRule.onNodeWithTag("param_beamColor_hue").performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(120f) }
        composeRule.onNodeWithTag("param_beamColor_saturation").performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(0.8f) }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val p = vm.uiState.value.playback.params
        assertEquals(120f, p.beamColorHue, 0.5f)
        assertEquals(0.8f, p.beamColorSaturation, 0.01f)
    }

    @Test
    fun targetPracticeHasItsOwnExplosionPalette() {
        val vm = viewModel()
        vm.selectAnimation(TargetPracticeAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Explosion").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("explosionPalette_chip_${ColorPalette.ICE.id}")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val p = vm.uiState.value.playback.params
        assertEquals(ColorPalette.ICE.id, p.explosionPaletteId)
        assertEquals(TargetPracticeAnimation.defaults.paletteId, p.paletteId)
    }

    @Test
    fun theProjectionsParametersPickTheGif() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        val gifs = com.reneclaus.x3dled.app.data.GifLibrary(null)
        val picked = gifs.add(com.reneclaus.x3dled.app.data.GifLibraryTest.tinyGif(200))!!
        gifs.select(null)
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> }
            )
        val vm = PlayViewModel(store, repo, controller, gifs)
        vm.selectAnimation(com.reneclaus.x3dled.core.anim.ProjectionAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        // The page itself no longer has a GIF button: it moved into the parameters.
        assertTrue(composeRule.onAllNodesWithText("Choose GIF").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("Show parameters").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Size").performScrollTo()
        composeRule.onNodeWithTag("gif_tile_builtin").assertIsDisplayed().assertIsSelected()
        composeRule.onNodeWithTag("gif_add").assertIsDisplayed()
        composeRule.onNodeWithTag("gif_tile_$picked").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            com.reneclaus.x3dled.core.anim.ProjectionAnimation.gif?.width == 1
        }
        assertEquals(picked, gifs.selected.value)
        composeRule.onNodeWithTag("gif_tile_$picked").assertIsSelected()
        com.reneclaus.x3dled.core.anim.ProjectionAnimation.gif = null
    }

    @Test
    fun phoneAnimationsShowWhetherTheTreeIsLocated() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
                // A phone tracker that finds the tree as soon as it starts.
        val tracker =
            object : AimSource {
                var listener: ((AimStatus?) -> Unit)? = null

                override fun start(cloud: com.reneclaus.x3dled.core.model.LedCloud) {
                    listener?.invoke(AimStatus(cameraOn = true, located = true, message = "Found you"))
                }

                override fun stop() = Unit

                override fun setStatusListener(listener: ((AimStatus?) -> Unit)?) {
                    this.listener = listener
                }
            }
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> },
                phoneTracker = tracker
            )
        val vm = PlayViewModel(store, repo, controller)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        // An animation that does not follow the phone has no locator.
        composeRule.onNodeWithTag("tree_locator").assertDoesNotExist()

        vm.selectAnimation(TargetPracticeAnimation.id)
        composeRule.waitForIdle()
        // No controller yet: nothing can play, so nothing is searched for.
        composeRule.onNodeWithContentDescription("Waiting to connect...").assertIsDisplayed()

        runBlocking { repo.connectFake(500).getOrThrow() }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.canPlay
        }
        composeRule.waitForIdle()
        // Connected but not playing: the tracker does not run yet.
        composeRule.onNodeWithContentDescription("Tracking starts on Play").assertIsDisplayed()

        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.isPlaying
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Tree Located").assertIsDisplayed()

        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            !vm.uiState.value.playback.isPlaying
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Tracking starts on Play").assertIsDisplayed()
        runBlocking { repo.disconnect() }
    }

    @Test
    fun longPressingTheLocatorLightTogglesRecordingWithoutBlockingTheSwipeUp() {
        val vm = viewModel()
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        vm.selectAnimation(TargetPracticeAnimation.id)
        composeRule.waitForIdle()
        val dot = composeRule.onNodeWithTag("tree_locator_dot")
        fun recording() = vm.uiState.value.playback.flashlightRecording

        // A quick tap does nothing.
        dot.performTouchInput { click() }
        composeRule.waitForIdle()
        assertFalse(recording())

        // A long press turns recording on, and another turns it off.
        dot.performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertTrue(recording())
        composeRule.onNodeWithTag("tree_locator_dot")
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "recording"
            ))
        dot.performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertFalse(recording())

        // A swipe up that starts on the light still opens the parameters, and records nothing.
        dot.performTouchInput { swipeUp(startY = centerY, endY = centerY - 400f, durationMillis = 150) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("params_sheet").assertIsDisplayed()
        assertFalse(recording())
    }

    private lateinit var lastController: PlaybackController

    private fun viewModel(): PlayViewModel {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> },
                phoneTracker = object : AimSource {
                    override fun start(cloud: com.reneclaus.x3dled.core.model.LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        lastController = controller
        return PlayViewModel(store, repo, controller)
    }
}
