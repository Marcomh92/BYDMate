package com.bydmate.app.assistant.capabilities.calendar

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * Spoken-time and repeat-rule helpers of `calendar_change` (Section 4.4.5, Appendix A).
 *
 * Times are resolved in the phone's time zone; a time without a date is the next occurrence of
 * that clock time in that zone; all-day items use UTC midnights (LP.8). Repeat names map to the
 * RRULE values the contract defines, and ending a series appends `UNTIL` to its rule.
 */
@Suppress("TooManyFunctions") // one small parser per spoken time, date and rule form, sharing the constants
internal object CalendarTimeParser {

    /** A resolved `start` argument: a timed instant, an all-day date, or invalid input. */
    sealed interface ParsedStart {
        data class Timed(val beginMs: Long) : ParsedStart
        data class AllDay(val date: LocalDate) : ParsedStart
        data object Invalid : ParsedStart
    }

    /**
     * Parses the `start` text. With [allDay] a date (or the date part of a date-time) is
     * required; otherwise a date-time is used as is, a time-only value resolves to today's
     * occurrence or tomorrow's when today's has passed, and a bare date is invalid.
     */
    fun parseStart(raw: String, allDay: Boolean, zone: ZoneId, nowMs: Long): ParsedStart {
        val text = raw.trim()
        if (allDay) {
            val date = parseDateOnly(text) ?: return ParsedStart.Invalid
            return ParsedStart.AllDay(date)
        }
        parseDateTimeLocal(text)?.let { (date, time) ->
            return ParsedStart.Timed(date.atTime(time).atZone(zone).toInstant().toEpochMilli())
        }
        if (parseDate(text) != null) return ParsedStart.Invalid
        val time = parseTime(text) ?: return ParsedStart.Invalid
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val candidate = today.atTime(time).atZone(zone).toInstant().toEpochMilli()
        val beginMs = if (candidate > nowMs) {
            candidate
        } else {
            today.plusDays(1).atTime(time).atZone(zone).toInstant().toEpochMilli()
        }
        return ParsedStart.Timed(beginMs)
    }

    /**
     * Parses a timed `end` text: a date-time, or `HH:MM` on the local date of [startMs] when
     * that is after [startMs]. Null when the text is invalid or not after the start.
     */
    fun parseEnd(raw: String, zone: ZoneId, startMs: Long): Long? {
        val text = raw.trim()
        parseDateTimeLocal(text)?.let { (date, time) ->
            return date.atTime(time).atZone(zone).toInstant().toEpochMilli()
        }
        val time = parseTime(text) ?: return null
        val startDate = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
        val endMs = startDate.atTime(time).atZone(zone).toInstant().toEpochMilli()
        return endMs.takeIf { it > startMs }
    }

    /** The instant of a time-only `HH:MM` text on [date] in [zone]; null for any other text. */
    fun atClockOn(raw: String, date: LocalDate, zone: ZoneId): Long? =
        parseTime(raw.trim())?.let { date.atTime(it).atZone(zone).toInstant().toEpochMilli() }

    /** A date from `YYYY-MM-DD`, or the date part of a date-time; null otherwise. */
    fun parseDateOnly(raw: String): LocalDate? {
        val text = raw.trim()
        parseDate(text)?.let { return it }
        return parseDateTimeLocal(text)?.first
    }

    /** Epoch milliseconds of UTC midnight of [date] (LP.8 all-day items). */
    fun utcMidnight(date: LocalDate): Long =
        date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    /** The local date of [ms]: the UTC date for an all-day item, the zoned date otherwise. */
    fun dateOf(ms: Long, allDay: Boolean, zone: ZoneId): LocalDate =
        if (allDay) {
            Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
        } else {
            Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        }

