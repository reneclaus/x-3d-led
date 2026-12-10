package com.x3dled.app.scan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.x3dled.app.MainActivity

/**
 * Foreground service held while a scan's 3D solve runs (DECISIONS.md 6.32). Without it, switching
 * to another app during the solve moves the process to the background, where Android runs it on
 * the slow cores and soon freezes it: a solve of about 12 s took 226 s on 2026-12-10. The service
 * only shows a notification and holds a partial wake lock; the solve itself runs in
 * [ScanController].
 *
 * Stopping goes through [ACTION_STOP] rather than `stopService`, so that the stop is handled
 * after the start command (which calls `startForeground`) even when the solve is very short.
 */
class ScanSolveService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        startForeground(NOTIFICATION_ID, notification())
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "x3dled:scanSolve")
                ?.apply { acquire(MAX_HOLD_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Scan solve", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while a tree scan's 3D map is being computed."
            }
        )
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("x-3d-led")
            .setContentText("Computing the tree's 3D map…")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "x3dled_scan_solve"
        private const val NOTIFICATION_ID = 4049
        private const val ACTION_START = "com.x3dled.app.scan.SOLVE_START"
        private const val ACTION_STOP = "com.x3dled.app.scan.SOLVE_STOP"
        private const val MAX_HOLD_MS = 15 * 60 * 1000L

        /** Call while the app is in the foreground (right after the user stops a scan). */
        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ScanSolveService::class.java).setAction(ACTION_START)
                )
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, ScanSolveService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
