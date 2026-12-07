package com.x3dled.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device instrumented smoke test verifying [MainActivity] launches and switches across
 * all four bottom navigation tabs (`Connect`, `Scan`, `Play`, `Trees`).
 */
@RunWith(AndroidJUnit4::class)
class AppSmokeInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivityDisplaysFourNavigationTabsAndSwitches() {
        composeRule.onNodeWithTag("nav_tab_connect").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_scan").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("nav_tab_play").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("nav_tab_trees").assertIsDisplayed().performClick()
    }
}
