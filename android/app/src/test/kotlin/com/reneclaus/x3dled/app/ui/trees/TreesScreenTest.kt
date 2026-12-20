package com.reneclaus.x3dled.app.ui.trees

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.colorscan.ScanKeyframes
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun showsCountsScanDateSwitchesTreesAndTogglesStatusOnTree() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        runBlocking { repo.connectFake(500) }
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> }
            )
        val first =
            store.saveProfile(
                "Balcony Cedar",
                LedCloud(
                    treeId = "c",
                    ledCount = 4,
                    leds =
                    listOf(
                        LedPoint(0, 0.0, 0.0, 0.0, status = LedStatus.MEASURED),
                        LedPoint(1, 0.1, 0.0, 0.5, status = LedStatus.MEASURED),
                        LedPoint(2, 0.1, 0.0, 0.7, status = LedStatus.INTERPOLATED),
                        LedPoint(3, 0.1, 0.0, 0.9, status = LedStatus.UNSEEN)
                    )
                )
            )
        val second =
            store.saveProfile(
                "Den Pine",
                LedCloud(
                    treeId = "d",
                    ledCount = 2,
                    leds = List(2) { LedPoint(it, 0.0, 0.0, it * 0.5, status = LedStatus.MEASURED) }
                )
            )
        store.setActive(first.id)
        val vm = TreesViewModel(store, repo, controller)

        composeRule.setContent {
            X3dLedTheme {
                TreesScreen(viewModel = vm)
            }
        }

        // The demo set is not a tree here; the active tree is shown with its missing count and date.
        composeRule.onNodeWithText("Demo Tree (500 LEDs)").assertDoesNotExist()
        composeRule.onNodeWithTag("tree_chip_${first.id}").assertIsDisplayed()
        composeRule.onNodeWithTag("tree_chip_${second.id}").assertIsDisplayed()
        composeRule.onNodeWithText("Not found 1").assertIsDisplayed()
        composeRule.onNodeWithTag("trees_3d").assertIsDisplayed()
        composeRule.onNodeWithTag("tree_scanned_at").assertTextContains("Scanned", substring = true)

        // Another tree: select it from the chips, then make it active from the menu.
        composeRule.onNodeWithTag("tree_chip_${second.id}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Not found 0").assertIsDisplayed()
        assertEquals(first.id, store.activeProfile.value.id)
        composeRule.onNodeWithTag("tree_menu").performClick()
        composeRule.onNodeWithTag("tree_activate_${second.id}").performClick()
        composeRule.waitForIdle()
        assertEquals(second.id, store.activeProfile.value.id)
        composeRule.onNodeWithTag("tree_chip_${first.id}").performClick()
        composeRule.waitForIdle()

        // The page does not scroll: strip, view and buttons all fit.
        composeRule.onNodeWithTag("led_strip_status_bar").assertIsDisplayed()
        // Saved before scans kept their keyframes: no rescan.
        composeRule.onNodeWithTag("trees_rescan_button").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithTag("trees_show_status_button").performClick()
        composeRule.waitForIdle()
        assertTrue(vm.uiState.value.isShowingStatusOnTree)
        composeRule.onNodeWithTag("trees_show_status_button").performClick()
        composeRule.waitForIdle()
        assertFalse(vm.uiState.value.isShowingStatusOnTree)
    }

    @Test
    fun withoutTreesOffersTheFirstScan() {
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
        val vm = TreesViewModel(store, repo, controller)
        var opened = 0
        composeRule.setContent {
            X3dLedTheme {
                TreesScreen(viewModel = vm, onOpenScan = { opened++ })
            }
        }
        composeRule.onNodeWithTag("trees_scan_first").performClick()
        assertEquals(1, opened)
        assertNull(store.rescanTarget.value)
        // The Scan icon in the top bar starts a new tree too; Import sits beside it.
        composeRule.onNodeWithTag("trees_import").assertIsDisplayed()
        composeRule.onNodeWithTag("trees_new_scan").performClick()
        assertEquals(2, opened)
        assertNull(store.rescanTarget.value)
    }

    @Test
    fun rescanButtonSelectsTheTreeAndOpensTheScan() {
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
                TreesScreen(viewModel = vm, onOpenScan = { opened++ })
            }
        }
        composeRule.onNodeWithTag("tree_chip_${saved.id}").assertIsDisplayed()
        composeRule.onNodeWithTag(
            "trees_rescan_button"
        ).assertIsEnabled().performClick()
        assertEquals(1, opened)
        assertEquals(saved.id, store.rescanTarget.value)
    }

    @Test
    fun saveExportWritesTheTreeJsonAndFileNameIsSafe() {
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
        val saved =
            store.saveProfile(
                "Den Pine",
                LedCloud(
                    treeId = "d",
                    ledCount = 2,
                    leds = List(2) { LedPoint(it, 0.0, 0.0, it * 0.5, status = LedStatus.MEASURED) }
                )
            )
        val vm = TreesViewModel(store, repo, controller)
        val out = java.io.ByteArrayOutputStream()

        assertTrue(runBlocking { vm.saveExport(saved.id) { out } })
        assertEquals(store.exportJson(saved.id), out.toString(Charsets.UTF_8.name()))
        assertFalse(runBlocking { vm.saveExport("missing") { java.io.ByteArrayOutputStream() } })
        assertFalse(runBlocking { vm.saveExport(saved.id) { null } })

        assertEquals("Den Pine.json", exportFileName("Den Pine"))
        assertEquals("a_b_c.json", exportFileName("a/b:c"))
        assertEquals("tree.json", exportFileName("  "))
    }

    @Test
    fun importScanAddsTheExportedTreeAsActiveAndRejectsOtherFiles() {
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
        val original =
            store.saveProfile(
                "Den Pine",
                LedCloud(
                    treeId = "d",
                    ledCount = 3,
                    leds =
                    listOf(
                        LedPoint(0, 0.0, 0.0, 0.0, status = LedStatus.MEASURED),
                        LedPoint(1, 0.1, 0.2, 0.5, status = LedStatus.INTERPOLATED),
                        LedPoint(2, 0.0, 0.0, 0.0, status = LedStatus.UNSEEN)
                    )
                )
            )
        val exported = store.exportJson(original.id)!!
        val vm = TreesViewModel(store, repo, controller)

        val imported = runBlocking {
            vm.importScan("Den Pine copy.json") { exported.byteInputStream() }
        }!!
        assertEquals("Den Pine copy", imported.name)
        assertEquals(imported.id, imported.cloud.treeId)
        assertEquals(original.cloud.leds, imported.cloud.leds)
        assertEquals(imported.id, store.activeProfile.value.id)
        assertEquals(2, store.profiles.value.size)
        // No keyframes come with an export: it cannot be rescanned.
        assertFalse(store.hasScanData(imported.id))

        assertEquals(
            "Imported Tree",
            runBlocking {
                vm.importScan(null) { exported.byteInputStream() }
            }!!.name
        )
        assertNull(runBlocking { vm.importScan("x.json") { "not json".byteInputStream() } })
        assertNull(runBlocking { vm.importScan("x.json") { null } })
        assertEquals(3, store.profiles.value.size)

        // Parses, but is not a usable map.
        assertNull(TreeProfileStore.parseImportedCloud("""{"treeId":"t","ledCount":0,"leds":[]}"""))
        assertNull(
            TreeProfileStore.parseImportedCloud(
                """{"treeId":"t","ledCount":2,"leds":[{"index":2,"x":0,"y":0,"z":0}]}"""
            )
        )
        assertNull(
            TreeProfileStore.parseImportedCloud(
                """{"treeId":"t","ledCount":2,"leds":[{"index":1,"x":0,"y":0,"z":0},""" +
                    """{"index":1,"x":0,"y":0,"z":1}]}"""
            )
        )
        assertEquals("Imported Tree", importedTreeName("  .json "))
    }
}
