package com.obsidian.drivesync.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings as AndroidSettings
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.obsidian.drivesync.alarm.AlarmScheduler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.launch

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun AppRoot(vm: MainViewModel) {
    val picker by vm.picker.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val nav: @Composable () -> Unit = { BottomNav(tab) { tab = it } }
    when {
        picker != null -> FolderPicker(vm, picker!!)
        tab == 0 -> MainScreen(vm, nav)
        tab == 1 -> AlarmsScreen(vm, nav)
        else -> StepsScreen(nav)
    }
}

private val intervals = listOf(15L to "15 minutes", 30L to "30 minutes", 60L to "1 hour", 180L to "3 hours",
    360L to "6 hours", 720L to "12 hours", 1440L to "Daily")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel, bottomBar: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by vm.settings.collectAsStateWithLifecycle()
    val sync by vm.sync.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(msg) { msg?.let { snack.showSnackbar(it); vm.message.value = null } }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        runCatching { Identity.getAuthorizationClient(ctx).getAuthorizationResultFromIntent(res.data) }
            .onSuccess { vm.onAuthorized(it); vm.showMessage(accessMessage(it.grantedScopes)) }
            .onFailure { vm.showMessage("Sign-in cancelled or failed") }
    }
    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            vm.setDeviceFolder(uri)
        }
    }

    fun connect() = scope.launch {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        try {
            val r = vm.authorize()
            if (r.hasResolution()) consent.launch(IntentSenderRequest.Builder(r.pendingIntent!!.intentSender).build())
            else { vm.onAuthorized(r); vm.showMessage(accessMessage(r.grantedScopes)) }
        } catch (e: ApiException) {
            vm.showMessage(
                if (e.statusCode == 10) "OAuth client misconfigured (package name / SHA-1). See README."
                else "Sign-in failed (code ${e.statusCode})"
            )
        } catch (e: Exception) {
            vm.showMessage("Sign-in failed: ${e.message}")
        }
    }

    var confirmDisconnect by remember { mutableStateOf(false) }
    if (confirmDisconnect) AlertDialog(
        onDismissRequest = { confirmDisconnect = false },
        title = { Text("Disconnect Google account?") },
        text = { Text("Syncing stops until you connect again. Your files are not deleted.") },
        confirmButton = { TextButton(onClick = { confirmDisconnect = false; vm.disconnect() }) { Text("Disconnect") } },
        dismissButton = { TextButton(onClick = { confirmDisconnect = false }) { Text("Cancel") } },
    )

    Scaffold(
        topBar = { TopAppBar(title = { Text("Drive Sync") }) },
        bottomBar = bottomBar,
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionCard("Google account") {
                if (s.signedIn) {
                    Text(s.email ?: "Connected")
                    Button(onClick = { connect() }) { Text("Reconnect / grant write access") }
                    TextButton(onClick = { confirmDisconnect = true }) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                } else {
                    Text("Connect to sync your Drive folder both ways. The app asks for read and write access to Drive.")
                    Button(onClick = { connect() }) { Text("Connect Google account") }
                }
            }

            SectionCard("Drive folder") {
                Text(s.driveFolderName ?: "Not selected")
                OutlinedButton(onClick = vm::openPicker, enabled = s.signedIn) { Text("Choose Drive folder") }
            }

            SectionCard("Device folder") {
                Text(s.treeUri?.let(::prettyTree) ?: "Not selected", maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedButton(onClick = { pickTree.launch(null) }) { Text("Choose device folder") }
                Text("Tip: pick or create a dedicated sub-folder; Android blocks the storage root and Download itself.",
                    style = MaterialTheme.typography.bodySmall)
            }

            SectionCard("Options") {
                ToggleRow("Sync automatically", s.autoSync, vm::setAuto, enabled = s.ready)
                if (s.autoSync) IntervalPicker(s.intervalMinutes, vm::setInterval)
                ToggleRow("Wi-Fi / unmetered only", s.wifiOnly, vm::setWifiOnly)
                ToggleRow("Sync deletions (deleted files go to trash for 30 days)", s.deleteRemoved, vm::setDeleteRemoved)
            }

            AlarmsCard(vm, s.alarmsEnabled, s.alarmNote)

            SectionCard("Status") {
                if (sync.running) {
                    Text(if (sync.total > 0) "Syncing ${sync.done} / ${sync.total}  ${sync.label}" else sync.label.ifBlank { "Syncing…" },
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (sync.total > 0) LinearProgressIndicator(progress = { sync.done / sync.total.toFloat() }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text(
                        if (s.lastSyncTime == 0L) "Never synced"
                        else "Last sync " + DateUtils.getRelativeTimeSpanString(s.lastSyncTime) + "\n" + (s.lastSummary ?: ""))
                    s.lastErrors.take(5).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    if (s.lastErrors.size > 5) Text("…and ${s.lastErrors.size - 5} more", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = vm::syncNow, enabled = s.ready && !sync.running) { Text("Sync now") }
                if (!s.ready) Text(
                    when {
                        !s.signedIn -> "Sync is off: connect your Google account (top of this screen)."
                        s.driveFolderId == null -> "Choose a Drive folder first."
                        else -> "Choose a device folder first."
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

private fun accessMessage(granted: List<String>) =
    if (granted.any { it.endsWith("/auth/drive") }) "Connected – Drive read & write access is on"
    else "Connected, but write access was NOT granted. Tap Reconnect and allow full Drive access."

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange, enabled = enabled)
    }
}

@Composable
private fun IntervalPicker(current: Long, onPick: (Long) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Every", Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(intervals.firstOrNull { it.first == current }?.second ?: "$current min") }
            DropdownMenu(open, { open = false }) {
                intervals.forEach { (m, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { onPick(m); open = false }) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderPicker(vm: MainViewModel, st: PickerState) {
    BackHandler { vm.up() }
    val canSelect = st.stack.isNotEmpty() && st.stack.last().id != MainViewModel.SHARED
    Scaffold(
        topBar = { TopAppBar(title = { Text(st.stack.lastOrNull()?.name ?: "Choose a Drive folder", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { TextButton(onClick = vm::up) { Text("Back") } }) },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Button(onClick = vm::selectCurrent, enabled = canSelect, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(if (canSelect) "Select “${st.stack.last().name}”" else "Open a folder to select it")
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when {
                st.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                st.error != null -> Text(st.error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                st.items.isEmpty() -> Text("No sub-folders here", Modifier.padding(16.dp))
                else -> LazyColumn {
                    items(st.items, key = { it.id }) { c ->
                        ListItem(headlineContent = { Text(c.name) }, modifier = Modifier.clickable { vm.enter(c) })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

private fun prettyTree(uri: String): String = runCatching {
    DocumentsContract.getTreeDocumentId(Uri.parse(uri)).replace("primary:", "Internal storage/")
}.getOrDefault(uri)


@Composable
private fun AlarmsCard(vm: MainViewModel, enabled: Boolean, note: String) {
    val ctx = LocalContext.current
    val alarms by vm.alarms.collectAsStateWithLifecycle()
    var name by remember(note) { mutableStateOf(note) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val canExact = remember(tick) { AlarmScheduler.canExact(ctx) }

    SectionCard("Alarms from a note") {
        ToggleRow("Create alarms from my note", enabled, vm::setAlarmsEnabled)
        if (enabled) {
            OutlinedTextField(
                value = name, onValueChange = { name = it }, singleLine = true,
                label = { Text("Note file name") }, modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.setAlarmNote(name) }, enabled = name.isNotBlank()) { Text("Save & scan") }
                OutlinedButton(onClick = vm::refreshAlarms) { Text("Rescan") }
            }
            Text(
                "Write lines like “Call mom at 7:30 pm”. No date = every day; add 2026-12-20 for a one-time alarm. " +
                    "Tick a task (- [x]) to stop it. The note is read after every sync.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!canExact) {
                Text("Android needs “Alarms & reminders” permission for on-time alarms.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Button(onClick = {
                    if (Build.VERSION.SDK_INT >= 31) ctx.startActivity(
                        Intent(AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
                }) { Text("Allow exact alarms") }
            }
            Text("${alarms.count { it.source == AlarmScheduler.NOTE }} alarm(s) from this note — manage them in the Alarms tab.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
