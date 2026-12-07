package com.x3dled.app.ui.scan

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.model.LedStatus
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ScanViewModelTest {
    @Test
    fun demoScanReconstructsRecordsOptionallyAndSavesProfile() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo = WledRepository()
        val store = TreeProfileStore(ctx)
        val vm =
            ScanViewModel(
                appContext = ctx,
                wledRepository = repo,
                treeProfileStore = store,
                demoFrameIntervalMs = 0L
            )

        vm.setRecordRawSession(true)
        vm.startDemoScan()

        val deadline = System.currentTimeMillis() + 20_000L
        while (vm.uiState.value.result == null &&
            vm.uiState.value.errorMessage == null &&
            System.currentTimeMillis() < deadline
        ) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(25L)
        }

        val state = vm.uiState.value
        assertNotNull(
            "Expected reconstruction result (error=${state.errorMessage}, isRecon=${state.isReconstructing}, frames=${state.diagnostics.frameCount}, status=${state.diagnostics.statusMessage})",
            state.result
        )
        val recon = state.result!!
        assertEquals(64, recon.cloud.ledCount)
        assertTrue(
            "Expected high measured recovery, got ${recon.stats.measuredCount}",
            recon.stats.measuredCount >= 55
        )
        assertNotNull(state.lastRecordedPath)
        assertTrue(File(state.lastRecordedPath!!, "session.json").exists())

        val saved = vm.saveReconstructedProfile("Synthetic Test Tree")
        assertNotNull(saved)
        assertEquals(saved!!.id, store.activeProfile.value.id)
    }

    @Test
    fun rescanWorkflowMergesIntoExistingProfileAndReducesInterpolatedCount() {
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val repo = WledRepository()
            val store = TreeProfileStore(ctx)
            val vm =
                ScanViewModel(
                    appContext = ctx,
                    wledRepository = repo,
                    treeProfileStore = store,
                    demoFrameIntervalMs = 0L
                )

            // 1. Capture baseline synthetic scan.
            vm.startDemoScan()
            val d1 = System.currentTimeMillis() + 20_000L
            while (vm.uiState.value.result == null &&
                vm.uiState.value.errorMessage == null &&
                System.currentTimeMillis() < d1
            ) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(25L)
            }
            val fullCloud = vm.uiState.value.result!!.cloud

            // Create a partial saved profile by marking 12 interior measured LEDs as INTERPOLATED.
            var demoted = 0
            val partialLeds =
                fullCloud.leds.map { pt ->
                    if (pt.index in 15..35 &&
                        pt.status == LedStatus.MEASURED &&
                        demoted < 12
                    ) {
                        demoted++
                        pt.copy(status = LedStatus.INTERPOLATED, observationCount = 0)
                    } else {
                        pt
                    }
                }
            val partialCloud = fullCloud.copy(leds = partialLeds)
            val savedPartial = store.saveProfile("Partial Pine", partialCloud)
            val baseMeasured = savedPartial.cloud.measuredCount
            val baseInterpolated = savedPartial.cloud.interpolatedCount
            assertEquals(12, demoted)

            // 2. Request rescan merge and run second scan.
            store.requestMergeForProfile(savedPartial.id)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            vm.startDemoScan()
            val d2 = System.currentTimeMillis() + 20_000L
            while (vm.uiState.value.mergeResult == null &&
                vm.uiState.value.mergeError == null &&
                vm.uiState.value.errorMessage == null &&
                System.currentTimeMillis() < d2
            ) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                Thread.sleep(25L)
            }

            val mergeResult = vm.uiState.value.mergeResult
            assertNotNull(
                "Expected mergeResult (mergeErr=${vm.uiState.value.mergeError}, " +
                    "err=${vm.uiState.value.errorMessage})",
                mergeResult
            )
            assertTrue(mergeResult!!.newlyMeasuredCount > 0)
            assertTrue(mergeResult.mergedCloud.measuredCount > baseMeasured)
            assertTrue(mergeResult.mergedCloud.interpolatedCount < baseInterpolated)

            val updated = vm.applyMergeToExistingProfile()
            assertNotNull(updated)
            assertTrue(updated!!.cloud.measuredCount > baseMeasured)
            assertTrue(updated.cloud.interpolatedCount < baseInterpolated)
        }
    }
}
