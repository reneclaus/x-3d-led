package com.reneclaus.x3dled.app.ui.scan

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.scan.RescanTarget
import com.reneclaus.x3dled.app.scan.ScanResult
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme
import com.reneclaus.x3dled.core.model.LedChange
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedPoint
import com.reneclaus.x3dled.core.model.LedStatus
import com.reneclaus.x3dled.core.model.ScanComparison
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h800dp")
class ScanResultPageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun cloud(vararg statuses: LedStatus) =
        LedCloud(
            treeId = "t",
            ledCount = statuses.size,
            leds = statuses.mapIndexed { i, s -> LedPoint(i, 0.0, 0.0, i * 0.2, status = s) }
        )

    @Test
    fun rescanResultOffersUpdateOrSaveAsNewAndLegendCountsChanges() {
        val before = cloud(LedStatus.MEASURED, LedStatus.UNSEEN, LedStatus.UNSEEN)
        val now = cloud(LedStatus.MEASURED, LedStatus.MEASURED, LedStatus.INTERPOLATED)
        val result =
            ScanResult(
                cloud = now,
                summary = "ok",
                identified = 2,
                ledCount = 3,
                notPlaced = listOf(2),
                treeHeightM = 1.2,
                rescan = RescanTarget("t1", "Porch Fir", 3, 1, 1, 2, before),
                comparison = ScanComparison.compare(before, now)
            )
        assertEquals(1, result.comparison!!.count(LedChange.NEW))
        var updated = 0
        var updatedHeight: Double? = -1.0
        var saved: String? = null
        var savedHeight: Double? = -1.0
        composeRule.setContent {
            X3dLedTheme {
                ScanResultPage(
                    result = result,
                    onSave = { n, h ->
                        saved = n
                        savedHeight = h
                    },
                    onUpdate = {
                        updated++
                        updatedHeight = it
                    },
                    onDiscard = {}
                )
            }
        }
        composeRule.onNodeWithTag("scan_result_headline").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_result_3d").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_result_legend").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_update").performClick()
        assertEquals(1, updated)
        // Left as estimated: no height, the map keeps its size.
        assertNull(updatedHeight)
        composeRule.onNodeWithTag("scan_tree_height").performTextReplacement("1,45")
        composeRule.onNodeWithTag("scan_save").performClick()
        assertEquals("Porch Fir (rescan)", saved)
        assertEquals(1.45, savedHeight!!, 1e-9)
    }

    @Test
    fun firstScanResultOffersSaveAndDiscardAsksToConfirm() {
        val now = cloud(LedStatus.MEASURED, LedStatus.UNSEEN)
        var discarded = 0
        composeRule.setContent {
            X3dLedTheme {
                ScanResultPage(
                    result = ScanResult(now, "ok", 1, 2, listOf(1), null, comparison = ScanComparison.compare(null, now)),
                    onSave = { _, _ -> },
                    onUpdate = {},
                    onDiscard = { discarded++ }
                )
            }
        }
        composeRule.onNodeWithTag("scan_save").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_discard").performClick()
        assertEquals(0, discarded)
        composeRule.onNodeWithTag("scan_discard_confirm").performClick()
        assertEquals(1, discarded)
    }

    @Test
    fun aHeightOutOfRangeCannotBeSaved() {
        val now = cloud(LedStatus.MEASURED, LedStatus.MEASURED)
        composeRule.setContent {
            X3dLedTheme {
                ScanResultPage(
                    result = ScanResult(now, "ok", 2, 2, emptyList(), 0.2, comparison = ScanComparison.compare(null, now)),
                    onSave = { _, _ -> },
                    onUpdate = {},
                    onDiscard = {}
                )
            }
        }
        composeRule.onNodeWithTag("scan_tree_height").assertTextContains("0.20")
        composeRule.onNodeWithTag("scan_save").assertIsEnabled()
        composeRule.onNodeWithTag("scan_tree_height").performTextReplacement("60")
        composeRule.onNodeWithTag("scan_save").assertIsNotEnabled()
        composeRule.onNodeWithTag("scan_tree_height").performTextReplacement("")
        composeRule.onNodeWithTag("scan_save").assertIsEnabled()
    }

    @Test
    fun typedHeightsParseInMeters() {
        assertEquals(1.8, parseHeightM(" 1.8 ")!!, 0.0)
        assertEquals(2.25, parseHeightM("2,25")!!, 0.0)
        assertNull(parseHeightM("tall"))
        assertNull(parseHeightM("0.05"))
        assertNull(parseHeightM("51"))
    }

    @Test
    fun missingLedsArePurpleAsTheSavedTreeShowsThem() {
        assertEquals(com.reneclaus.x3dled.app.ui.components.LedStatusColors.Estimated, LedChangeColors.of(LedChange.MISSING))
    }

    @Test
    fun alreadyFoundLedsAreDarkerOnARescanThanOnAFirstScan() {
        assertEquals(com.reneclaus.x3dled.app.ui.components.LedStatusColors.Measured, LedChangeColors.of(LedChange.KEPT))
        assertEquals(LedChangeColors.KeptOnRescan, LedChangeColors.of(LedChange.KEPT, rescan = true))
        assertEquals(LedChangeColors.New, LedChangeColors.of(LedChange.NEW, rescan = true))
    }
}
