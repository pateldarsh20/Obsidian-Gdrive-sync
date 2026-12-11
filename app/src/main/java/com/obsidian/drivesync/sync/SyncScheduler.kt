package com.obsidian.drivesync.sync

import android.content.Context
import androidx.work.*
import com.obsidian.drivesync.data.Settings
import java.util.concurrent.TimeUnit

object SyncScheduler {
    const val PERIODIC = "periodic_sync"
    const val MANUAL = "manual_sync"

    fun applyPeriodic(ctx: Context, s: Settings) {
        val wm = WorkManager.getInstance(ctx)
        if (!s.autoSync || !s.ready) { wm.cancelUniqueWork(PERIODIC); return }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (s.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()
        val req = PeriodicWorkRequestBuilder<SyncWorker>(s.intervalMinutes.coerceAtLeast(15), TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** User tapped "Sync now": runs immediately on any network, as an expedited job. */
    fun syncNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP, req)
    }

    fun cancelAll(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork(PERIODIC); wm.cancelUniqueWork(MANUAL)
    }
}
