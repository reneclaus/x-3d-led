package com.reneclaus.x3dled.app.ui.play

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.AimSource
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.ui.components.ConnectButton
import com.reneclaus.x3dled.app.ui.components.TreesButton
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.anim.HideAndSeekAnimation
import com.reneclaus.x3dled.core.model.LedCloud
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the Play page with real graphics and writes PNGs to `build/screenshots/` for eyeballing
 * (`./gradlew :app:testDebugUnitTest --tests '*PlayScreenshotTest*'`).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h800dp-xxhdpi")
class PlayScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rendersEachAnimationPage() {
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
                phoneTracker = object : AimSource {
                    override fun start(cloud: LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        val vm = PlayViewModel(store, repo, controller)
        composeRule.setContent {
            X3dLedTheme {
                PlayScreen(
                    viewModel = vm,
                    topBarActions = {
                        TreesButton(onClick = {})
                        ConnectButton(connected = true, onClick = {})
                    }
                )
            }
        }

        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        for (anim in vm.uiState.value.animations) {
            vm.selectAnimation(anim.id)
            // The 3D view animates by itself while the page shows: let it run a little.
            Thread.sleep(800)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.waitForIdle()
            val view = composeRule.activity.window.decorView
            val bmp = Bitmap.createBitmap(1080, 2100, Bitmap.Config.ARGB_8888)
            view.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2100, android.view.View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, 1080, 2100)
            view.draw(android.graphics.Canvas(bmp))
            File(dir, "play_${anim.id}.png").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        assertTrue(dir.listFiles()!!.isNotEmpty())
    }

    @Test
    fun rendersTheParametersOfTheAnimationsThatFollowThePhone() {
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
                phoneTracker = object : AimSource {
                    override fun start(cloud: LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        val vm = PlayViewModel(store, repo, controller)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        for (anim in vm.uiState.value.animations.filter { it.usesPhonePose }) {
            vm.selectAnimation(anim.id)
            composeRule.waitForIdle()
            if (composeRule.onAllNodesWithTag("params_sheet").fetchSemanticsNodes().isEmpty()) {
                composeRule.onNodeWithContentDescription("Show parameters").performClick()
                composeRule.waitForIdle()
            }
            // Tall enough for the whole panel (70% of the height).
            val w = 1080
            val h = 7000
            val view = composeRule.activity.window.decorView
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            view.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, w, h)
            composeRule.waitForIdle()
            view.draw(android.graphics.Canvas(bmp))
            File(dir, "params_${anim.id}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** Hide and Seek's button while the tree plays, at rest and held down. */
    @Test
    fun rendersThePressButtonPlayingAndHeld() {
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
                    override fun start(cloud: LedCloud) = Unit

                    override fun stop() = Unit
                }
            )
        val vm = PlayViewModel(store, repo, controller)
        vm.selectAnimation(HideAndSeekAnimation.id)
        composeRule.setContent { X3dLedTheme { PlayScreen(viewModel = vm) } }
        composeRule.onNodeWithTag("play_toggle_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.uiState.value.playback.isPlaying
        }
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        fun shoot(name: String) {
            composeRule.mainClock.advanceTimeBy(300)
            composeRule.waitForIdle()
            val view = composeRule.activity.window.decorView
            val bmp = Bitmap.createBitmap(1080, 2100, Bitmap.Config.ARGB_8888)
            view.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2100, android.view.View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, 1080, 2100)
            view.draw(android.graphics.Canvas(bmp))
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        shoot("press_button_playing.png")
        composeRule.onNodeWithTag("press_button").performTouchInput { down(center) }
        shoot("press_button_held.png")
        composeRule.onNodeWithTag("press_button").performTouchInput { up() }
        composeRule.onNodeWithTag("play_toggle_button").performClick()
        runBlocking { repo.disconnect() }
    }

    @Test
    fun rendersTheTreeLocatorBothWays() {
        composeRule.setContent {
            X3dLedTheme {
                androidx.compose.foundation.layout.Column(
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(24.dp),
                    modifier = androidx.compose.ui.Modifier
                        .background(androidx.compose.ui.graphics.Color(0xFF0B1118))
                        .padding(24.dp)
                ) {
                    TreeLocatorBadge(LocatorState.WAITING)
                    TreeLocatorBadge(LocatorState.READY)
                    TreeLocatorBadge(LocatorState.SEARCHING)
                    TreeLocatorBadge(LocatorState.LOCATED)
                }
            }
        }
        composeRule.waitForIdle()
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        val view = composeRule.activity.window.decorView
        val bmp = Bitmap.createBitmap(1080, 1000, Bitmap.Config.ARGB_8888)
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, 1080, 1000)
        view.draw(android.graphics.Canvas(bmp))
        File(dir, "tree_locator.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