    /**
     * The RRULE for a repeat name (Section 4.4.5): daily, weekdays (Mon–Fri), weekly on the
     * start day, monthly on the start day of month, yearly; null for `none` or unknown.
     */
    fun rruleFor(repeat: String?, startDate: LocalDate): String? = when (repeat) {
        "daily" -> "FREQ=DAILY"
        "weekdays" -> "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
        "weekly" -> "FREQ=WEEKLY;BYDAY=${dayCode(startDate.dayOfWeek)}"
        "monthly" -> "FREQ=MONTHLY;BYMONTHDAY=${startDate.dayOfMonth}"
        "yearly" -> "FREQ=YEARLY"
        else -> null
    }

    /**
     * The rule that ends an existing series at [instanceStartMs]: the series' own rule with an
     * `UNTIL` that covers the occurrence, a date (`YYYYMMDD`) for an all-day item and a UTC
     * date-time (`YYYYMMDDTHHMMSSZ`) otherwise (LP.9).
     *
     * Returns null when the series carries no rule, or a rule outside the subset `calendar.create`
     * accepts (LP.9) — an unknown or lowercase part, a `COUNT`, a value or pairing the subset
     * rejects, or a `BYDAY`/`BYMONTHDAY` that does not match the series start's weekday/day in
     * [zone] (UTC date for all-day items) — such a series needs cancel-and-create instead. A
     * `WKST` part is harmless and dropped when the interval is 1 (it changes no occurrence, U2);
     * with any other interval it refuses the rule because it shifts occurrences.
     */
    fun endSeriesRule(
        existingRule: String?,
        instanceStartMs: Long,
        allDay: Boolean,
        zone: ZoneId,
    ): String? {
        val startDate = dateOf(instanceStartMs, allDay, zone)
        val base = editableRuleBase(existingRule, startDate) ?: return null
        val instant = Instant.ofEpochMilli(instanceStartMs)
        val until = if (allDay) {
            UNTIL_DATE_FORMAT.format(instant.atOffset(ZoneOffset.UTC))
        } else {
            UNTIL_DATE_TIME_FORMAT.format(instant.atOffset(ZoneOffset.UTC))
        }
        return "$base;UNTIL=$until"
    }

    /**
     * The rule without its `UNTIL` part and without a harmless `WKST`, or null when it is not a
     * rule `calendar.create` accepts for a series starting on [startDate] (LP.9): the parts come
     * in any order (LP.9), each an uppercase `KEY=VALUE` once, at most one `UNTIL` (dropped here;
     * a second, an empty value or a lowercase/unknown part returns null), `FREQ` in
     * DAILY/WEEKLY/MONTHLY/YEARLY, `INTERVAL` 1–99, plain `BYDAY` codes only with `WEEKLY` and
     * including the start weekday, `BYMONTHDAY` (single day 1–31) only with `MONTHLY` and equal
     * to the start day. A `WKST` code is accepted only when the interval is 1 (or omitted) and is
     * dropped; any other interval returns null.
     */
    private fun editableRuleBase(existingRule: String?, startDate: LocalDate): String? {
        val rule = existingRule?.trim().orEmpty()
        if (rule.isEmpty()) return null
        val kept = ArrayList<String>()
        val (values, sawWkst) = parseEditableParts(rule, kept) ?: return null
        if (kept.isEmpty()) return null
        if (sawWkst && !isIntervalOne(values[KEY_INTERVAL])) return null
        return if (isEditableRule(values, startDate)) kept.joinToString(";") else null
    }

    private data class EditableParts(val values: Map<String, String>, val sawWkst: Boolean)

    /**
     * Parses the `;`-separated [rule] parts into [values] and [kept] input order; null when a
     * part is malformed, repeated or an invalid `UNTIL`/`WKST` part.
     */
    private fun parseEditableParts(rule: String, kept: MutableList<String>): EditableParts? {
        val values = LinkedHashMap<String, String>()
        var sawUntil = false
        var sawWkst = false
        for (part in rule.split(';')) {
            val key = part.substringBefore('=', "").trim()
            when (key) {
                KEY_UNTIL -> {
                    if (sawUntil || part.substringAfter('=', "").trim().isEmpty()) return null
                    sawUntil = true
                }
                KEY_WKST -> {
                    if (sawWkst || !isValidWkstPart(part)) return null
                    sawWkst = true
                }
                else -> {
                    if (!putRulePart(values, part)) return null
                    kept += part.trim()
                }
            }
        }
        return EditableParts(values, sawWkst)
    }

