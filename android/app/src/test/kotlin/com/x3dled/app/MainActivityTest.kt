package com.x3dled.app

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
    fun navigationTabsRenderAndSwitchScreens() {
        composeRule.onNodeWithTag("nav_tab_connect").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_scan").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_tab_play").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_trees").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_lab").assertDoesNotExist()

        composeRule.onNodeWithText("WLED Controller").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_play").performClick()
        composeRule.onNodeWithTag("play_toggle_button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_trees").performClick()
        composeRule.onNodeWithTag("trees_empty").assertIsDisplayed()
        composeRule.onNodeWithTag("trees_scan_first").performClick()
        composeRule.onNodeWithTag("scan_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_trees").assertDoesNotExist()
        composeRule.onNodeWithTag("scan_close").performClick()
        composeRule.onNodeWithTag("nav_tab_trees").assertIsDisplayed()
    }
}
