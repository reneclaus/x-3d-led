package com.x3dled.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
        composeRule.onNodeWithText("Connect").assertIsDisplayed()
        composeRule.onNodeWithText("Scan").assertIsDisplayed()
        composeRule.onNodeWithText("Play").assertIsDisplayed()
        composeRule.onNodeWithText("Trees").assertIsDisplayed()

        composeRule.onNodeWithText("Connect Screen").assertIsDisplayed()

        composeRule.onNodeWithText("Scan").performClick()
        composeRule.onNodeWithText("Scan Screen").assertIsDisplayed()

        composeRule.onNodeWithText("Play").performClick()
        composeRule.onNodeWithText("Play Screen").assertIsDisplayed()

        composeRule.onNodeWithText("Trees").performClick()
        composeRule.onNodeWithText("Trees Screen").assertIsDisplayed()
    }
}
