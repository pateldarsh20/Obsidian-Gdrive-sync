package com.obsidian.drivesync.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.store by preferencesDataStore("settings")

data class Settings(
    val signedIn: Boolean = false,
    val email: String? = null,
    val driveFolderId: String? = null,
    val driveFolderName: String? = null,
    val treeUri: String? = null,
    val autoSync: Boolean = false,
    val intervalMinutes: Long = 360,
    val wifiOnly: Boolean = true,
    val deleteRemoved: Boolean = true,
    val lastSyncTime: Long = 0,
    val lastSummary: String? = null,
    val lastErrors: List<String> = emptyList(),
    val alarmsEnabled: Boolean = false,
    val alarmNote: String = "Alarms.md",
) {
    val ready get() = signedIn && driveFolderId != null && treeUri != null
}

class SettingsRepo(private val ctx: Context) {
    private object K {
        val signedIn = booleanPreferencesKey("signedIn")
        val email = stringPreferencesKey("email")
        val folderId = stringPreferencesKey("driveFolderId")
        val folderName = stringPreferencesKey("driveFolderName")
        val treeUri = stringPreferencesKey("treeUri")
        val auto = booleanPreferencesKey("autoSync")
        val interval = longPreferencesKey("interval")
        val wifi = booleanPreferencesKey("wifiOnly")
        val delete = booleanPreferencesKey("deleteRemoved")
        val lastTime = longPreferencesKey("lastSyncTime")
        val lastSummary = stringPreferencesKey("lastSummary")
        val lastErrors = stringPreferencesKey("lastErrors")
        val alarmsEnabled = booleanPreferencesKey("alarmsEnabled")
        val alarmNote = stringPreferencesKey("alarmNote")
    }

    val flow: Flow<Settings> = ctx.store.data.map { p ->
        Settings(
            signedIn = p[K.signedIn] ?: false,
            email = p[K.email],
            driveFolderId = p[K.folderId],
            driveFolderName = p[K.folderName],
            treeUri = p[K.treeUri],
            autoSync = p[K.auto] ?: false,
            intervalMinutes = p[K.interval] ?: 360,
            wifiOnly = p[K.wifi] ?: true,
            deleteRemoved = p[K.delete] ?: true,
            lastSyncTime = p[K.lastTime] ?: 0,
            lastSummary = p[K.lastSummary],
            lastErrors = p[K.lastErrors]?.split('\n')?.filter { it.isNotBlank() } ?: emptyList(),
            alarmsEnabled = p[K.alarmsEnabled] ?: false,
            alarmNote = p[K.alarmNote] ?: "Alarms.md",
        )
    }

    suspend fun setSignedIn(signedIn: Boolean, email: String?) = ctx.store.edit {
        it[K.signedIn] = signedIn
        if (email != null) it[K.email] = email else it.remove(K.email)
    }

    suspend fun setDriveFolder(id: String, name: String) = ctx.store.edit {
        it[K.folderId] = id; it[K.folderName] = name
    }

    suspend fun setTreeUri(uri: String) = ctx.store.edit { it[K.treeUri] = uri }
    suspend fun setAuto(v: Boolean) = ctx.store.edit { it[K.auto] = v }
    suspend fun setInterval(v: Long) = ctx.store.edit { it[K.interval] = v }
    suspend fun setWifiOnly(v: Boolean) = ctx.store.edit { it[K.wifi] = v }
    suspend fun setDeleteRemoved(v: Boolean) = ctx.store.edit { it[K.delete] = v }
    suspend fun setAlarmsEnabled(v: Boolean) = ctx.store.edit { it[K.alarmsEnabled] = v }
    suspend fun setAlarmNote(v: String) = ctx.store.edit { it[K.alarmNote] = v.trim() }

    suspend fun saveResult(time: Long, summary: String, errors: List<String>) = ctx.store.edit {
        it[K.lastTime] = time; it[K.lastSummary] = summary
        it[K.lastErrors] = errors.take(20).joinToString("\n")
    }
}
