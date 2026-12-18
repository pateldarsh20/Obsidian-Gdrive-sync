package com.obsidian.drivesync.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.obsidian.drivesync.health.HealthRepo
import com.obsidian.drivesync.steps.StepSampler
import com.obsidian.drivesync.steps.StepStore
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

private const val GOAL = 8000L
private const val KM_PER_STEP = 0.0007
private val Green = Color(0xFF2EAD4F)

private enum class Mode(val label: String) { Day("Day"), Week("Week"), Month("Month") }

/** One bar: a day, a week (Mon–Sun) or a calendar month. */
private data class Period(val label: String, val title: String, val start: LocalDate, val end: LocalDate, val steps: Long, val days: Int) {
    val avg get() = if (days > 0) steps / days else 0L
}

private val dm = DateTimeFormatter.ofPattern("dd/MM", Locale.getDefault())
private val dmy = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.getDefault())
private val my = DateTimeFormatter.ofPattern("MM/yyyy", Locale.getDefault())

private fun sum(all: Map<LocalDate, Long>, from: LocalDate, to: LocalDate): Long {
    var t = 0L; var d = from
    while (!d.isAfter(to)) { t += all[d] ?: 0L; d = d.plusDays(1) }
    return t
}

private fun periodOf(mode: Mode, anchor: LocalDate, all: Map<LocalDate, Long>, today: LocalDate): Period = when (mode) {
    Mode.Day -> Period(
        if (anchor == today) "Today" else anchor.dayOfMonth.toString(), anchor.format(dmy), anchor, anchor, all[anchor] ?: 0L, 1)
    Mode.Week -> {
        val s = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)); val e = s.plusDays(6)
        val last = if (e.isAfter(today)) today else e
        Period(if (today in s..e) "This week" else s.format(dm), "${s.format(dmy)} – ${e.format(dmy)}",
            s, last, sum(all, s, last), (ChronoUnit.DAYS.between(s, last) + 1).toInt())
    }
    Mode.Month -> {
        val ym = YearMonth.from(anchor); val s = ym.atDay(1); val e = ym.atEndOfMonth()
        val last = if (e.isAfter(today)) today else e
        Period(if (ym == YearMonth.from(today)) "This month" else ym.monthValue.toString(), ym.format(my),
            s, last, sum(all, s, last), (ChronoUnit.DAYS.between(s, last) + 1).toInt())
    }
}

private fun recent(mode: Mode, all: Map<LocalDate, Long>, today: LocalDate): List<Period> {
    val (n, step) = when (mode) { Mode.Day -> 16 to 1L; Mode.Week -> 6 to 7L; Mode.Month -> 9 to 0L }
    return (n - 1 downTo 0).map {
        val a = if (mode == Mode.Month) today.minusMonths(it.toLong()) else today.minusDays(it * step)
        periodOf(mode, a, all, today)
    }
}

private fun record(mode: Mode, all: Map<LocalDate, Long>, today: LocalDate): Period? {
    if (all.isEmpty()) return null
    val keys = all.keys.map { periodOf(mode, it, all, today).start }.distinct()
    return keys.map { periodOf(mode, it, all, today) }.maxByOrNull { if (mode == Mode.Day) it.steps else it.steps }
}

