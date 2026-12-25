package com.bydmate.app.data.reminders

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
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
     * The parsed parts of an RRULE: the frequency, the `BYDAY` weekdays (empty for frequencies
     * that do not use them), the `BYMONTHDAY` day (only for monthly), and the optional
     * `INTERVAL`, `COUNT` and `UNTIL` limits (LP.9 repeat rules).
     */
    data class ParsedRule(
        val frequency: Frequency,
        val byDay: Set<DayOfWeek>,
        val byMonthDay: Int?,
        val interval: Int = 1,
        val count: Int? = null,
        val until: String? = null,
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

    /**
     * Parses an RRULE of the contract subset: `FREQ` (daily..yearly), optional `INTERVAL`
     * (1..99), `BYDAY` (weekly only), `BYMONTHDAY` (1..31, monthly only), and at most one of
     * `COUNT` (1..999) or `UNTIL`. `WKST`, which phone calendars add, is accepted when it cannot
     * change the occurrences (the car's weeks start on Monday). Returns null when the rule is
     * absent, malformed or uses anything outside that subset — including a weekday or month-day
     * on a frequency the evaluator does not honour it for — so an unsupported rule is never
     * evaluated as a simpler rule (REM-12).
     */
    fun parse(rrule: String?): ParsedRule? {
        val rule = rrule?.trim().orEmpty()
        if (rule.isEmpty()) return null
        val builder = RuleBuilder()
        for (part in rule.split(';')) {
            if (part.isBlank()) continue
            if (!builder.applyPart(part)) return null
        }
        return builder.toParsedRule()
    }

    /** Collects the parts of an RRULE as [parse] walks its `KEY=VALUE` segments. */
    private class RuleBuilder {
        var frequency: Frequency? = null
        val byDay = LinkedHashSet<DayOfWeek>()
        var byMonthDay: Int? = null
        var interval: Int = 1
        var count: Int? = null
        var until: String? = null
        var weekStart: DayOfWeek = DayOfWeek.MONDAY
        var byDayInvalid: Boolean = false
        var byMonthDayInvalid: Boolean = false

        /** Applies one `KEY=VALUE` part; returns false when the key or value is unsupported. */
        @Suppress("CyclomaticComplexMethod") // a flat dispatch with one line per RRULE key
        fun applyPart(part: String): Boolean {
            val equals = part.indexOf('=')
            if (equals <= 0) return false
            val key = part.substring(0, equals).trim().uppercase(Locale.ROOT)
            val value = part.substring(equals + 1).trim().uppercase(Locale.ROOT)
            return when (key) {
                "FREQ" -> parseFrequency(value)?.also { frequency = it } != null
                "BYDAY" -> applyByDay(value)
                "BYMONTHDAY" -> numberIn(value, 1..31)?.also { byMonthDay = it } != null
                "INTERVAL" -> numberIn(value, 1..99)?.also { interval = it } != null
                "COUNT" -> numberIn(value, 1..999)?.also { count = it } != null
                "UNTIL" -> isValidUntil(value).also { if (it) until = value }
                "WKST" -> dayFromCode(value)?.also { weekStart = it } != null
                else -> false
            }
        }

        private fun numberIn(value: String, range: IntRange): Int? = value.toIntOrNull()?.takeIf { it in range }

        private fun applyByDay(value: String): Boolean {
            val codes = value.split(',').map { it.trim() }
            if (codes.isEmpty() || codes.any { it.isEmpty() }) {
                byDayInvalid = true
                return false
            }
            for (code in codes) {
                val day = dayFromCode(code)
                if (day == null) {
                    byDayInvalid = true
                    return false
                }
                byDay += day
            }
            return true
        }

        /**
         * The parsed rule, or null when the frequency is missing or a part contradicts the
         * frequency (`BYDAY` weekly only, `BYMONTHDAY` monthly only) or another limit (`COUNT`
         * with `UNTIL`).
         */
        fun toParsedRule(): ParsedRule? {
            val parsedFrequency = frequency ?: return null
            if (count != null && until != null) return null
            if (byMonthDayInvalid || byDayInvalid) return null
            if (byDay.isNotEmpty() && parsedFrequency != Frequency.WEEKLY) return null
            if (byMonthDay != null && parsedFrequency != Frequency.MONTHLY) return null
            // The week start only matters when several days are grouped into skipped weeks.
            val weekStartMatters = parsedFrequency == Frequency.WEEKLY && interval > 1 && byDay.size > 1
            if (weekStartMatters && weekStart != DayOfWeek.MONDAY) return null
            return ParsedRule(
                frequency = parsedFrequency,
                byDay = byDay,
                byMonthDay = byMonthDay,
                interval = interval,
                count = count,
                until = until,
            )
        }
    }

    private fun isValidUntil(value: String): Boolean {
        if (UNTIL_DATE.matches(value)) {
            return runCatching {
                LocalDate.of(
                    value.substring(0, 4).toInt(),
                    value.substring(4, 6).toInt(),
                    value.substring(6, 8).toInt(),
                )
            }.isSuccess
        }
        if (UNTIL_TIMED.matches(value)) {
            return runCatching {
                LocalDateTime.of(
                    value.substring(0, 4).toInt(),
                    value.substring(4, 6).toInt(),
                    value.substring(6, 8).toInt(),
                    value.substring(9, 11).toInt(),
                    value.substring(11, 13).toInt(),
                    value.substring(13, 15).toInt(),
                )
            }.isSuccess
        }
        return false
    }

    private fun untilEpochMs(until: String, zone: ZoneId): Long? = runCatching {
        if (UNTIL_TIMED.matches(until)) {
            LocalDateTime.of(
                until.substring(0, 4).toInt(),
                until.substring(4, 6).toInt(),
                until.substring(6, 8).toInt(),
                until.substring(9, 11).toInt(),
                until.substring(11, 13).toInt(),
                until.substring(13, 15).toInt(),
            ).toInstant(ZoneOffset.UTC).toEpochMilli()
        } else {
            LocalDate.of(
                until.substring(0, 4).toInt(),
                until.substring(4, 6).toInt(),
                until.substring(6, 8).toInt(),
            ).atTime(LocalTime.MAX).atZone(zone).toInstant().toEpochMilli()
        }
    }.getOrNull()

    private fun parseFrequency(value: String): Frequency? = when (value) {
        "DAILY" -> Frequency.DAILY
        "WEEKLY" -> Frequency.WEEKLY
        "MONTHLY" -> Frequency.MONTHLY
        "YEARLY" -> Frequency.YEARLY
        else -> null
    }

    /**
     * The first occurrence strictly after [afterMs] of the series anchored at [baseMs] with
     * [rrule], or null when [rrule] is absent, unparseable, unsupported or has no later
     * occurrence. Honours `INTERVAL`, `COUNT` and `UNTIL`.
     *
     * Occurrences fall on the series' wall-clock time of day in [zone], resolved at each
     * occurrence's local date, so daylight-saving gaps and overlaps never drift the local time.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun nextOccurrence(baseMs: Long, rrule: String?, afterMs: Long, zone: ZoneId): Long? {
        val rule = parse(rrule) ?: return null
        val baseZoned = Instant.ofEpochMilli(baseMs).atZone(zone)
        val baseDate = baseZoned.toLocalDate()
        val timeOfDay = baseZoned.toLocalTime()
        val search = SeriesSearch(baseDate, timeOfDay, afterMs, zone, rule.interval)
        val found = when (rule.frequency) {
            Frequency.DAILY -> firstDaily(search)
            Frequency.WEEKLY -> firstWeekly(rule.byDay.ifEmpty { setOf(baseDate.dayOfWeek) }, search)
            Frequency.MONTHLY -> firstMonthly(rule.byMonthDay ?: baseDate.dayOfMonth, search)
            Frequency.YEARLY -> firstYearly(search)
        } ?: return null
        val untilMs = rule.until?.let { untilEpochMs(it, zone) }
        if (untilMs != null && found > untilMs) return null
        val count = rule.count
        if (count != null && occurrenceNumber(rule, baseDate, found, zone) > count) return null
        return found
    }

    /** Shared constants of a series walk: the anchor date, wall-clock time, lower bound and zone. */
    private data class SeriesSearch(
        val baseDate: LocalDate,
        val time: LocalTime,
        val afterMs: Long,
        val zone: ZoneId,
        val interval: Int,
    )

    /**
     * The next occurrence of a stored time reminder strictly after [afterMs]: a single reminder
     * has only its own time, a repeating one follows its RRULE. Null when nothing is left.
     */
    fun nextFor(atMs: Long, rrule: String?, afterMs: Long, zone: ZoneId): Long? {
        if (rrule.isNullOrBlank()) return atMs.takeIf { it > afterMs }
        return nextOccurrence(atMs, rrule, afterMs, zone)
    }

    private fun firstDaily(search: SeriesSearch): Long? {
        val afterDate = Instant.ofEpochMilli(search.afterMs).atZone(search.zone).toLocalDate()
        val offsetDays = ChronoUnit.DAYS.between(search.baseDate, afterDate)
        var step = if (offsetDays > 0) offsetDays / search.interval else 0L
        if (step * search.interval < offsetDays) step += 1
        repeat(MAX_STEPS) {
            val date = search.baseDate.plusDays(step * search.interval)
            val occurrence = occurrenceAt(date, search.time, search.zone)
            if (occurrence > search.afterMs) return occurrence
            step += 1
        }
        return null
    }

    private fun firstWeekly(byDay: Set<DayOfWeek>, search: SeriesSearch): Long? {
        val baseWeek = mondayOf(search.baseDate)
        val afterDate = Instant.ofEpochMilli(search.afterMs).atZone(search.zone).toLocalDate()
        val targetDate = if (afterDate.isBefore(search.baseDate)) search.baseDate else afterDate
        var weeks = maxOf(0L, ChronoUnit.WEEKS.between(baseWeek, mondayOf(targetDate)))
        val remainder = weeks % search.interval
        if (remainder != 0L) weeks += search.interval - remainder
        val sortedDays = DayOfWeek.entries.filter { it in byDay }
        repeat(MAX_STEPS) {
            val weekStart = baseWeek.plusWeeks(weeks)
            for (day in sortedDays) {
                val date = weekStart.plusDays((day.value - 1).toLong())
                if (date.isBefore(search.baseDate)) continue
                val occurrence = occurrenceAt(date, search.time, search.zone)
                if (occurrence > search.afterMs) return occurrence
            }
            weeks += search.interval
        }
        return null
    }

    private fun firstMonthly(dayOfMonth: Int, search: SeriesSearch): Long? {
        val baseMonth = YearMonth.from(search.baseDate)
        val afterDate = Instant.ofEpochMilli(search.afterMs).atZone(search.zone).toLocalDate()
        val targetDate = if (afterDate.isBefore(search.baseDate)) search.baseDate else afterDate
        var months = maxOf(0L, ChronoUnit.MONTHS.between(baseMonth, YearMonth.from(targetDate)))
        val remainder = months % search.interval
        if (remainder != 0L) months += search.interval - remainder
        repeat(MAX_STEPS) {
            val month = baseMonth.plusMonths(months)
            if (dayOfMonth <= month.lengthOfMonth()) {
                val date = month.atDay(dayOfMonth)
                if (!date.isBefore(search.baseDate)) {
                    val occurrence = occurrenceAt(date, search.time, search.zone)
                    if (occurrence > search.afterMs) return occurrence
                }
            }
            months += search.interval
        }
        return null
    }

    private fun firstYearly(search: SeriesSearch): Long? {
        val baseDate = search.baseDate
        val afterDate = Instant.ofEpochMilli(search.afterMs).atZone(search.zone).toLocalDate()
        var year = maxOf(baseDate.year, afterDate.year)
        val remainder = (year - baseDate.year) % search.interval
        if (remainder != 0) year += search.interval - remainder
        repeat(MAX_STEPS) {
            // A 29 February series only occurs in leap years; other years are skipped.
            val date = runCatching { LocalDate.of(year, baseDate.month, baseDate.dayOfMonth) }.getOrNull()
            if (date != null && !date.isBefore(baseDate)) {
                val occurrence = occurrenceAt(date, search.time, search.zone)
                if (occurrence > search.afterMs) return occurrence
            }
            year += search.interval
        }
        return null
    }

    /**
     * The 1-based index of [occurrence] in the series anchored at [baseDate], for `COUNT`. Months
     * and years without the series day (day 31, 29 February) are not occurrences.
     */
    private fun occurrenceNumber(rule: ParsedRule, baseDate: LocalDate, occurrence: Long, zone: ZoneId): Long {
        val date = Instant.ofEpochMilli(occurrence).atZone(zone).toLocalDate()
        return when (rule.frequency) {
            Frequency.DAILY -> ChronoUnit.DAYS.between(baseDate, date) / rule.interval + 1
            Frequency.WEEKLY -> weekOccurrenceNumber(rule, baseDate, date)
            Frequency.MONTHLY -> monthOccurrenceNumber(rule, baseDate, date)
            Frequency.YEARLY -> yearOccurrenceNumber(rule, baseDate, date)
        }
    }

    private fun monthOccurrenceNumber(rule: ParsedRule, baseDate: LocalDate, date: LocalDate): Long {
        val baseMonth = YearMonth.from(baseDate)
        val dayOfMonth = rule.byMonthDay ?: baseDate.dayOfMonth
        val months = ChronoUnit.MONTHS.between(baseMonth, YearMonth.from(date))
        return (0L..months step rule.interval.toLong()).count { offset ->
            dayOfMonth <= baseMonth.plusMonths(offset).lengthOfMonth()
        }.toLong()
    }

    private fun yearOccurrenceNumber(rule: ParsedRule, baseDate: LocalDate, date: LocalDate): Long =
        (baseDate.year..date.year step rule.interval).count { year ->
            MonthDay.from(baseDate).isValidYear(year)
        }.toLong()

    private fun weekOccurrenceNumber(rule: ParsedRule, baseDate: LocalDate, date: LocalDate): Long {
        val baseWeek = mondayOf(baseDate)
        val weeks = ChronoUnit.WEEKS.between(baseWeek, mondayOf(date))
        val fullWeeks = weeks / rule.interval
        val byDay = rule.byDay.ifEmpty { setOf(baseDate.dayOfWeek) }
        val sortedDays = DayOfWeek.entries.filter { it in byDay }
        val activeInWeek0 = sortedDays.filter { day ->
            !baseWeek.plusDays((day.value - 1).toLong()).isBefore(baseDate)
        }
        val inWeek = if (fullWeeks == 0L) {
            activeInWeek0.count { it.value <= date.dayOfWeek.value }
        } else {
            sortedDays.count { it.value <= date.dayOfWeek.value }
        }
        val before = if (fullWeeks == 0L) {
            0L
        } else {
            activeInWeek0.size.toLong() + (fullWeeks - 1) * sortedDays.size
        }
        return before + inWeek
    }

    private fun mondayOf(date: LocalDate): LocalDate = date.minusDays((date.dayOfWeek.value - 1).toLong())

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
    private val UNTIL_TIMED = Regex("\\d{8}T\\d{6}Z")
    private val UNTIL_DATE = Regex("\\d{8}")
}
