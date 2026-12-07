package com.x3dled.app.playback

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.x3dled.app.X3dLedApplication
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        val controller = app.container.playbackController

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

        serviceController.destroy()
    }
}
