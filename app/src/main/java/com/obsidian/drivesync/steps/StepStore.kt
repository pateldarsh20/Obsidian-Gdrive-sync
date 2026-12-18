package com.obsidian.drivesync.steps

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Keeps per-day step totals built from the phone's cumulative step sensor.
 * The sensor counts steps since the last reboot, so we store the last reading and add the difference on each sample.
 */
object StepStore {
    private const val PREFS = "steps"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun record(ctx: Context, sensorValue: Float, nowMs: Long = System.currentTimeMillis()) {
        val p = prefs(ctx)
        val lastT = p.getLong("lastT", -1L)
        val lastV = p.getFloat("lastV", -1f)
        val zone = ZoneId.systemDefault()
        val edit = p.edit().putLong("lastT", nowMs).putFloat("lastV", sensorValue)
        if (!p.contains("since")) edit.putString("since", Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString())
        if (lastT < 0 || lastV < 0f || nowMs <= lastT) { edit.apply(); return }

        // Reboot resets the counter: everything it now reports happened since the reboot.
        val delta = if (sensorValue >= lastV) sensorValue - lastV else sensorValue
        if (delta > 0f) {
            val startDay = Instant.ofEpochMilli(lastT).atZone(zone).toLocalDate()
            val endDay = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            if (startDay == endDay || endDay.toEpochDay() - startDay.toEpochDay() > 60) {
                add(p, edit, endDay, delta)
            } else {
                // Spread steps across midnight in proportion to time.
                val total = (nowMs - lastT).toFloat()
                var day = startDay
                while (!day.isAfter(endDay)) {
                    val s = maxOf(lastT, day.atStartOfDay(zone).toInstant().toEpochMilli())
                    val e = minOf(nowMs, day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                    if (e > s) add(p, edit, day, delta * (e - s) / total)
                    day = day.plusDays(1)
                }
            }
        }
        edit.apply()
    }

    private fun add(p: android.content.SharedPreferences, e: android.content.SharedPreferences.Editor, day: LocalDate, n: Float) {
        val key = "d_$day"
        e.putFloat(key, p.getFloat(key, 0f) + n)
    }

    /** Last [days] days, oldest first, ending today. */
    fun lastDays(ctx: Context, days: Int): List<Pair<LocalDate, Long>> {
        val p = prefs(ctx)
        val today = LocalDate.now()
        return (days - 1 downTo 0).map { today.minusDays(it.toLong()) }
            .map { it to p.getFloat("d_$it", 0f).toLong() }
    }

    /** Every day we have a total for. */
    fun all(ctx: Context): Map<LocalDate, Long> =
        prefs(ctx).all.filterKeys { it.startsWith("d_") }
            .map { (k, v) -> LocalDate.parse(k.removePrefix("d_")) to ((v as? Float) ?: 0f).toLong() }.toMap()

    fun since(ctx: Context): LocalDate? = prefs(ctx).getString("since", null)?.let(LocalDate::parse)
}
