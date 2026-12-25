package com.bydmate.app.data.reminders

import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RecurrenceEvaluator` (P10-T1): the RRULE forms written for repeating time reminders, the
 * weekday mask of car and place reminders, and next-occurrence arithmetic across daylight-saving
 * transitions (a daily 07:30 stays 07:30 local), short months and leap years.
 *
 * Logic verified: `rruleFor`, `parse`, `nextOccurrence`, `nextFor`, weekday mask helpers.
 */
class RecurrenceEvaluatorTest {

    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")

    private fun at(year: Int, month: Int, day: Int, hour: Int = 7, minute: Int = 30): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `rruleFor writes the app forms and null for once and every_time`() {
        val monday = at(2026, 12, 21)
        assertNull(RecurrenceEvaluator.rruleFor(ReminderRepeat.ONCE, 0, monday, zone))
        assertNull(RecurrenceEvaluator.rruleFor(ReminderRepeat.EVERY_TIME, 0, monday, zone))
        assertEquals(
            "FREQ=DAILY",
            RecurrenceEvaluator.rruleFor(ReminderRepeat.DAILY, 0, monday, zone),
        )
        assertEquals(
            "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
            RecurrenceEvaluator.rruleFor(ReminderRepeat.WEEKDAYS, 0, monday, zone),
        )
        assertEquals(
            "FREQ=MONTHLY;BYMONTHDAY=21",
            RecurrenceEvaluator.rruleFor(ReminderRepeat.MONTHLY, 0, monday, zone),
        )
        assertEquals(
            "FREQ=YEARLY",
            RecurrenceEvaluator.rruleFor(ReminderRepeat.YEARLY, 0, monday, zone),
        )
    }

    @Test
    fun `weekly rrule always includes the start weekday`() {
        // Mask holds only Wednesday, but the series starts on Monday: Monday must be in BYDAY.
        val wednesdayOnly = RecurrenceEvaluator.weekdayBit(DayOfWeek.WEDNESDAY)
        val rule = RecurrenceEvaluator.rruleFor(
            ReminderRepeat.WEEKLY, wednesdayOnly, at(2026, 12, 21), zone,
        )
        assertEquals("FREQ=WEEKLY;BYDAY=MO,WE", rule)
    }

    @Test
    fun `parse reads the written forms and rejects absent or unsupported rules`() {
        val parsed = RecurrenceEvaluator.parse("FREQ=WEEKLY;BYDAY=MO,WE")
        assertEquals(RecurrenceEvaluator.Frequency.WEEKLY, parsed?.frequency)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), parsed?.byDay)
        assertEquals(15, RecurrenceEvaluator.parse("FREQ=MONTHLY;BYMONTHDAY=15")?.byMonthDay)
        assertNull(RecurrenceEvaluator.parse(null))
        assertNull(RecurrenceEvaluator.parse("   "))
        assertNull(RecurrenceEvaluator.parse("FREQ=HOURLY"))
        assertNull(RecurrenceEvaluator.parse("BYDAY=MO"))
        assertNull(RecurrenceEvaluator.parse("garbage"))
        // An out-of-range month day is dropped, not kept.
        assertNull(RecurrenceEvaluator.parse("FREQ=MONTHLY;BYMONTHDAY=32")?.byMonthDay)
    }

    // D8: phone calendars add WKST. It only matters when several weekdays are grouped into
    // skipped weeks, and the car's weeks start on Monday.
    @Test
    fun `parse accepts WKST unless it would change the occurrences`() {
        for (rule in listOf(
            "FREQ=WEEKLY;BYDAY=MO;WKST=SU",
            "FREQ=WEEKLY;WKST=MO;INTERVAL=2;BYDAY=MO,SU",
            "FREQ=WEEKLY;WKST=SU;INTERVAL=2;BYDAY=TU",
            "FREQ=DAILY;WKST=SU",
        )) {
            assertTrue(rule, RecurrenceEvaluator.parse(rule) != null)
        }
        assertNull(RecurrenceEvaluator.parse("FREQ=WEEKLY;WKST=SU;INTERVAL=2;BYDAY=MO,SU"))
        assertNull(RecurrenceEvaluator.parse("FREQ=WEEKLY;BYDAY=MO;WKST=XX"))
    }

    // L7: a month or year without the series day is not an occurrence and does not use up COUNT.
    @Test
    fun `COUNT on day 31 and on 29 February counts only real occurrences`() {
        fun series(start: Long, rule: String): List<Long> =
            generateSequence(start) { RecurrenceEvaluator.nextOccurrence(start, rule, it, zone) }
                .take(10)
                .toList()

        assertEquals(
            listOf(at(2026, 1, 31), at(2026, 3, 31), at(2026, 5, 31)),
            series(at(2026, 1, 31), "FREQ=MONTHLY;BYMONTHDAY=31;COUNT=3"),
        )
        assertEquals(
            listOf(at(2028, 2, 29), at(2032, 2, 29), at(2036, 2, 29)),
            series(at(2028, 2, 29), "FREQ=YEARLY;COUNT=3"),
        )
    }

    @Test
    fun `parse rejects BYDAY and BYMONTHDAY on frequencies that cannot honour them`() {
        // REM-12: a rule the car cannot evaluate faithfully must parse to null so the engine
        // relies on the phone's occurrences instead of simplifying the series (a daily rule
        // with BYDAY would otherwise fire on weekends too).
        assertNull(RecurrenceEvaluator.parse("FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR"))
        assertNull(RecurrenceEvaluator.parse("FREQ=MONTHLY;BYDAY=FR"))
        assertNull(RecurrenceEvaluator.parse("FREQ=WEEKLY;BYMONTHDAY=15"))
        assertNull(RecurrenceEvaluator.parse("FREQ=YEARLY;BYDAY=MO"))
        assertNull(RecurrenceEvaluator.parse("FREQ=YEARLY;BYMONTHDAY=15"))
        assertNull(RecurrenceEvaluator.parse("FREQ=DAILY;BYMONTHDAY=15"))

        // The supported combinations and bare frequencies still parse.
        assertEquals(
            RecurrenceEvaluator.Frequency.WEEKLY,
            RecurrenceEvaluator.parse("FREQ=WEEKLY;BYDAY=MO")?.frequency,
        )
        assertEquals(
            RecurrenceEvaluator.Frequency.MONTHLY,
            RecurrenceEvaluator.parse("FREQ=MONTHLY;BYMONTHDAY=15")?.frequency,
        )
        assertEquals(
            RecurrenceEvaluator.Frequency.DAILY,
            RecurrenceEvaluator.parse("FREQ=DAILY")?.frequency,
        )
        assertEquals(
            RecurrenceEvaluator.Frequency.YEARLY,
            RecurrenceEvaluator.parse("FREQ=YEARLY")?.frequency,
        )
    }

    @Test
    fun `daily next occurrence is strictly after the bound`() {
        val base = at(2026, 12, 21, 7, 30)
        val rule = "FREQ=DAILY"
        assertEquals(
            at(2026, 12, 22, 7, 30),
            RecurrenceEvaluator.nextOccurrence(base, rule, base, zone),
        )
        assertEquals(
            at(2026, 12, 21, 7, 30),
            RecurrenceEvaluator.nextOccurrence(base, rule, base - 1, zone),
        )
    }

    @Test
    fun `weekdays series skips the weekend`() {
        // Friday 2026-12-25 07:30 -> next is Monday 2026-12-28.
        val friday = at(2026, 12, 25, 7, 30)
        val next = RecurrenceEvaluator.nextOccurrence(
            friday, "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", friday, zone,
        )
        assertEquals(at(2026, 12, 28, 7, 30), next)
    }

    @Test
    fun `monthly series anchored on the 31st skips short months`() {
        val base = at(2027, 1, 31, 9, 0)
        val next = RecurrenceEvaluator.nextOccurrence(
            base, "FREQ=MONTHLY;BYMONTHDAY=31", base, zone,
        )
        assertEquals(at(2027, 3, 31, 9, 0), next)
    }

    @Test
    fun `yearly leap-day series occurs only in leap years`() {
        val base = at(2028, 2, 29, 8, 0)
        val next = RecurrenceEvaluator.nextOccurrence(base, "FREQ=YEARLY", base, zone)
        assertEquals(at(2032, 2, 29, 8, 0), next)
    }

    @Test
    fun `daily occurrence keeps wall-clock time across the spring DST jump`() {
        // Europe/Amsterdam springs forward on 2027-03-28: 07:30 local stays 07:30 local,
        // so the instant gap from the previous day is 23 hours, not 24.
        val saturday = at(2027, 3, 27, 7, 30)
        val next = RecurrenceEvaluator.nextOccurrence(saturday, "FREQ=DAILY", saturday, zone)
        assertEquals(at(2027, 3, 28, 7, 30), next)
        assertEquals(23 * 3_600_000L, next!! - saturday)
    }

    @Test
    fun `daily occurrence keeps wall-clock time across the autumn DST overlap`() {
        // Europe/Amsterdam falls back on 2027-10-31: 07:30 local stays 07:30 local (25 h gap).
        val saturday = at(2027, 10, 30, 7, 30)
        val next = RecurrenceEvaluator.nextOccurrence(saturday, "FREQ=DAILY", saturday, zone)
        assertEquals(at(2027, 10, 31, 7, 30), next)
        assertEquals(25 * 3_600_000L, next!! - saturday)
    }

    @Test
    fun `nextFor a single reminder returns its time only while it is still ahead`() {
        val atMs = at(2026, 12, 21, 17, 0)
        assertEquals(atMs, RecurrenceEvaluator.nextFor(atMs, null, atMs - 1, zone))
        assertNull(RecurrenceEvaluator.nextFor(atMs, null, atMs, zone))
        assertEquals(
            at(2026, 12, 22, 17, 0),
            RecurrenceEvaluator.nextFor(atMs, "FREQ=DAILY", atMs, zone),
        )
    }

    @Test
    fun `weekday mask zero allows every day and a mask allows only its days`() {
        val monday = at(2026, 12, 21, 9, 0)
        assertTrue(RecurrenceEvaluator.weekdayAllowed(0, monday, zone))
        val tuesday = RecurrenceEvaluator.weekdayBit(DayOfWeek.TUESDAY)
        assertFalse(RecurrenceEvaluator.weekdayAllowed(tuesday, monday, zone))
        val mondayBit = RecurrenceEvaluator.weekdayBit(DayOfWeek.MONDAY)
        assertTrue(RecurrenceEvaluator.weekdayAllowed(mondayBit, monday, zone))
        assertEquals(
            mondayBit or tuesday,
            RecurrenceEvaluator.weekdayMask(listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY)),
        )
    }

    @Test
    fun `weekday mask from wire rejects an unknown day entry`() {
        assertEquals(
            RecurrenceEvaluator.weekdayBit(DayOfWeek.MONDAY),
            RecurrenceEvaluator.weekdayMaskFromWire(listOf("mon")),
        )
        assertEquals(0, RecurrenceEvaluator.weekdayMaskFromWire(emptyList()))
        assertNull(RecurrenceEvaluator.weekdayMaskFromWire(listOf("mon", "funday")))
        assertEquals(DayOfWeek.SUNDAY, RecurrenceEvaluator.dayOfWeekFromWire(" Sun "))
        assertNull(RecurrenceEvaluator.dayOfWeekFromWire(null))
    }
}
