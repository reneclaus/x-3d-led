package com.reneclaus.x3dled.app.ui.scan

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.scan.LiveColorScan
import com.reneclaus.x3dled.app.scan.ScanDot
import com.reneclaus.x3dled.app.scan.ScanUiState
import com.reneclaus.x3dled.app.ui.components.ConnectButton
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.colorscan.ScanGuide
import java.io.File
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the scan page with a made-up scan of the demo tree, half walked around, and writes
 * PNGs to `build/screenshots/` for eyeballing (`./gradlew :app:testDebugUnitTest --tests '*ScanScreenshotTest*'`).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h800dp-xxhdpi")
class ScanScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private object NoActions : ScanActions {
        override fun startScan() = Unit
        override fun stopScan() = Unit
        override fun pauseScan() = Unit
        override fun resumeScan() = Unit
        override fun setInspecting(on: Boolean) = Unit
        override fun setKeepRawRecording(keep: Boolean) = Unit
        override fun cancelRescan() = Unit
        override fun deleteTake(name: String) = Unit
    }

    @Test
    fun rendersTheScanPage() {
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        var connected by mutableStateOf(false)
        var state by mutableStateOf(ScanUiState(previewing = true, status = "Camera closed"))
        composeRule.setContent {
            X3dLedTheme {
                ScanPage(
                    state = state,
                    actions = NoActions,
                    onClose = {},
                    topBarActions = { ConnectButton(connected = connected, onClick = {}, glowing = !connected) }
                ) {
                    androidx.compose.foundation.layout.Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(listOf(Color(0xFF2A2418), Color(0xFF14110C), Color(0xFF1E1810)))
                        )
                    )
                }
            }
        }
        shoot(dir, "scan_not_connected")
        connected = true
        state = ScanUiState(previewing = true, status = "Ready", wledLabel = "Tree · 600 LEDs")
        shoot(dir, "scan_ready")
        state = ScanUiState(
            previewing = true,
            status = "Ready",
            wledLabel = "Tree · 600 LEDs",
            cameraWarnings = listOf(
                "The camera can't film 1080p at 60 fps: using 720p at 60 fps, so distant LEDs are harder to see.",
                "The phone gives no lens calibration: a 70° view is assumed, so the tree may come out stretched or squashed."
            )
        )
        shoot(dir, "scan_camera_warnings")
        state = ScanUiState(previewing = true, status = "Ready", wledLabel = "Tree · 600 LEDs", calibrating = true)
        shoot(dir, "scan_calibrating")
        val scanning = halfWalkedScan()
        state = scanning
        shoot(dir, "scan_scanning")
        state = scanning.copy(paused = true, inspecting = true, identifiedDots = emptyList(), hintDots = emptyList())
        shoot(dir, "scan_inspecting")
        assertTrue(File(dir, "scan_scanning.png").exists())
    }

    @Test
    fun rendersTheResultPage() {
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val demo = TreeProfileStore.buildDemoTreeProfile(ctx.assets.open("demo_tree.csv").bufferedReader().readText()).cloud
        val cloud = demo.copy(
            leds = demo.leds.map { if (it.index % 17 == 3) it.copy(status = com.reneclaus.x3dled.core.model.LedStatus.INTERPOLATED) else it }
        )
        val result = com.reneclaus.x3dled.app.scan.ScanResult(
            cloud = cloud,
            summary = "keyframes 812/820 registered, 565 points, residual p50 0.4 px",
            identified = 598,
            ledCount = cloud.ledCount,
            notPlaced = cloud.leds.filter { it.status != com.reneclaus.x3dled.core.model.LedStatus.MEASURED }.map { it.index },
            treeHeightM = 1.75,
            comparison = com.reneclaus.x3dled.core.model.ScanComparison.compare(null, cloud)
        )
        composeRule.setContent {
            X3dLedTheme {
                androidx.compose.material3.Surface {
                    ScanResultPage(result = result, onSave = { _, _ -> }, onUpdate = {}, onDiscard = {})
                }
            }
        }
        shoot(dir, "scan_result")
        assertTrue(File(dir, "scan_result.png").exists())
    }

    /** A rescan of the demo tree that found 8 LEDs new and moved 3: those must stand out. */
    @Test
    fun rendersARescanResultPage() {
        val dir = File(System.getProperty("screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cloud = TreeProfileStore.buildDemoTreeProfile(ctx.assets.open("demo_tree.csv").bufferedReader().readText()).cloud
        val before = cloud.copy(
            leds = cloud.leds.map {
                when {
                    it.index % 83 == 5 -> it.copy(status = com.reneclaus.x3dled.core.model.LedStatus.INTERPOLATED)
                    it.index % 197 == 40 -> it.copy(x = it.x + 0.1)
                    else -> it
                }
            }
        )
        val comparison = com.reneclaus.x3dled.core.model.ScanComparison.compare(before, cloud)
        val result = com.reneclaus.x3dled.app.scan.ScanResult(
            cloud = cloud,
            summary = "keyframes 1630/1640 registered, 600 points, residual p50 0.4 px",
            identified = 600,
            ledCount = cloud.ledCount,
            notPlaced = emptyList(),
            treeHeightM = 1.75,
            comparison = comparison
        )
        composeRule.setContent {
            X3dLedTheme {
                androidx.compose.material3.Surface {
                    ScanResultPage(result = result, onSave = { _, _ -> }, onUpdate = {}, onDiscard = {})
                }
            }
        }
        shoot(dir, "scan_rescan_result")
        assertTrue(File(dir, "scan_rescan_result.png").exists())
    }

    /**
     * The demo tree with the camera walked from azimuth 0 to 150 degrees: LEDs facing that arc
     * localized, a band at its edges partial, the far side unseen; the camera at 150 degrees.
     */
    private fun halfWalkedScan(): ScanUiState {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cloud = TreeProfileStore.buildDemoTreeProfile(ctx.assets.open("demo_tree.csv").bufferedReader().readText()).cloud
        val n = cloud.ledCount
        val rnd = java.util.Random(3)
        val walkedFrom = 0.0
        val walkedTo = 150 * PI / 180
        val coverage = ByteArray(n) { i ->
            val p = cloud.leds[i]
            val a = atan2(p.y, p.x)
            val r = Math.hypot(p.x, p.y)
            // Angular distance outside the walked arc (0 inside); LEDs near the trunk count as inside.
            val mid = (walkedFrom + walkedTo) / 2
            val off = Math.abs(Math.IEEEremainder(a - mid, 2 * PI)) - (walkedTo - walkedFrom) / 2
            val outside = if (r < 0.12) 0.0 else off
            when {
                outside < 0.6 && rnd.nextDouble() > 0.04 -> ColorScanSession.CAPTURED
                outside < 1.1 -> ColorScanSession.WEAK
                else -> ColorScanSession.UNSEEN
            }.toByte()
        }
        val points = cloud.leds.filter { coverage[it.index] != ColorScanSession.UNSEEN.toByte() }
            .associate { it.index to doubleArrayOf(it.x, it.y, it.z) }
        val guide = ScanGuide.build(n, points, doubleArrayOf(0.0, 0.0, 1.0), 1.0)!!
        val camAt = walkedTo
        val view = camAt + PI // looking at the tree
        // The camera picture: LEDs on the near side, orthographic, the tree filling the frame.
        val fx = cos(view).toFloat()
        val fy = sin(view).toFloat()
        val dots = ArrayList<ScanDot>()
        val hints = ArrayList<ScanDot>()
        for (i in 0 until n) {
            if (!guide.placed(i)) continue
            val x = guide.x(i)
            val y = guide.y(i)
            if (x * fx + y * fy > 0.05) continue
            val right = x * fy - y * fx
            val px = 0.5f + right / (2.6f * guide.radius)
            val py = 0.86f - 0.72f * guide.z(i) / guide.height
            when (coverage[i].toInt()) {
                ColorScanSession.CAPTURED -> if (i % 4 == 0) dots.add(ScanDot(px, py, 4f, ColorScanSession.CAPTURED))
                ColorScanSession.WEAK -> dots.add(ScanDot(px, py, 4f, ColorScanSession.WEAK))
                else -> hints.add(ScanDot(px, py, 30f, ColorScanSession.UNSEEN))
            }
        }
        val counts = IntArray(3)
        coverage.forEach { counts[it.toInt()]++ }
        val snap = LiveColorScan.Snapshot(
            identified = counts[1] + counts[2],
            ledCount = n,
            latencyLocked = true,
            speedPxPerSec = 200.0,
            captured = counts[ColorScanSession.CAPTURED],
            weak = counts[ColorScanSession.WEAK],
            unseen = counts[ColorScanSession.UNSEEN],
            coverage = coverage,
            guide = guide,
            viewAzimuth = view
        )
        return ScanUiState(
            previewing = true,
            scanning = true,
            status = "Scanning",
            elapsedSec = 83.0,
            wledLabel = "Tree · 600 LEDs",
            live = snap,
            identifiedDots = dots,
            hintDots = hints
        )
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