    /** True when [part] is an uppercase `WKST=<weekday code>` rule part. */
    private fun isValidWkstPart(part: String): Boolean {
        val key = part.substringBefore('=', "").trim()
        val value = part.substringAfter('=', "").trim()
        return key == KEY_WKST && value == value.uppercase(Locale.ROOT) && value in WEEKDAY_CODES
    }

    /** True when [interval] is absent (default 1) or parses to 1; false for any other value. */
    private fun isIntervalOne(interval: String?): Boolean = interval == null || interval.toIntOrNull() == 1

    /** Parses one uppercase `KEY=VALUE` part into [values]; false when malformed, unknown or repeated. */
    private fun putRulePart(values: MutableMap<String, String>, part: String): Boolean {
        val key = part.substringBefore('=', "").trim()
        val value = part.substringAfter('=', "").trim()
        if (!hasRulePartShape(key, value) || values.containsKey(key)) return false
        if (key != key.uppercase(Locale.ROOT) || value != value.uppercase(Locale.ROOT)) return false
        values[key] = value
        return true
    }

    /** True when [key] is an editable rule part with a non-empty [value]. */
    private fun hasRulePartShape(key: String, value: String): Boolean =
        key.isNotEmpty() && value.isNotEmpty() && key in EDITABLE_RULE_KEYS

    private fun isEditableRule(values: Map<String, String>, startDate: LocalDate): Boolean {
        val freq = values[KEY_FREQ] ?: return false
        if (freq !in EDITABLE_FREQS) return false
        val interval = values[KEY_INTERVAL]
        if (interval != null && !isValidInterval(interval)) return false
        values[KEY_BYDAY]?.let { byDay -> if (!isValidByDay(byDay, freq, startDate)) return false }
        values[KEY_BYMONTHDAY]?.let { byMonthDay -> if (!isValidByMonthDay(byMonthDay, freq, startDate)) return false }
        return true
    }

    private fun isValidInterval(value: String): Boolean {
        if (!INTERVAL_PATTERN.matches(value)) return false
        val interval = value.toIntOrNull() ?: return false
        return interval in INTERVAL_RANGE
    }

    private fun isValidByDay(value: String, freq: String, startDate: LocalDate): Boolean {
        if (freq != FREQ_WEEKLY) return false
        val codes = value.split(',')
        if (codes.isEmpty() || codes.any { it !in WEEKDAY_CODES } || codes.size != codes.toSet().size) return false
        return dayCode(startDate.dayOfWeek) in codes
    }

    private fun isValidByMonthDay(value: String, freq: String, startDate: LocalDate): Boolean {
        if (freq != FREQ_MONTHLY) return false
        if (!MONTH_DAY_PATTERN.matches(value)) return false
        val day = value.toIntOrNull() ?: return false
        return day in MONTH_DAY_RANGE && day == startDate.dayOfMonth
    }

    /** The `Tue 22 Dec` day of [ms]: its UTC date for an all-day item, the zoned date otherwise. */
    fun formatDay(ms: Long, allDay: Boolean, zone: ZoneId): String =
        DAY_FORMAT.format(dateOf(ms, allDay, zone))

