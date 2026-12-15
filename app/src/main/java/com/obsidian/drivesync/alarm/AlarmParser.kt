package com.obsidian.drivesync.alarm

import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * One reminder found in the note. [date] == null means "every day at this time".
 */
data class ParsedAlarm(val key: String, val title: String, val hour: Int, val minute: Int, val date: LocalDate?)

/**
 * Understands lines such as
 *   - Take medicine at 8:30 pm
 *   * [ ] "Call mom" at 7pm
 *   Standup 09:15            (24-hour clock also works)
 *   Dentist at 4:00 PM 2026-12-20   (with a date => fires once)
 * Checked tasks (`- [x]`) and lines without a time are ignored.
 */
object AlarmParser {
    private val DATE = Regex("""\b(\d{4})-(\d{2})-(\d{2})\b""")
    private val TIME12 = Regex("""\b(\d{1,2})(?::(\d{2}))?\s*([ap])\.?m\b\.?""", RegexOption.IGNORE_CASE)
    private val TIME24 = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")
    private val BULLET = Regex("""^\s*(?:[-*+]|\d+[.)])?\s*(?:\[([ xX])]\s*)?""")
    private val LEAD = Regex("""^(?:at|@|on|-|:|,|–)\s+""", RegexOption.IGNORE_CASE)
    private val TRAIL = Regex("""\s+(?:at|@|on|-|:|,|–)$""", RegexOption.IGNORE_CASE)

    fun parse(text: String): List<ParsedAlarm> {
        val out = LinkedHashMap<String, ParsedAlarm>()
        var inFence = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("```") || line.startsWith("~~~")) { inFence = !inFence; continue }
            if (inFence || line.isEmpty() || line.startsWith("#") || line == "---") continue
            parseLine(raw)?.let { out.putIfAbsent(it.key, it) }
        }
        return out.values.toList()
    }

    private fun parseLine(line: String): ParsedAlarm? {
        val b = BULLET.find(line)
        if (b != null && b.groupValues[1].equals("x", ignoreCase = true)) return null
        var rest = line.substring(b?.value?.length ?: 0)

        var date: LocalDate? = null
        DATE.find(rest)?.let { m ->
            date = runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }
                .getOrNull() ?: return null
            rest = rest.removeRange(m.range)
        }

        val hour: Int
        val minute: Int
        val t12 = TIME12.find(rest)
        if (t12 != null) {
            val h = t12.groupValues[1].toInt()
            minute = t12.groupValues[2].ifEmpty { "0" }.toInt()
            if (h !in 1..12 || minute !in 0..59) return null
            hour = h % 12 + if (t12.groupValues[3].equals("p", true)) 12 else 0
            rest = rest.removeRange(t12.range)
        } else {
            val t24 = TIME24.find(rest) ?: return null
            hour = t24.groupValues[1].toInt()
            minute = t24.groupValues[2].toInt()
            rest = rest.removeRange(t24.range)
        }

        var title = rest.replace("**", "").replace("__", "").replace(Regex("[\"“”]"), "")
            .replace(Regex("\\s+"), " ").trim()
        var prev: String
        do { prev = title; title = title.replace(LEAD, "").replace(TRAIL, "").trim() } while (title != prev)
        if (title.isEmpty()) title = "Reminder"

        return ParsedAlarm(keyOf(title, hour, minute, date), title, hour, minute, date)
    }

    private fun keyOf(title: String, h: Int, m: Int, d: LocalDate?): String =
        MessageDigest.getInstance("SHA-1").digest("${title.lowercase()}|$h:$m|$d".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)

    /** Next time this alarm should ring, or null if it is a dated alarm that is already in the past. */
    fun nextTrigger(hour: Int, minute: Int, date: LocalDate?, now: ZonedDateTime = ZonedDateTime.now()): Long? {
        val zone: ZoneId = now.zone
        if (date != null) {
            val t = date.atTime(hour, minute).atZone(zone)
            return if (t.isAfter(now)) t.toInstant().toEpochMilli() else null
        }
        var day = now.toLocalDate()
        var t = day.atTime(hour, minute).atZone(zone)
        if (!t.isAfter(now)) { day = day.plusDays(1); t = day.atTime(hour, minute).atZone(zone) }
        return t.toInstant().toEpochMilli()
    }
}
