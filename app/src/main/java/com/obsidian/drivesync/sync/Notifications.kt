package com.obsidian.drivesync.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.obsidian.drivesync.ui.MainActivity

object Notifications {
    private const val PROGRESS = "sync_progress"
    private const val ALERTS = "sync_alerts"
    const val PROGRESS_ID = 1001
    private const val ALERT_ID = 1002

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(PROGRESS, "Sync progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Sync problems", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun progress(ctx: Context, text: String, done: Int = 0, total: Int = 0) =
        NotificationCompat.Builder(ctx, PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Drive Sync")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .build()

    fun problem(ctx: Context, text: String) {
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Drive Sync needs attention")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(ALERT_ID, n)
    }
}
