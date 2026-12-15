package com.obsidian.drivesync.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.obsidian.drivesync.data.AlarmDao
import com.obsidian.drivesync.data.ScheduledAlarm
import com.obsidian.drivesync.ui.MainActivity
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.UUID

object AlarmScheduler {
    const val ACTION_FIRE = "com.obsidian.drivesync.ALARM_FIRE"
    const val NOTE = "note"
    const val MANUAL = "manual"

    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun pending(ctx: Context, a: ScheduledAlarm): PendingIntent {
        val i = Intent(ctx, AlarmReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("drivesync://alarm/${a.alarmKey}"))
            .putExtra("key", a.alarmKey)
        return PendingIntent.getBroadcast(ctx, a.requestCode, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Registers the alarm with Android (only call for enabled alarms). */
    fun set(ctx: Context, a: ScheduledAlarm) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pending(ctx, a)
        if (canExact(ctx)) {
            // setAlarmClock: exact, survives Doze, shows the alarm icon in the status bar.
            val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            am.setAlarmClock(AlarmManager.AlarmClockInfo(a.nextTrigger, show), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, a.nextTrigger, pi) // inexact until the user grants permission
        }
    }

    fun cancel(ctx: Context, a: ScheduledAlarm) {
        ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, a))
    }

    private fun apply(ctx: Context, a: ScheduledAlarm) = if (a.enabled) set(ctx, a) else cancel(ctx, a)

    /** Make the note-derived alarms match what the note says now. Switch state of existing alarms is kept. */
    suspend fun reconcile(ctx: Context, dao: AlarmDao, parsed: List<ParsedAlarm>) {
        val now = ZonedDateTime.now()
        val existing = dao.all().filter { it.source == NOTE }.associateBy { it.alarmKey }
        val wanted = parsed.mapNotNull { p ->
            val t = AlarmParser.nextTrigger(p.hour, p.minute, p.date, now) ?: return@mapNotNull null
            ScheduledAlarm(
                p.key, p.title, p.hour, p.minute, p.date?.toString(), p.key.hashCode(), t,
                enabled = existing[p.key]?.enabled ?: true, source = NOTE, repeats = p.date == null,
            )
        }
        val keep = wanted.mapTo(HashSet()) { it.alarmKey }
        existing.values.filter { it.alarmKey !in keep }.forEach { cancel(ctx, it); dao.delete(it.alarmKey) }
        wanted.forEach { dao.upsert(it); apply(ctx, it) }
    }

    suspend fun removeNoteAlarms(ctx: Context, dao: AlarmDao) {
        dao.all().filter { it.source == NOTE }.forEach { cancel(ctx, it); dao.delete(it.alarmKey) }
    }

    /** After reboot / time change: AlarmManager forgets everything, so re-register from the database. */
    suspend fun rescheduleAll(ctx: Context, dao: AlarmDao) {
        val now = ZonedDateTime.now()
        for (a in dao.all()) {
            if (!a.enabled) { cancel(ctx, a); continue }
            val next = AlarmParser.nextTrigger(a.hour, a.minute, a.onDate?.let(LocalDate::parse), now)
            when {
                a.repeats -> next!!.let { val u = a.copy(nextTrigger = it); dao.upsert(u); set(ctx, u) }
                a.onDate != null -> if (next == null) { dao.delete(a.alarmKey) } else { val u = a.copy(nextTrigger = next); dao.upsert(u); set(ctx, u) }
                // one-time manual alarm: still in the future -> keep; otherwise it was missed while off -> switch off
                a.nextTrigger > System.currentTimeMillis() -> set(ctx, a)
                else -> dao.upsert(a.copy(enabled = false))
            }
        }
    }

    /** @return false if the alarm can't be switched on (its one-time date has passed). */
    suspend fun setEnabled(ctx: Context, dao: AlarmDao, key: String, on: Boolean): Boolean {
        val a = dao.get(key) ?: return false
        if (!on) { cancel(ctx, a); dao.upsert(a.copy(enabled = false)); return true }
        val t = AlarmParser.nextTrigger(a.hour, a.minute, a.onDate?.let(LocalDate::parse)) ?: return false
        val u = a.copy(enabled = true, nextTrigger = t)
        dao.upsert(u); set(ctx, u)
        return true
    }

    suspend fun saveManual(ctx: Context, dao: AlarmDao, key: String?, title: String, hour: Int, minute: Int, repeats: Boolean) {
        val k = key ?: "m-${UUID.randomUUID()}"
        key?.let { dao.get(it) }?.let { cancel(ctx, it) }
        val a = ScheduledAlarm(
            k, title.trim().ifEmpty { "Alarm" }, hour, minute, null, k.hashCode(),
            AlarmParser.nextTrigger(hour, minute, null)!!, enabled = true, source = MANUAL, repeats = repeats,
        )
        dao.upsert(a); set(ctx, a)
    }

    suspend fun delete(ctx: Context, dao: AlarmDao, key: String) {
        dao.get(key)?.let { cancel(ctx, it) }
        dao.delete(key)
    }
}