private fun km(steps: Long) = steps * KM_PER_STEP
private fun distText(steps: Long): String { val k = km(steps); return if (k < 1) "%d m".format((k * 1000).toInt()) else "%.2f km".format(k) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StepsScreen(bottomBar: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    var data by remember { mutableStateOf<Map<LocalDate, Long>?>(null) }
    var hcAvail by remember { mutableStateOf(false) }
    var hcGranted by remember { mutableStateOf(false) }
    val hasSensor = remember { StepSampler.hasSensor(ctx) }
    val granted = remember(tick) { StepSampler.hasPermission(ctx) }

    LaunchedEffect(tick) {
        if (granted) StepSampler.sampleOnce(ctx)
        val merged = StepStore.all(ctx).toMutableMap()
        hcAvail = HealthRepo.available(ctx)
        if (hcAvail) runCatching {
            hcGranted = HealthRepo.hasPermission(ctx)
            if (hcGranted) HealthRepo.lastDays(ctx, 30).forEach { (d, n) -> merged[d] = maxOf(merged[d] ?: 0L, n) }
        }
        data = merged
    }
    val activityPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val hcPerm = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { tick++ }

    Scaffold(topBar = { TopAppBar(title = { Text("Step tracker") }) }, bottomBar = bottomBar) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!hasSensor) { Text("This phone has no step counter sensor."); return@Column }
            if (!granted) {
                Text("Allow “Physical activity” so the app can count your steps with the phone's step sensor.")
                Button(onClick = { activityPerm.launch(Manifest.permission.ACTIVITY_RECOGNITION) }) { Text("Allow step counting") }
                return@Column
            }
            val all = data ?: run { CircularProgressIndicator(); return@Column }
            val today = LocalDate.now()
            var mode by rememberSaveable { mutableStateOf(Mode.Day) }
            val periods = remember(mode, all) { recent(mode, all, today) }
            var sel by remember(mode) { mutableIntStateOf(periods.lastIndex) }
            val cur = periods[sel.coerceIn(0, periods.lastIndex)]

            Column {
                Text("%,d steps".format(cur.steps), style = MaterialTheme.typography.headlineMedium)
                Text(if (sel == periods.lastIndex || mode != Mode.Day) "Goal: %,d steps a day".format(GOAL) else cur.title,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Mode.entries.forEach { m ->
                    val on = m == mode
                    Box(Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(21.dp))
                        .background(if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { mode = m }, contentAlignment = Alignment.Center) {
                        Text(m.label, color = if (on) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }

            Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    BarChart(periods, mode != Mode.Day, sel) { sel = it }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        if (mode == Mode.Day) {
                            Stat("Step count", "%,d Steps".format(cur.steps)); Stat("Distance", distText(cur.steps))
                        } else {
                            Stat("Avg daily steps", "%,d Steps".format(cur.avg)); Stat("Avg daily distance", distText(cur.avg))
                            Stat("Steps", "%,d Steps".format(cur.steps))
                        }
                    }
                }
            }

            record(mode, all, today)?.let { r ->
                Text("Highest single-${mode.label.lowercase()} record", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
                Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(r.title, Modifier.weight(1.2f))
                        Text("%,d steps".format(r.steps), Modifier.weight(1f), textAlign = TextAlign.Center)
                        Text(distText(r.steps), Modifier.weight(1f), textAlign = TextAlign.End)
                    }
                }
            }
            all.keys.minOrNull()?.let {
                Text("Counting since ${it.format(dmy)}. Steps are checked about every 15 minutes and when you open this tab.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (hcAvail && !hcGranted)
                TextButton(onClick = { hcPerm.launch(HealthRepo.PERMISSIONS) }) { Text("Also import earlier days from Health Connect") }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(value, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun BarChart(periods: List<Period>, useAverage: Boolean, selected: Int, onSelect: (Int) -> Unit) {
    val measurer = rememberTextMeasurer()
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val values = periods.map { if (useAverage) it.avg else it.steps }
    val yMax = maxOf(GOAL, ((values.max() + 1999) / 2000) * 2000).toFloat()
    val small = TextStyle(fontSize = 11.sp, color = labelColor)

    Canvas(Modifier.fillMaxWidth().height(165.dp).pointerInput(periods) {
        detectTapGestures { o ->
            val plotW = size.width - 40.dp.toPx()
            val i = (o.x / (plotW / periods.size)).toInt()
            if (i in periods.indices) onSelect(i)
        }
    }) {
        val axisW = 40.dp.toPx(); val labelH = 22.dp.toPx()
        val plotW = size.width - axisW; val plotH = size.height - labelH
        val slot = plotW / periods.size; val barW = slot * 0.5f; val r = CornerRadius(barW / 2)
        val widest = periods.maxOf { measurer.measure(it.label, small).size.width }
        val stride = Math.ceil(((widest + 8.dp.toPx()) / slot).toDouble()).toInt().coerceAtLeast(1)

        for (k in 0..4) {
            val v = yMax * k / 4; val y = plotH - plotH * (v / yMax)
            drawLine(grid, Offset(0f, y), Offset(plotW, y), strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 8f)))
            val t = measurer.measure("%d".format(v.toInt()), small)
            drawText(t, topLeft = Offset(plotW + 8.dp.toPx(), y - t.size.height / 2f))
        }
        periods.forEachIndexed { i, p ->
            val x = i * slot + (slot - barW) / 2
            drawRoundRect(track, Offset(x, 0f), Size(barW, plotH), r)
            val v = values[i].toFloat().coerceAtMost(yMax)
            val h = (plotH * v / yMax).coerceAtLeast(if (v > 0) barW else 0f)
            if (h > 0) drawRoundRect(if (i == selected) Green else Green.copy(alpha = 0.75f), Offset(x, plotH - h), Size(barW, h), r)
            if (i == selected) drawRoundRect(Green, Offset(x, 0f), Size(barW, plotH), r, style = Stroke(1.5.dp.toPx()))
            // Label the latest bar and every `stride`-th bar before it, so labels never overlap.
            if ((periods.lastIndex - i) % stride == 0) {
                val t = measurer.measure(p.label, small)
                val lx = (x + barW / 2 - t.size.width / 2f).coerceIn(0f, size.width - t.size.width)
                drawText(t, topLeft = Offset(lx, plotH + 4.dp.toPx()))
            }
        }
        val cx = (periods.lastIndex) * slot + slot / 2
        drawLine(Green, Offset(cx, 0f), Offset(cx, plotH), strokeWidth = 1.5.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 6f)))
    }
}
