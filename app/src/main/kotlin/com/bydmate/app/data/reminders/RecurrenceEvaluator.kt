package com.bydmate.app.data.reminders

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Recurrence arithmetic for reminders (Sections 4.5.2 and 4.5.5): the RRULE forms the app writes
 * for repeating time reminders (`daily`, `weekdays`, `weekly`, `monthly`, `yearly`) and the
 * weekday mask of car and place reminders.
 *
 * Every occurrence keeps the series' wall-clock time of day in the target zone, so a daily 07:30
 * reminder stays at 07:30 local across daylight-saving changes. The object is pure and stateless.
 */
@Suppress("TooManyFunctions")
object RecurrenceEvaluator {
    /** Hourly cap of an `every_time` car or place reminder (Section 4.5.5). */
    const val HOURLY_COOLDOWN_MS = 3_600_000L

    private const val MAX_STEPS = 20_000

    /** The RRULE frequencies the app reads and writes. */
    enum class Frequency { DAILY, WEEKLY, MONTHLY, YEARLY }

    /**
     * The parsed parts of an RRULE the app writes: the frequency, the `BYDAY` weekdays (empty
     * for frequencies that do not use them) and the `BYMONTHDAY` day (only for monthly).
     */
    data class ParsedRule(
        val frequency: Frequency,
        val byDay: Set<DayOfWeek>,
        val byMonthDay: Int?,
    )

    /** Bit of [day] in a weekday mask: bit 0 is Monday, bit 6 is Sunday. */
    fun weekdayBit(day: DayOfWeek): Int = 1 shl (day.value - 1)

    /** The weekday mask holding exactly [days]. */
    fun weekdayMask(days: Iterable<DayOfWeek>): Int =
        days.fold(0) { mask, day -> mask or weekdayBit(day) }

    /** Maps a schema `days` entry (`mon`..`sun`) to its [DayOfWeek], or null when unknown. */
    fun dayOfWeekFromWire(value: String?): DayOfWeek? = when (value?.trim()?.lowercase(Locale.ROOT)) {
        "mon" -> DayOfWeek.MONDAY
        "tue" -> DayOfWeek.TUESDAY
        "wed" -> DayOfWeek.WEDNESDAY
        "thu" -> DayOfWeek.THURSDAY
        "fri" -> DayOfWeek.FRIDAY
        "sat" -> DayOfWeek.SATURDAY
        "sun" -> DayOfWeek.SUNDAY
        else -> null
    }

    /** The weekday mask of schema `days` entries, or null when any entry is unknown. */
    fun weekdayMaskFromWire(days: Iterable<String>): Int? {
        var mask = 0
        for (entry in days) {
            val day = dayOfWeekFromWire(entry) ?: return null
            mask = mask or weekdayBit(day)
        }
        return mask
    }

    /** True when [date] is allowed by [mask]; a zero mask allows every day. */
    fun weekdayAllowed(mask: Int, date: LocalDate): Boolean =
        mask == 0 || (mask and weekdayBit(date.dayOfWeek)) != 0

    /** True when the local date of [atMs] in [zone] is allowed by [mask]; a zero mask allows every day. */
    fun weekdayAllowed(mask: Int, atMs: Long, zone: ZoneId): Boolean =
        weekdayAllowed(mask, Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate())

    /** The two-letter RRULE weekday code of [day] (`MO`..`SU`). */
    fun dayCode(day: DayOfWeek): String = DAY_CODES[day.value - 1]

    /** The schema `days` entry of [day] (`mon`..`sun`). */
    fun dayName(day: DayOfWeek): String = DAY_NAMES[day.value - 1]

    /** The RRULE weekday codes of the days set in [mask], Monday first. */
    fun dayCodes(mask: Int): List<String> =
        DayOfWeek.entries.filter { (mask and weekdayBit(it)) != 0 }.map(::dayCode)

    /**
     * The RRULE for a repeating time reminder starting at [startMs], or null for `once` and
     * `every_time` (Section 4.4.5 forms). For `weekly`, the start weekday is always part of
     * `BYDAY` even when [daysMask] does not include it, so the rule stays valid for its start.
     */
    fun rruleFor(repeat: ReminderRepeat, daysMask: Int, startMs: Long, zone: ZoneId): String? {
        val start = Instant.ofEpochMilli(startMs).atZone(zone)
        return when (repeat) {
            ReminderRepeat.ONCE, ReminderRepeat.EVERY_TIME -> null
            ReminderRepeat.DAILY -> "FREQ=DAILY"
            ReminderRepeat.WEEKDAYS -> "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
            ReminderRepeat.WEEKLY -> {
                val mask = daysMask or weekdayBit(start.dayOfWeek)
                "FREQ=WEEKLY;BYDAY=" + dayCodes(mask).joinToString(",")
            }
            ReminderRepeat.MONTHLY -> "FREQ=MONTHLY;BYMONTHDAY=${start.dayOfMonth}"
            ReminderRepeat.YEARLY -> "FREQ=YEARLY"
        }
    }

    /** Parses an RRULE of the forms the app writes, or returns null when it is absent or unsupported. */
    fun parse(rrule: String?): ParsedRule? {
        val rule = rrule?.trim().orEmpty()
        if (rule.isEmpty()) return null
        val builder = RuleBuilder()
        for (part in rule.split(';')) builder.applyPart(part)
        val parsedFrequency = builder.frequency ?: return null
        return ParsedRule(parsedFrequency, builder.byDay, builder.byMonthDay)
    }

    /** Collects the parts of an RRULE as [parse] walks its `KEY=VALUE` segments. */
    private class RuleBuilder {
        var frequency: Frequency? = null
        val byDay = LinkedHashSet<DayOfWeek>()
        var byMonthDay: Int? = null

