package com.obsidian.drivesync.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmParserTest {
    private fun one(line: String) = AlarmParser.parse(line).single()

    @Test fun pmWithMinutes() { val a = one("Call mom at 7:30 pm"); assertEquals(19, a.hour); assertEquals(30, a.minute); assertEquals("Call mom", a.title); assertNull(a.date) }
    @Test fun amNoMinutes() { val a = one("- Wake up at 6am"); assertEquals(6, a.hour); assertEquals(0, a.minute); assertEquals("Wake up", a.title) }
    @Test fun noonAndMidnight() { assertEquals(12, one("Lunch 12:00 PM").hour); assertEquals(0, one("Sleep 12:00 AM").hour) }
    @Test fun quotedTaskStyle() { val a = one("- [ ] \"DO X\" at 4:05 PM"); assertEquals("DO X", a.title); assertEquals(16, a.hour); assertEquals(5, a.minute) }
    @Test fun twentyFourHour() { val a = one("Standup 09:15"); assertEquals(9, a.hour); assertEquals(15, a.minute) }
    @Test fun dated() { assertEquals(LocalDate.of(2026, 12, 20), one("Dentist at 4:00 PM 2026-12-20").date) }
    @Test fun doneIsSkipped() { assertTrue(AlarmParser.parse("- [x] Call mom at 7:30 pm").isEmpty()) }
    @Test fun noTimeIgnored() { assertTrue(AlarmParser.parse("# Alarms\nBuy milk\nremember 3 apples").isEmpty()) }
    @Test fun invalidHourIgnored() { assertTrue(AlarmParser.parse("Something at 13 pm").isEmpty()) }
    @Test fun codeFenceIgnored() { assertTrue(AlarmParser.parse("```\nCall mom at 7pm\n```").isEmpty()) }
    @Test fun duplicatesCollapse() { assertEquals(1, AlarmParser.parse("Gym at 6pm\n- Gym at 6 pm").size) }
    @Test fun emptyTitleFallback() { assertEquals("Reminder", one("7:30 pm").title) }

    private val zone = ZoneId.of("UTC")
    @Test fun dailyLaterToday() {
        val now = ZonedDateTime.of(2026, 12, 13, 10, 0, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 12, 13, 19, 30, 0, 0, zone).toInstant().toEpochMilli(), AlarmParser.nextTrigger(19, 30, null, now))
    }
    @Test fun dailyAlreadyPassedGoesTomorrow() {
        val now = ZonedDateTime.of(2026, 12, 13, 20, 0, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 12, 14, 19, 30, 0, 0, zone).toInstant().toEpochMilli(), AlarmParser.nextTrigger(19, 30, null, now))
    }
    @Test fun datedInPastIsNull() {
        assertNull(AlarmParser.nextTrigger(9, 0, LocalDate.of(2026, 12, 1), ZonedDateTime.of(2026, 12, 13, 10, 0, 0, 0, zone)))
    }
}
