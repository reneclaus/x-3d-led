package com.x3dled.app.ui.trees

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.ui.theme.X3dLedTheme
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedPoint
import com.x3dled.core.model.LedStatus
import org.junit.Assert.assertEquals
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
    fun displaysDemoAndSavedTreesAndSwitchesActiveProfile() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val saved =
            store.saveProfile(
                "Balcony Cedar",
                LedCloud(
                    treeId = "c",
                    ledCount = 2,
                    leds =
                    listOf(
                        LedPoint(0, 0.0, 0.0, 0.0, status = LedStatus.MEASURED),
                        LedPoint(1, 0.1, 0.0, 0.5, status = LedStatus.MEASURED)
                    )
                )
            )
        store.setActive(TreeProfileStore.DEMO_TREE_ID)
        val vm = TreesViewModel(store)

        composeRule.setContent {
            X3dLedTheme {
                TreesScreen(viewModel = vm)
            }
        }

        composeRule.onNodeWithText("Tree Profiles").assertIsDisplayed()
        composeRule.onNodeWithText("Demo Tree (500 LEDs)").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Balcony Cedar").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("tree_activate_${saved.id}").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(saved.id, store.activeProfile.value.id)
    }
}