    /**
     * The proposal summary's event time: `Tue 22 Dec 12:00-13:00`, `Tue 22 Dec (all day)`, or
     * `Sat 1 Aug - Fri 14 Aug (all day)` with the last day of a multi-day all-day item ([endMs]
     * is exclusive, LP.8).
     */
    fun formatWhen(startMs: Long, endMs: Long?, allDay: Boolean, zone: ZoneId): String {
        if (allDay) {
            val first = dateOf(startMs, allDay = true, zone = zone)
            val last = endMs?.let { dateOf(it - 1, allDay = true, zone = zone) }
            if (last != null && last > first) {
                return "${DAY_FORMAT.format(first)} - ${DAY_FORMAT.format(last)} (all day)"
            }
            return "${DAY_FORMAT.format(first)} (all day)"
        }
        val start = Instant.ofEpochMilli(startMs).atZone(zone)
        val startClock = CLOCK_FORMAT.format(start)
        val end = endMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
            ?: return "${DAY_FORMAT.format(start)} $startClock"
        if (end.toLocalDate() == start.toLocalDate()) {
            return "${DAY_FORMAT.format(start)} $startClock-${CLOCK_FORMAT.format(end)}"
        }
        return "${DAY_FORMAT.format(start)} $startClock - ${DAY_FORMAT.format(end)} ${CLOCK_FORMAT.format(end)}"
    }

    /** The `HH:MM` clock text of [ms] in [zone]. */
    fun formatClock(ms: Long, zone: ZoneId): String =
        CLOCK_FORMAT.format(Instant.ofEpochMilli(ms).atZone(zone))

    private fun parseDate(text: String): LocalDate? {
        if (!DATE_PATTERN.matches(text)) return null
        return try {
            LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (ignored: DateTimeParseException) {
            null
        }
    }

    private fun parseDateTimeLocal(text: String): Pair<LocalDate, LocalTime>? {
        val match = DATE_TIME_PATTERN.matchEntire(text) ?: return null
        val values = match.groupValues
        val date = parseDate(values[1]) ?: return null
        val hour = values[2].toInt()
        val minute = values[3].toInt()
        val second = values[4].toIntOrNull() ?: 0
        if (hour !in HOUR_RANGE || minute !in MINUTE_RANGE || second !in MINUTE_RANGE) return null
        return date to LocalTime.of(hour, minute, second)
    }

    private fun parseTime(text: String): LocalTime? {
        val match = TIME_PATTERN.matchEntire(text) ?: return null
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        if (hour !in HOUR_RANGE || minute !in MINUTE_RANGE) return null
        return LocalTime.of(hour, minute)
    }

    private fun dayCode(day: DayOfWeek): String = day.name.take(DAY_CODE_LENGTH)

    private const val DAY_CODE_LENGTH = 2
    private val HOUR_RANGE = 0..23
    private val MINUTE_RANGE = 0..59

    private val DATE_PATTERN = Regex("""\d{4}-\d{2}-\d{2}""")

    /** Rule parts `calendar.create` accepts besides `UNTIL` (LP.9): `COUNT` is not editable. */
    private val EDITABLE_RULE_KEYS = setOf("FREQ", "INTERVAL", "BYDAY", "BYMONTHDAY")

    private const val KEY_FREQ = "FREQ"
    private const val KEY_INTERVAL = "INTERVAL"
    private const val KEY_BYDAY = "BYDAY"
    private const val KEY_BYMONTHDAY = "BYMONTHDAY"
    private const val KEY_UNTIL = "UNTIL"
    private const val KEY_WKST = "WKST"
    private const val FREQ_WEEKLY = "WEEKLY"
    private const val FREQ_MONTHLY = "MONTHLY"

    private val EDITABLE_FREQS = setOf("DAILY", FREQ_WEEKLY, FREQ_MONTHLY, "YEARLY")
    private val WEEKDAY_CODES = setOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    private val INTERVAL_RANGE = 1..99
    private val MONTH_DAY_RANGE = 1..31
    private val INTERVAL_PATTERN = Regex("""\d{1,2}""")
    private val MONTH_DAY_PATTERN = Regex("""\d{1,2}""")
    private val DATE_TIME_PATTERN = Regex("""(\d{4}-\d{2}-\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?""")
    private val TIME_PATTERN = Regex("""(\d{1,2}):(\d{2})""")
    private val DAY_FORMAT = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
    private val CLOCK_FORMAT = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val UNTIL_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT)
    private val UNTIL_DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT)
}
