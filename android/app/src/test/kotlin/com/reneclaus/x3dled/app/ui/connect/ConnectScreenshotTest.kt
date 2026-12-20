package com.reneclaus.x3dled.app.ui.connect

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.SavedWledDevice
import com.reneclaus.x3dled.app.data.WledDeviceStore
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledDiscoveryService
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.core.model.WledDevice
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the connection panel with a few controllers and writes PNGs to `build/screenshots/` for
 * eyeballing (`./gradlew :app:testDebugUnitTest --tests '*ConnectScreenshotTest*'`).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h800dp-xxhdpi")
class ConnectScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rendersTheDeviceList() {
        val store = WledDeviceStore(null)
        store.put(
            SavedWledDevice(
                id = WledDeviceStore.manualId("10.0.0.5", 80),
                manual = true,
                defaultName = "Lab bench",
                host = "10.0.0.5",
                lastConnectedAt = 200
            )
        )
        store.put(
            SavedWledDevice(
                id = WledDeviceStore.discoveredId("Porch"),
                manual = false,
                defaultName = "Porch",
                customName = "Front porch tree",
                host = "192.168.1.20",
                lastConnectedAt = 300
            )
        )
        val discovery =
            object : WledDiscoveryService {
                override fun discover(): Flow<List<WledDevice>> =
                    flowOf(
                        listOf(
                            WledDevice(name = "Porch", host = "192.168.1.21"),
                            WledDevice(name = "wled-attic", host = "192.168.1.40")
                        )
                    )
            }
        val vm = ConnectViewModel(WledRepository(), discovery, store)
        composeRule.setContent {
            X3dLedTheme {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    tonalElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp)
                ) {
                    ConnectScreen(viewModel = vm, onClose = {})
                }
            }
        }

        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        shoot(dir, "connect_list")
        assertTrue(File(dir, "connect_list.png").exists())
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
}
