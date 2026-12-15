package com.obsidian.drivesync.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.obsidian.drivesync.DriveSyncApp
import com.obsidian.drivesync.alarm.AlarmScheduler
import com.obsidian.drivesync.alarm.AlarmSync
import com.obsidian.drivesync.data.Settings
import com.obsidian.drivesync.drive.AuthRequiredException
import com.obsidian.drivesync.drive.DriveClient
import com.obsidian.drivesync.sync.SyncScheduler
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class Crumb(val id: String, val name: String)
data class PickerState(val stack: List<Crumb>, val items: List<Crumb>, val loading: Boolean, val error: String?)
data class SyncUi(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val label: String = "")

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val a = app as DriveSyncApp
    private val wm = WorkManager.getInstance(app)
    private val drive = DriveClient(a.auth.tokenProvider)

    val settings = a.settings.flow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())
    val message = MutableStateFlow<String?>(null)
    val picker = MutableStateFlow<PickerState?>(null)
    val alarms = a.db.alarmDao().observe().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val sync: StateFlow<SyncUi> = combine(
        wm.getWorkInfosForUniqueWorkFlow(SyncScheduler.MANUAL),
        wm.getWorkInfosForUniqueWorkFlow(SyncScheduler.PERIODIC),
    ) { manual, periodic ->
        val w = (manual + periodic).firstOrNull { it.state == WorkInfo.State.RUNNING }
        if (w == null) SyncUi() else SyncUi(
            true,
            w.progress.getInt("done", 0), w.progress.getInt("total", 0),
            w.progress.getString("label").orEmpty(),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncUi())

    init {
        // Keep the periodic job in step with whichever settings affect it.
        viewModelScope.launch {
            settings.map { listOf(it.autoSync, it.ready, it.intervalMinutes, it.wifiOnly) }
                .distinctUntilChanged()
                .collect { SyncScheduler.applyPeriodic(a, settings.value) }
        }
    }

    // ---- Account ----
    suspend fun authorize() = a.auth.authorize()

    fun onAuthorized(r: AuthorizationResult) = viewModelScope.launch {
        a.settings.setSignedIn(true, r.toGoogleSignInAccount()?.email ?: settings.value.email)
    }

    fun disconnect() = viewModelScope.launch {
        SyncScheduler.cancelAll(a)
        a.settings.setSignedIn(false, null)
        a.settings.setAuto(false)
    }

    fun showMessage(m: String) { message.value = m }

    // ---- Folders ----
    fun setDeviceFolder(uri: Uri) = viewModelScope.launch {
        a.db.dao().clear() // new target => forget what we thought was mirrored, so nothing is deleted by mistake
        a.settings.setTreeUri(uri.toString())
    }

    private fun setDriveFolder(c: Crumb) = viewModelScope.launch {
        if (c.id != settings.value.driveFolderId) a.db.dao().clear()
        a.settings.setDriveFolder(c.id, c.name)
    }

    // ---- Options ----
    fun setAuto(v: Boolean) = viewModelScope.launch { a.settings.setAuto(v) }
    fun setInterval(v: Long) = viewModelScope.launch { a.settings.setInterval(v) }
    fun setWifiOnly(v: Boolean) = viewModelScope.launch { a.settings.setWifiOnly(v) }
    fun setDeleteRemoved(v: Boolean) = viewModelScope.launch { a.settings.setDeleteRemoved(v) }
    fun syncNow() = SyncScheduler.syncNow(a)

    // ---- Alarms from note ----
    fun setAlarmsEnabled(v: Boolean) = viewModelScope.launch {
        a.settings.setAlarmsEnabled(v)
        if (v) refreshAlarms() else AlarmScheduler.removeNoteAlarms(a, a.db.alarmDao())
    }

    fun setAlarmNote(name: String) = viewModelScope.launch {
        a.settings.setAlarmNote(name)
        if (settings.value.alarmsEnabled) refreshAlarms()
    }

    fun toggleAlarm(key: String, on: Boolean) = viewModelScope.launch {
        if (!AlarmScheduler.setEnabled(a, a.db.alarmDao(), key, on)) message.value = "That alarm's date has already passed."
    }

    fun saveAlarm(key: String?, title: String, hour: Int, minute: Int, repeats: Boolean) = viewModelScope.launch {
        AlarmScheduler.saveManual(a, a.db.alarmDao(), key, title, hour, minute, repeats)
    }

    fun deleteAlarm(key: String) = viewModelScope.launch { AlarmScheduler.delete(a, a.db.alarmDao(), key) }

    /** Re-reads the already-downloaded note; no network needed. */
    fun refreshAlarms() = viewModelScope.launch {
        val n = AlarmSync.refresh(a, a, settings.value.alarmNote)
        message.value = when (n) {
            null -> "Note “${settings.value.alarmNote}” not found in the synced folder yet. Run a sync first."
            0 -> "Found the note, but no lines with a time (e.g. “Call mom at 7:30 pm”)."
            else -> "Found $n reminder line(s)."
        }
    }

    // ---- Drive folder picker ----
    private var pickerJob: Job? = null
    private val topLevel = listOf(Crumb("root", "My Drive"), Crumb(SHARED, "Shared with me"))

    fun openPicker() { picker.value = PickerState(emptyList(), topLevel, false, null) }
    fun closePicker() { pickerJob?.cancel(); picker.value = null }
    fun enter(c: Crumb) { load((picker.value?.stack ?: emptyList()) + c) }

    fun up() {
        val st = picker.value ?: return
        when (st.stack.size) {
            0 -> closePicker()
            1 -> { pickerJob?.cancel(); picker.value = PickerState(emptyList(), topLevel, false, null) }
            else -> load(st.stack.dropLast(1))
        }
    }

    fun selectCurrent() {
        val cur = picker.value?.stack?.lastOrNull() ?: return
        if (cur.id == SHARED) return
        setDriveFolder(cur); closePicker()
    }

    private fun load(stack: List<Crumb>) {
        pickerJob?.cancel()
        picker.value = PickerState(stack, emptyList(), true, null)
        pickerJob = viewModelScope.launch {
            picker.value = try {
                val cur = stack.last()
                val files = if (cur.id == SHARED) drive.listSharedFolders() else drive.listFolders(cur.id)
                PickerState(stack, files.map { Crumb(it.id, it.name) }, false, null)
            } catch (e: AuthRequiredException) {
                PickerState(stack, emptyList(), false, e.message)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                PickerState(stack, emptyList(), false, e.message ?: "Could not load folders")
            }
        }
    }

    companion object { const val SHARED = "__shared__" }
}
