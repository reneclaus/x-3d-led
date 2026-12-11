package com.x3dled.app.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.x3dled.app.MainActivity
import com.x3dled.app.X3dLedApplication

/**
 * Foreground service (`foregroundServiceType="specialUse"`) keeping 3D LED animations streaming over
 * Wi-Fi UDP DDP even when the user switches apps or locks the screen.
 */
class AnimationPlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as? X3dLedApplication)?.container?.playbackController
        when (intent?.action) {
            ACTION_STOP -> {
                controller?.stop(notifyService = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                controller?.pause(notifyService = false)
                startForeground(NOTIFICATION_ID, buildNotification(isPlaying = false))
            }
            else -> {
                if (controller != null && !controller.state.value.isPlaying) {
                    controller.play(notifyService = false)
                }
                startForeground(NOTIFICATION_ID, buildNotification(isPlaying = true))
                // Play needs a connected controller; without one there is nothing to keep alive.
                if (controller != null && !controller.state.value.isPlaying) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val controller = (application as? X3dLedApplication)?.container?.playbackController
        controller?.releaseWledSync()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "3D LED Animation Streaming",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps live 3D animations streaming to WLED over Wi-Fi."
                }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isPlaying: Boolean): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        val actionIntent = if (isPlaying) pauseIntent(this) else startIntent(this)
        val toggleIntent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    this,
                    1,
                    actionIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            } else {
                PendingIntent.getService(
                    this,
                    1,
                    actionIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
        val stopPendingIntent =
            PendingIntent.getService(
                this,
                2,
                stopIntent(this),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("x-3d-led Playback")
            .setContentText(
                if (isPlaying) "Streaming 3D LED animation over WLED" else "Animation paused"
            )
            .setOngoing(isPlaying)
            .setContentIntent(openIntent)
            .addAction(
                if (isPlaying) {
                    android.R.drawable.ic_media_pause
                } else {
                    android.R.drawable.ic_media_play
                },
                if (isPlaying) "Pause" else "Play",
                toggleIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopPendingIntent
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID: String = "x3dled_playback"
        const val NOTIFICATION_ID: Int = 4048
        const val ACTION_START: String = "com.x3dled.app.playback.ACTION_START"
        const val ACTION_PAUSE: String = "com.x3dled.app.playback.ACTION_PAUSE"
        const val ACTION_STOP: String = "com.x3dled.app.playback.ACTION_STOP"

        fun startIntent(context: Context): Intent =
            Intent(context, AnimationPlaybackService::class.java).setAction(ACTION_START)

        fun pauseIntent(context: Context): Intent =
            Intent(context, AnimationPlaybackService::class.java).setAction(ACTION_PAUSE)

        fun stopIntent(context: Context): Intent =
            Intent(context, AnimationPlaybackService::class.java).setAction(ACTION_STOP)
    }
}
