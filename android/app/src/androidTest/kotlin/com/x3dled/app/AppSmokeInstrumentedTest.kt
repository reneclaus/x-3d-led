package com.x3dled.app

import android.Manifest
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.x3dled.app.scan.ArCoreFramePoseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device instrumented smoke tests verifying [MainActivity], ARCore availability, and live
 * headless EGL frame capture on physical Pixel hardware.
 */
@RunWith(AndroidJUnit4::class)
class AppSmokeInstrumentedTest {
    @Test
    fun mainActivityLaunchesAndArCoreIsAvailableOnDevice() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                assertTrue("Compose root view should be attached", content.childCount > 0)

                val app = activity.application as X3dLedApplication
                assertTrue(
                    "Demo tree (500 LEDs) should always be present",
                    app.container.treeProfileStore.profiles.value.any {
                        it.id == com.x3dled.app.data.TreeProfileStore.DEMO_TREE_ID &&
                            it.cloud.ledCount == 500
                    }
                )
                assertTrue(
                    "Active tree should have LEDs",
                    app.container.treeProfileStore.activeProfile.value.cloud.ledCount > 0
                )

                val arAvailable =
                    runBlocking {
                        ArCoreFramePoseSource(
                            context = activity,
                            scope = CoroutineScope(Dispatchers.Default)
                        ).awaitAvailability()
                    }
                assertTrue("ARCore should be supported on physical device", arAvailable)
            }
        }
    }

    @Test
    fun arCoreFramePoseSourceStreamsRealCameraFrames() = runBlocking {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        instr.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.CAMERA)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val source = ArCoreFramePoseSource(context = ctx, scope = scope)
        try {
            source.start()
            val firstFrame = withTimeout(10_000L) { source.frames.first() }
            assertTrue(
                "Expected width >= 320, got ${firstFrame.image.width}",
                firstFrame.image.width >= 320
            )
            assertTrue(
                "Expected positive fx, got ${firstFrame.intrinsics.fx}",
                firstFrame.intrinsics.fx > 0.0
            )
            assertEquals(
                firstFrame.image.width * firstFrame.image.height,
                firstFrame.image.luma.size
            )
        } finally {
            source.stop()
            scope.cancel()
        }
    }
}
