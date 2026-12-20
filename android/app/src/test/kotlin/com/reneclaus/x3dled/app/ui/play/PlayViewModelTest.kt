package com.reneclaus.x3dled.app.ui.play

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.data.TreeProfileStore
import com.reneclaus.x3dled.app.playback.PlaybackController
import com.reneclaus.x3dled.app.wled.WledRepository
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledRepository
import com.reneclaus.x3dled.core.anim.AnimationRegistry
import com.reneclaus.x3dled.core.anim.ColorPalette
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
        val repo = fakeWledRepository()
        repo.connectFake(500).getOrThrow()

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
        assertEquals(store.activeProfile.value.cloud.ledCount * 3, vm.uiState.value.playback.latestRgb!!.size)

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

    @Test
    fun eachAnimationKeepsItsOwnSettingsAcrossRestarts() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        fun newController() =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> },
                stopServiceHook = { _, _ -> }
            )
        val controller = newController()
        val vm = PlayViewModel(store, repo, controller)
        val (a, b) = AnimationRegistry.all[0].id to AnimationRegistry.all[1].id

        vm.selectAnimation(a)
        vm.setSpeed(2.5f)
        vm.selectPalette(ColorPalette.FIRE.id)
        vm.selectAnimation(b)
        assertEquals(1.0f, controller.state.value.params.speed, 0f)
        vm.setSpeed(0.5f)
        vm.selectAnimation(a)
        assertEquals(2.5f, controller.state.value.params.speed, 0f)
        assertEquals(ColorPalette.FIRE.id, controller.state.value.params.paletteId)
        assertEquals(0.5f, controller.state.value.paramsFor(b).speed, 0f)

        // Saved shortly after the last change; a new controller (app restart) reads them back.
        val deadline = System.currentTimeMillis() + 3_000L
        var restored = newController().state.value
        while (System.currentTimeMillis() < deadline && restored.paramsFor(a).speed != 2.5f) {
            Thread.sleep(50L)
            restored = newController().state.value
        }
        assertEquals(2.5f, restored.paramsFor(a).speed, 0f)
        assertEquals(0.5f, restored.paramsFor(b).speed, 0f)
    }

    @Test
    fun playNeedsAConnectedTree() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TreeProfileStore(ctx)
        val repo = fakeWledRepository()
        var serviceStarts = 0
        val controller =
            PlaybackController(
                appContext = ctx,
                treeProfileStore = store,
                wledRepository = repo,
                startServiceHook = { _, _ -> serviceStarts++ },
                stopServiceHook = { _, _ -> }
            )
        val vm = PlayViewModel(store, repo, controller)
        assertFalse(vm.uiState.value.canPlay)
        vm.togglePlayStop()
        assertFalse(vm.uiState.value.playback.isPlaying)
        assertEquals(0, serviceStarts)
    }
}
