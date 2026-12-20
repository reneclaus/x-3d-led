package com.reneclaus.x3dled.app

import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** On-device smoke test: [MainActivity] launches and the tree profiles are loaded. */
@RunWith(AndroidJUnit4::class)
class AppSmokeInstrumentedTest {
    @Test
    fun mainActivityLaunchesWithTreeProfiles() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                assertTrue("Compose root view should be attached", content.childCount > 0)

                val app = activity.application as X3dLedApplication
                assertTrue(
                    "Active tree should have LEDs",
                    app.container.treeProfileStore.activeProfile.value.cloud.ledCount > 0
                )
            }
        }
    }
}
