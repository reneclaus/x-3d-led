package com.x3dled.app.ui.play

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.AimSource
import com.x3dled.app.playback.PlaybackController
import com.x3dled.app.ui.components.ConnectButton
import com.x3dled.app.ui.components.TreesButton
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.LedCloud
import java.io.File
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
                aimSource = object : AimSource {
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
                        ConnectButton(connected = true, onClick = {})
                        TreesButton(onClick = {})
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
}
