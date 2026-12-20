package com.reneclaus.x3dled.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class MainActivityTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensOnPlayWithConnectPanelAndTreesPage() {
        // Play is home: no bottom tabs, the top bar has the picker, connection and Trees buttons.
        composeRule.onNodeWithTag("play_toggle_button").assertIsDisplayed()
        composeRule.onNodeWithTag("anim_picker").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_play").assertDoesNotExist()

        // The connection button opens the connection settings as a panel over Play.
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.onNodeWithText("WLED Controller").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_close").performClick()
        composeRule.onNodeWithTag("connect_panel").assertDoesNotExist()

        // Trees opens over Play; its back arrow returns.
        composeRule.onNodeWithTag("trees_button").performClick()
        composeRule.onNodeWithTag("trees_empty").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        composeRule.onNodeWithTag("trees_back").performClick()
        composeRule.onNodeWithTag("play_toggle_button").assertIsDisplayed()

        // The system back button also returns from Trees to Play.
        composeRule.onNodeWithTag("trees_button").performClick()
        composeRule.onNodeWithTag("trees_empty").assertIsDisplayed()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithTag("play_toggle_button").assertIsDisplayed()

        // The scan page opens from Trees and closes back to it.
        composeRule.onNodeWithTag("trees_button").performClick()
        composeRule.onNodeWithTag("trees_scan_first").performClick()
        composeRule.onNodeWithTag("scan_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("scan_close").performClick()
        composeRule.onNodeWithTag("trees_empty").assertIsDisplayed()
    }
}
