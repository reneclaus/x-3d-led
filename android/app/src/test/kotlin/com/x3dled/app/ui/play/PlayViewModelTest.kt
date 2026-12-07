package com.x3dled.app.ui.play

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.data.TreeProfileStore
import com.x3dled.app.playback.PlaybackController
import com.x3dled.app.wled.WledRepository
import com.x3dled.core.anim.AnimationRegistry
import com.x3dled.core.anim.ColorPalette
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlayViewModelTest {
    @Test
    fun togglesPlaybackSwitchesEffectsAndStreamsToDemoWled() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = WledRepository()
        repo.connectDemo(500).getOrThrow()

        var serviceStarts = 0
        var serviceStops = 0
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> serviceStarts++ },
                stopServiceHook = { _, _ -> serviceStops++ }
            )
        val vm = PlayViewModel(store, repo, controller)

        assertFalse(vm.uiState.value.playback.isPlaying)
        assertNotNull(vm.uiState.value.playback.latestRgb)
        assertEquals(500 * 3, vm.uiState.value.playback.latestRgb!!.size)

        vm.selectAnimation(AnimationRegistry.all[3].id)
        vm.selectPalette(ColorPalette.AURORA.id)
        vm.setBrightness(0.6f)
        vm.setSpeed(1.8f)
        vm.setScale(1.4f)

        vm.togglePlayPause()
        val deadline = System.currentTimeMillis() + 3_000L
        while (
            System.currentTimeMillis() < deadline &&
            (!vm.uiState.value.playback.isPlaying || vm.uiState.value.playback.frameSequence < 2L)
        ) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20L)
        }
        val playing = vm.uiState.value.playback
        assertTrue(playing.isPlaying)
        assertTrue(playing.isStreamingToWled)
        assertTrue(playing.frameSequence >= 2L)
        assertTrue(serviceStarts >= 1)

        vm.stop()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Thread.sleep(30L)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertFalse(vm.uiState.value.playback.isPlaying)
        assertTrue(serviceStops >= 1)
    }
}
