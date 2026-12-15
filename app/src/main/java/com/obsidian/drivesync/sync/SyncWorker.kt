package com.obsidian.drivesync.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.obsidian.drivesync.DriveSyncApp
import com.obsidian.drivesync.alarm.AlarmSync
import com.obsidian.drivesync.drive.AuthRequiredException
import com.obsidian.drivesync.drive.DriveClient
import com.obsidian.drivesync.drive.DriveException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.io.IOException

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo() = info(Notifications.progress(applicationContext, "Starting sync…"))

    private fun info(n: android.app.Notification) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ForegroundInfo(Notifications.PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(Notifications.PROGRESS_ID, n)

    override suspend fun doWork(): Result {
        val app = applicationContext as DriveSyncApp
        val s = app.settings.flow.first()
        if (!s.ready) return Result.failure()

        // Android 12+ refuses foreground services started from the background; periodic runs just proceed without it.
        runCatching { setForeground(getForegroundInfo()) }

        try {
            val root = DocumentFile.fromTreeUri(applicationContext, Uri.parse(s.treeUri))
                ?.takeIf { it.exists() && it.canWrite() }
                ?: throw LocalFolderException("The device folder is missing or no longer writable. Choose it again.")

            val engine = SyncEngine(applicationContext, DriveClient(app.auth.tokenProvider), app.db.dao(), root)
            var lastNotif = 0L
            val summary = engine.run(s.driveFolderId!!, s.deleteRemoved) { p ->
                setProgress(workDataOf("done" to p.done, "total" to p.total, "label" to p.label))
                val now = System.currentTimeMillis()
                if (now - lastNotif > 1000) {
                    lastNotif = now
                    runCatching {
                        setForeground(info(Notifications.progress(applicationContext, p.label.ifBlank { "Syncing…" }, p.done, p.total)))
                    }
                }
            }
            app.settings.saveResult(System.currentTimeMillis(), summary.text(), summary.errors)
            if (s.alarmsEnabled) runCatching { AlarmSync.refresh(applicationContext, app, s.alarmNote) }
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthRequiredException) {
            fail(app, e.message!!); return Result.failure()
        } catch (e: LocalFolderException) {
            fail(app, e.message!!); return Result.failure()
        } catch (e: DriveException) {
            // 4xx other than rate limits are not going to fix themselves.
            return if (e.code in 400..499 && e.code != 408 && e.code != 429) {
                fail(app, e.message ?: "Drive error ${e.code}"); Result.failure()
            } else retryOrFail(app, e)
        } catch (e: IOException) {
            return retryOrFail(app, e)
        }
    }

    private suspend fun retryOrFail(app: DriveSyncApp, e: Exception): Result =
        if (runAttemptCount < 4) Result.retry()
        else { app.settings.saveResult(System.currentTimeMillis(), "Failed: ${e.message}", emptyList()); Result.failure() }

    private suspend fun fail(app: DriveSyncApp, msg: String) {
        app.settings.saveResult(System.currentTimeMillis(), "Failed: $msg", emptyList())
        Notifications.problem(applicationContext, msg)
    }
}
