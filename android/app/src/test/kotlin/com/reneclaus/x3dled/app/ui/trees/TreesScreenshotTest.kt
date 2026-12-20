package com.reneclaus.x3dled.app.ui.trees

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.ui.components.ConnectButton
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the Trees page with real graphics and writes PNGs to `build/screenshots/` for eyeballing
 * (`./gradlew :app:testDebugUnitTest --tests '*TreesScreenshotTest*'`). A real map can be given
 * with the environment variable `TREE_CLOUD=<LedCloud json>` (a fresh Gradle daemon sees it);
 * otherwise a made-up cone of 600 LEDs.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h800dp-xxhdpi")
class TreesScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rendersTheTreeMap() {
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
        store.setActive(store.saveProfile("Tree Dec 10 22:22", cloud()).id)
        val vm = TreesViewModel(store, repo, controller)
        composeRule.setContent {
            X3dLedTheme { TreesScreen(viewModel = vm, topBarActions = { ConnectButton(connected = false, onClick = {}) }) }
        }

        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        shoot(dir, "trees_default")
        composeRule.onNodeWithTag("trees_3d").performTouchInput { swipeLeft() }
        shoot(dir, "trees_turned")
        composeRule.onNodeWithTag("trees_3d").performTouchInput { swipeUp() }
        shoot(dir, "trees_from_below")
        assertTrue(File(dir, "trees_default.png").exists())
    }

    private fun shoot(dir: File, name: String) {
        composeRule.waitForIdle()
        val view = composeRule.activity.window.decorView
        val bmp = Bitmap.createBitmap(1233, 2400, Bitmap.Config.ARGB_8888)
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1233, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, 1233, 2400)
        view.draw(android.graphics.Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun cloud(): LedCloud {
        System.getenv("TREE_CLOUD")?.let {
            return LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), File(it).readText())
        }
        val rnd = java.util.Random(7)
        return LedCloud(
            treeId = "cone",
            ledCount = 600,
            leds =
            List(600) {
                val z = 1.8 * it / 599
                val r = 0.55 * (1 - z / 1.8) * (0.6 + 0.4 * rnd.nextDouble())
                val a = it * 0.7
                val status = if (rnd.nextInt(10) == 0) LedStatus.INTERPOLATED else LedStatus.MEASURED
                LedPoint(it, r * cos(a), r * sin(a), z, status = status)
            }
        )
    }
}
