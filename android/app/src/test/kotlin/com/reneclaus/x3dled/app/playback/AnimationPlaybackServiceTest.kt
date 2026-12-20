package com.reneclaus.x3dled.app.playback

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reneclaus.x3dled.app.X3dLedApplication
import com.reneclaus.x3dled.app.wled.connectFake
import com.reneclaus.x3dled.app.wled.fakeWledContainer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AnimationPlaybackServiceTest {
    @Test
    fun foregroundServicePostsNotificationHandlesPauseAndStopIntents() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val app = ctx.applicationContext as X3dLedApplication
        app.container = fakeWledContainer(ctx)
        val controller = app.container.playbackController
        runBlocking { app.container.wledRepository.connectFake(500).getOrThrow() }

        val serviceController = Robolectric.buildService(AnimationPlaybackService::class.java)
        val service = serviceController.create().get()

        service.onStartCommand(AnimationPlaybackService.startIntent(ctx), 0, 1)
        val notifMgr = ctx.getSystemService(NotificationManager::class.java)
        val shadowService = shadowOf(service)
        assertNotNull(shadowService.lastForegroundNotification)
        assertNotNull(notifMgr.getNotificationChannel(AnimationPlaybackService.CHANNEL_ID))
        assertTrue(controller.state.value.isPlaying)

        service.onStartCommand(AnimationPlaybackService.pauseIntent(ctx), 0, 2)
        assertFalse(controller.state.value.isPlaying)

        service.onStartCommand(AnimationPlaybackService.stopIntent(ctx), 0, 3)
        assertFalse(controller.state.value.isPlaying)
        assertTrue(shadowService.isStoppedBySelf)

        runBlocking { app.container.wledRepository.disconnect() }
        serviceController.destroy()
    }

    @Test
    fun startingWithoutAConnectedTreeDoesNotKeepTheServiceAlive() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val app = ctx.applicationContext as X3dLedApplication
        val controller = app.container.playbackController

        val serviceController = Robolectric.buildService(AnimationPlaybackService::class.java)
        val service = serviceController.create().get()
        service.onStartCommand(AnimationPlaybackService.startIntent(ctx), 0, 1)
        assertFalse(controller.state.value.isPlaying)
        assertTrue(shadowOf(service).isStoppedBySelf)
        serviceController.destroy()
    }

    @Test
    fun connectedPlayPauseStopDoesNotReenterServiceInInfiniteLoop() {
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val app = ctx.applicationContext as X3dLedApplication
            app.container = fakeWledContainer(ctx)
            val controller = app.container.playbackController
            val wledRepo = app.container.wledRepository

            wledRepo.connectFake(500).getOrThrow()
            val shadowApp = shadowOf(app)
            shadowApp.clearStartedServices()

            val serviceController = Robolectric.buildService(AnimationPlaybackService::class.java)
            val service = serviceController.create().get()

            // Play queues exactly one ACTION_START; delivering it must not enqueue more intents.
            controller.play()
            assertTrue(controller.state.value.isPlaying)
            val startIntent = shadowApp.nextStartedService
            assertNotNull(startIntent)
            assertEquals(AnimationPlaybackService.ACTION_START, startIntent.action)
            assertNull(shadowApp.nextStartedService)

            service.onStartCommand(startIntent, 0, 1)
            assertNull(shadowApp.nextStartedService)
            assertTrue(controller.state.value.isPlaying)

            // Pause queues exactly one ACTION_PAUSE; delivering it must not trigger an infinite loop.
            controller.pause()
            assertFalse(controller.state.value.isPlaying)
            val pauseIntent = shadowApp.nextStartedService
            assertNotNull(pauseIntent)
            assertEquals(AnimationPlaybackService.ACTION_PAUSE, pauseIntent.action)
            assertNull(shadowApp.nextStartedService)

            service.onStartCommand(pauseIntent, 0, 2)
            assertNull(shadowApp.nextStartedService)
            assertFalse(controller.state.value.isPlaying)

            // Playing again after Pause works cleanly.
            controller.play()
            assertTrue(controller.state.value.isPlaying)
            val restartIntent = shadowApp.nextStartedService
            assertNotNull(restartIntent)
            assertEquals(AnimationPlaybackService.ACTION_START, restartIntent.action)
            service.onStartCommand(restartIntent, 0, 3)
            assertNull(shadowApp.nextStartedService)
            assertTrue(controller.state.value.isPlaying)

            controller.stop()
            assertFalse(controller.state.value.isPlaying)
            service.onStartCommand(AnimationPlaybackService.stopIntent(ctx), 0, 4)
            assertFalse(controller.state.value.isPlaying)
            wledRepo.disconnect()
            serviceController.destroy()
        }
    }
}
