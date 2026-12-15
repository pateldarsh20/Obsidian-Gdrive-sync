package com.obsidian.drivesync.alarm

import android.content.Context
import android.net.Uri
import com.obsidian.drivesync.DriveSyncApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AlarmSync {
    /**
     * Reads the alarm note from the already-synced local copy and re-applies it.
     * @return number of alarms found, or null if the note isn't in the synced folder (alarms are left untouched).
     */
    suspend fun refresh(ctx: Context, app: DriveSyncApp, noteName: String): Int? {
        val want = noteName.trim().lowercase()
        if (want.isEmpty()) return null
        val file = app.db.dao().all()
            .filter { f ->
                val n = f.relPath.substringAfterLast('/').lowercase()
                n == want || n == "$want.md"
            }
            .minByOrNull { it.relPath.length } ?: return null
        val text = withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.openInputStream(Uri.parse(file.localUri))?.bufferedReader()?.use { it.readText() } }
                .getOrNull()
        } ?: return null
        val parsed = AlarmParser.parse(text)
        AlarmScheduler.reconcile(ctx, app.db.alarmDao(), parsed)
        return parsed.size
    }
}
