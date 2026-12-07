package com.x3dled.app.ui.scan

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.wled.WledRepository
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
}
