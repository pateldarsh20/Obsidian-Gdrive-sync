package com.obsidian.drivesync.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.obsidian.drivesync.alarm.AlarmScheduler
import com.obsidian.drivesync.data.ScheduledAlarm
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
fun BottomNav(tab: Int, onTab: (Int) -> Unit) {
    NavigationBar {
        NavigationBarItem(selected = tab == 0, onClick = { onTab(0) }, icon = { Text("⟳") }, label = { Text("Sync") })
        NavigationBarItem(selected = tab == 1, onClick = { onTab(1) }, icon = { Text("⏰") }, label = { Text("Alarms") })
        NavigationBarItem(selected = tab == 2, onClick = { onTab(2) }, icon = { Text("👣") }, label = { Text("Steps") })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlarmsScreen(vm: MainViewModel, bottomBar: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val alarms by vm.alarms.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(msg) { msg?.let { snack.showSnackbar(it); vm.message.value = null } }

    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ScheduledAlarm?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val canExact = remember(tick) { AlarmScheduler.canExact(ctx) }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Alarms") }) },
        bottomBar = bottomBar,
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { creating = true }) { Icon(Icons.Default.Add, contentDescription = "Add alarm") }
        },
    ) { pad ->
        LazyColumn(
            Modifier.padding(pad), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                val next = alarms.filter { it.enabled }.minByOrNull { it.nextTrigger }
                Text(
                    if (next == null) "All alarms are off" else "Next alarm: " +
                        DateUtils.formatDateTime(ctx, next.nextTrigger, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL) +
                        " (" + DateUtils.getRelativeTimeSpanString(next.nextTrigger, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS) + ")",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (!canExact) item {
                Text(
                    "Exact alarms are not allowed, so alarms may be late. Open the Sync tab → Alarms from a note → Allow exact alarms.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                )
            }
            if (alarms.isEmpty()) item {
                Text("No alarms yet. Tap + to add one, or turn on “Create alarms from my note” in the Sync tab.")
            }
            items(alarms, key = { it.alarmKey }) { a ->
                AlarmRow(
                    a,
                    onToggle = { vm.toggleAlarm(a.alarmKey, it) },
                    onClick = {
                        if (a.source == AlarmScheduler.MANUAL) editing = a
                        else vm.showMessage("This alarm comes from your note. Edit the line there, or just switch it off.")
                    },
                )
            }
            item { Spacer(Modifier.height(72.dp)) } // keep the last row clear of the + button
        }
    }

    if (creating) AlarmDialog(
        initial = null,
        onDismiss = { creating = false },
        onSave = { t, h, m, r -> vm.saveAlarm(null, t, h, m, r); creating = false },
    )
    editing?.let { a ->
        AlarmDialog(
            initial = a,
            onDismiss = { editing = null },
            onSave = { t, h, m, r -> vm.saveAlarm(a.alarmKey, t, h, m, r); editing = null },
            onDelete = { vm.deleteAlarm(a.alarmKey); editing = null },
        )
    }
}

@Composable
private fun AlarmRow(a: ScheduledAlarm, onToggle: (Boolean) -> Unit, onClick: () -> Unit) {
    val time = LocalTime.of(a.hour, a.minute).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    val repeat = when {
        a.repeats -> "Every day"
        a.onDate != null -> "Once · ${a.onDate}"
        else -> "Once"
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).alpha(if (a.enabled) 1f else 0.5f)) {
                Text(time, style = MaterialTheme.typography.headlineMedium)
                Text(a.title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    repeat + if (a.source == AlarmScheduler.NOTE) " · from note" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = a.enabled, onCheckedChange = onToggle)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlarmDialog(
    initial: ScheduledAlarm?,
    onDismiss: () -> Unit,
    onSave: (title: String, hour: Int, minute: Int, repeats: Boolean) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val now = remember { LocalTime.now() }
    val state = rememberTimePickerState(
        initialHour = initial?.hour ?: now.hour,
        initialMinute = initial?.minute ?: now.minute,
        is24Hour = DateFormat.is24HourFormat(LocalContext.current),
    )
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var repeats by remember { mutableStateOf(initial?.repeats ?: true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = { onSave(title, state.hour, state.minute, repeats) }) { Text("Save") } },
        dismissButton = {
            Row {
                onDelete?.let { TextButton(onClick = it) { Text("Delete", color = MaterialTheme.colorScheme.error) } }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                TimePicker(state)
                OutlinedTextField(
                    value = title, onValueChange = { title = it }, singleLine = true,
                    label = { Text("Label") }, modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Repeat every day", Modifier.weight(1f))
                    Switch(repeats, { repeats = it })
                }
            }
        },
    )
}
