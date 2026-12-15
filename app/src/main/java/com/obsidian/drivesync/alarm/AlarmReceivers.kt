package com.obsidian.drivesync.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.obsidian.drivesync.DriveSyncApp
import com.obsidian.drivesync.sync.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Rings when an alarm fires, then schedules tomorrow's occurrence for daily alarms. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != AlarmScheduler.ACTION_FIRE) return
        val key = intent.getStringExtra("key") ?: return
        val pending = goAsync()
        val dao = (ctx.applicationContext as DriveSyncApp).db.alarmDao()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val a = dao.get(key)
                if (a == null || !a.enabled) return@launch // deleted or switched off in the meantime
                Notifications.reminder(ctx, key.hashCode(), a.title)
                when {
                    a.repeats -> {
                        val next = a.copy(nextTrigger = AlarmParser.nextTrigger(a.hour, a.minute, null)!!)
                        dao.upsert(next); AlarmScheduler.set(ctx, next)
                    }
                    a.source == AlarmScheduler.MANUAL -> dao.upsert(a.copy(enabled = false)) // one-time: stays in the list, switched off
                    else -> dao.delete(key)
                }
            } finally { pending.finish() }
        }
    }
}

/** Restores alarms after reboot, app update, or a clock/timezone change. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pending = goAsync()
        val dao = (ctx.applicationContext as DriveSyncApp).db.alarmDao()
        CoroutineScope(Dispatchers.IO).launch {
            try { AlarmScheduler.rescheduleAll(ctx, dao) } finally { pending.finish() }
        }
    }
}