        fun applyPart(part: String) {
            val equals = part.indexOf('=')
            if (equals <= 0) return
            val key = part.substring(0, equals).trim().uppercase(Locale.ROOT)
            val value = part.substring(equals + 1).trim().uppercase(Locale.ROOT)
            when (key) {
                "FREQ" -> frequency = parseFrequency(value)
                "BYDAY" -> value.split(',').forEach { code -> dayFromCode(code.trim())?.let { byDay += it } }
                "BYMONTHDAY" -> byMonthDay = value.toIntOrNull()?.takeIf { it in 1..31 }
                else -> Unit
            }
        }
    }

    private fun parseFrequency(value: String): Frequency? = when (value) {
        "DAILY" -> Frequency.DAILY
        "WEEKLY" -> Frequency.WEEKLY
        "MONTHLY" -> Frequency.MONTHLY
        "YEARLY" -> Frequency.YEARLY
        else -> null
    }

    /**
     * The first occurrence strictly after [afterMs] of the series anchored at [baseMs] with
     * [rrule], or null when [rrule] is absent, unparseable or has no later occurrence.
     *
     * Occurrences fall on the series' wall-clock time of day in [zone], resolved at each
     * occurrence's local date, so daylight-saving gaps and overlaps never drift the local time.
     */
    fun nextOccurrence(baseMs: Long, rrule: String?, afterMs: Long, zone: ZoneId): Long? {
        val rule = parse(rrule) ?: return null
        val baseZoned = Instant.ofEpochMilli(baseMs).atZone(zone)
        val baseDate = baseZoned.toLocalDate()
        val timeOfDay = baseZoned.toLocalTime()
        val afterDate = Instant.ofEpochMilli(afterMs).atZone(zone).toLocalDate()
        val firstDate = if (afterDate.isBefore(baseDate)) baseDate else afterDate
        val search = SeriesSearch(baseDate, timeOfDay, afterMs, zone)
        return when (rule.frequency) {
            Frequency.DAILY -> firstDaily(firstDate, search)
            Frequency.WEEKLY -> firstWeekly(rule.byDay.ifEmpty { setOf(baseDate.dayOfWeek) }, firstDate, search)
            Frequency.MONTHLY -> firstMonthly(rule.byMonthDay ?: baseDate.dayOfMonth, firstDate, search)
            Frequency.YEARLY -> firstYearly(baseDate, firstDate, search)
        }
    }

    /** Shared constants of a series walk: the anchor date, wall-clock time, lower bound and zone. */
    private data class SeriesSearch(
        val baseDate: LocalDate,
        val time: LocalTime,
        val afterMs: Long,
        val zone: ZoneId,
    )

    /**
     * The next occurrence of a stored time reminder strictly after [afterMs]: a single reminder
     * has only its own time, a repeating one follows its RRULE. Null when nothing is left.
     */
    fun nextFor(atMs: Long, rrule: String?, afterMs: Long, zone: ZoneId): Long? {
        if (rrule.isNullOrBlank()) return atMs.takeIf { it > afterMs }
        return nextOccurrence(atMs, rrule, afterMs, zone)
    }

    private fun firstDaily(start: LocalDate, search: SeriesSearch): Long? {
        var date = start
        repeat(MAX_STEPS) {
            val occurrence = occurrenceAt(date, search.time, search.zone)
            if (occurrence > search.afterMs) return occurrence
            date = date.plusDays(1)
        }
        return null
    }

    private fun firstWeekly(byDay: Set<DayOfWeek>, start: LocalDate, search: SeriesSearch): Long? {
        var date = start
        repeat(MAX_STEPS) {
            if (date.dayOfWeek in byDay && !date.isBefore(search.baseDate)) {
                val occurrence = occurrenceAt(date, search.time, search.zone)
                if (occurrence > search.afterMs) return occurrence
            }
            date = date.plusDays(1)
        }
        return null
    }

    private fun firstMonthly(dayOfMonth: Int, start: LocalDate, search: SeriesSearch): Long? {
        var month = YearMonth.from(start)
        repeat(MAX_STEPS) {
            if (dayOfMonth <= month.lengthOfMonth()) {
                val date = month.atDay(dayOfMonth)
                if (!date.isBefore(search.baseDate)) {
                    val occurrence = occurrenceAt(date, search.time, search.zone)
                    if (occurrence > search.afterMs) return occurrence
                }
            }
            month = month.plusMonths(1)
        }
        return null
    }

    private fun firstYearly(baseDate: LocalDate, start: LocalDate, search: SeriesSearch): Long? {
        var year = maxOf(baseDate.year, start.year)
        repeat(MAX_STEPS) {
            // A 29 February series only occurs in leap years; other years are skipped.
            val date = runCatching { LocalDate.of(year, baseDate.month, baseDate.dayOfMonth) }.getOrNull()
            if (date != null && !date.isBefore(baseDate)) {
                val occurrence = occurrenceAt(date, search.time, search.zone)
                if (occurrence > search.afterMs) return occurrence
            }
            year += 1
        }
        return null
    }

    private fun occurrenceAt(date: LocalDate, time: LocalTime, zone: ZoneId): Long =
        ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()

    private fun dayFromCode(code: String): DayOfWeek? = when (code) {
        "MO" -> DayOfWeek.MONDAY
        "TU" -> DayOfWeek.TUESDAY
        "WE" -> DayOfWeek.WEDNESDAY
        "TH" -> DayOfWeek.THURSDAY
        "FR" -> DayOfWeek.FRIDAY
        "SA" -> DayOfWeek.SATURDAY
        "SU" -> DayOfWeek.SUNDAY
        else -> null
    }

    private val DAY_CODES = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    private val DAY_NAMES = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
}
