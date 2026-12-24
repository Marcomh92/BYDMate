package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.ports.AssistantContract
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** A half-open epoch-millisecond window `[fromMs, toMs)` of a calendar query. */
internal data class CalendarWindow(val fromMs: Long, val toMs: Long)

/**
 * Resolves the `when` text of `calendar` (Appendix A): `today`, `tomorrow`, `this_week`,
 * `next_week`, a date (`YYYY-MM-DD`) or an inclusive range (`YYYY-MM-DD..YYYY-MM-DD`), all in
 * the phone's time zone. Weeks start on Monday; the window is clamped to the contract's
 * maximum query span ([AssistantContract.CALENDAR_WINDOW_MAX_MS]).
 */
internal object CalendarWindowResolver {
    fun resolve(text: String, zone: ZoneId, nowMs: Long): CalendarWindow? {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (text.trim().lowercase(Locale.ROOT)) {
            "today" -> dayWindow(today, zone)
            "tomorrow" -> dayWindow(today.plusDays(1), zone)
            "this_week" -> {
                val nextMonday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                window(today, nextMonday, zone)
            }
            "next_week" -> {
                val monday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                window(monday, monday.plusDays(DAYS_IN_WEEK), zone)
            }
            else -> parseDateOrRange(text.trim(), zone)
        }
    }

    private fun parseDateOrRange(text: String, zone: ZoneId): CalendarWindow? {
        val parts = text.split("..").map(String::trim)
        if (parts.size > 2) return null
        val start = parseDate(parts[0]) ?: return null
        if (parts.size == 1) return dayWindow(start, zone)
        val end = parseDate(parts[1]) ?: return null
        if (end < start) return null
        return window(start, end.plusDays(1), zone)
    }

    private fun dayWindow(date: LocalDate, zone: ZoneId): CalendarWindow = window(date, date.plusDays(1), zone)

    private fun window(start: LocalDate, endExclusive: LocalDate, zone: ZoneId): CalendarWindow {
        val fromMs = start.atStartOfDay(zone).toInstant().toEpochMilli()
        val rawEndMs = endExclusive.atStartOfDay(zone).toInstant().toEpochMilli()
        val clampedEndMs = minOf(rawEndMs, fromMs + AssistantContract.CALENDAR_WINDOW_MAX_MS)
        return CalendarWindow(fromMs, clampedEndMs)
    }

    private fun parseDate(text: String): LocalDate? {
        if (!DATE_PATTERN.matches(text)) return null
        return try {
            LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (ignored: DateTimeParseException) {
            null
        }
    }

    private const val DAYS_IN_WEEK = 7L

    private val DATE_PATTERN = Regex("""\d{4}-\d{2}-\d{2}""")
}
