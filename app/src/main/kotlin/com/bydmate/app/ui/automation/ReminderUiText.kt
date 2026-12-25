@file:Suppress("TooManyFunctions") // one small label or formatter per reminder field

package com.bydmate.app.ui.automation

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.repeatEnum
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Wording and labels of the Reminders tab (Section 4.5.9). Labels reuse the model-independent
// reminder name resources; the summaries are short enough for a 320dp row.

private const val DATE_TIME_PATTERN = "d MMM yyyy, HH:mm"
private const val DATE_PATTERN = "d MMM"
private const val TIME_PATTERN = "HH:mm"
private const val DRAFT_DATE_PATTERN = "EEE d MMM yyyy"

/** The label of [kind] in the UI language. */
@StringRes
internal fun reminderKindRes(kind: ReminderKind): Int = when (kind) {
    ReminderKind.TIME -> R.string.assistant_v3_reminders_kind_time
    ReminderKind.ARRIVE -> R.string.assistant_v3_reminders_kind_arrive
    ReminderKind.LEAVE -> R.string.assistant_v3_reminders_kind_leave
    ReminderKind.CAR_START -> R.string.assistant_v3_reminders_kind_car_start
    ReminderKind.PARK -> R.string.assistant_v3_reminders_kind_park
    ReminderKind.BATTERY_BELOW -> R.string.assistant_v3_reminders_kind_battery_below
    ReminderKind.ODOMETER -> R.string.assistant_v3_reminders_kind_odometer
}

/** The label of [repeat] in the UI language. */
@StringRes
internal fun reminderRepeatRes(repeat: ReminderRepeat): Int = when (repeat) {
    ReminderRepeat.ONCE -> R.string.assistant_v3_reminders_repeat_once
    ReminderRepeat.EVERY_TIME -> R.string.assistant_v3_reminders_repeat_every_time
    ReminderRepeat.DAILY -> R.string.assistant_v3_reminders_repeat_daily
    ReminderRepeat.WEEKDAYS -> R.string.assistant_v3_reminders_repeat_weekdays
    ReminderRepeat.WEEKLY -> R.string.assistant_v3_reminders_repeat_weekly
    ReminderRepeat.MONTHLY -> R.string.assistant_v3_reminders_repeat_monthly
    ReminderRepeat.YEARLY -> R.string.assistant_v3_reminders_repeat_yearly
}

/** The short label of [day] in the UI language. */
@StringRes
internal fun reminderWeekdayRes(day: DayOfWeek): Int = when (day) {
    DayOfWeek.MONDAY -> R.string.assistant_v3_reminders_weekday_mon
    DayOfWeek.TUESDAY -> R.string.assistant_v3_reminders_weekday_tue
    DayOfWeek.WEDNESDAY -> R.string.assistant_v3_reminders_weekday_wed
    DayOfWeek.THURSDAY -> R.string.assistant_v3_reminders_weekday_thu
    DayOfWeek.FRIDAY -> R.string.assistant_v3_reminders_weekday_fri
    DayOfWeek.SATURDAY -> R.string.assistant_v3_reminders_weekday_sat
    DayOfWeek.SUNDAY -> R.string.assistant_v3_reminders_weekday_sun
}

/** Repeat options the edit dialog offers: time reminders repeat by schedule, car and place by event. */
internal fun reminderRepeatOptions(family: ReminderEditFamily): List<ReminderRepeat> = when (family) {
    ReminderEditFamily.TIME -> listOf(
        ReminderRepeat.ONCE,
        ReminderRepeat.DAILY,
        ReminderRepeat.WEEKDAYS,
        ReminderRepeat.WEEKLY,
        ReminderRepeat.MONTHLY,
        ReminderRepeat.YEARLY,
    )
    ReminderEditFamily.CAR_PLACE -> listOf(ReminderRepeat.ONCE, ReminderRepeat.EVERY_TIME)
}

/** Trigger kinds the edit dialog offers for a car or place reminder. */
internal val reminderCarPlaceKinds: List<ReminderKind> = listOf(
    ReminderKind.ARRIVE,
    ReminderKind.LEAVE,
    ReminderKind.CAR_START,
    ReminderKind.PARK,
    ReminderKind.BATTERY_BELOW,
    ReminderKind.ODOMETER,
)

/** The UI name of the Home or Work slot or a neutral label, or the stored name for any other place. */
@Composable
internal fun reminderPlaceName(label: String?): String {
    val trimmed = label?.trim().orEmpty()
    return when (trimmed) {
        PLACE_SLOT_HOME -> stringResource(R.string.assistant_v3_reminders_ui_place_home)
        PLACE_SLOT_WORK -> stringResource(R.string.assistant_v3_reminders_ui_place_work)
        APPOINTMENT_ROUTE_LABEL -> stringResource(R.string.assistant_v3_reminders_ui_place_appointment)
        DESTINATION_ROUTE_LABEL -> stringResource(R.string.assistant_v3_reminders_ui_place_destination)
        else -> trimmed
    }
}

/** Short weekday names of [mask] in Monday-first order, comma separated. */
@Composable
internal fun reminderWeekdayNames(mask: Int): String {
    val names = mutableListOf<String>()
    for (day in DayOfWeek.entries) {
        if ((mask and RecurrenceEvaluator.weekdayBit(day)) != 0) {
            names += stringResource(reminderWeekdayRes(day))
        }
    }
    return names.joinToString(", ")
}

/** One glanceable line under the reminder text: when or where it fires and how it repeats. */
@Composable
internal fun reminderTriggerSummary(row: ReminderEntity, zone: ZoneId): String {
    val kind = row.kindEnum() ?: return ""
    if (kind != ReminderKind.TIME) return reminderCarPlaceSummary(row, kind)
    val summary = reminderTimeSummary(row, zone)
    if (!isRepeatLost(row)) return summary
    return joinParts(summary, stringResource(R.string.assistant_v3_reminders_ui_summary_repeat_lost))
}

/**
 * True for a car-only reminder whose repeat rule the car cannot evaluate: it fires once and the
 * repeat is lost unless the driver edits it.
 */
private fun isRepeatLost(row: ReminderEntity): Boolean =
    row.calendarEventId == null && !row.rrule.isNullOrBlank() && RecurrenceEvaluator.parse(row.rrule) == null

@Composable
private fun reminderTimeSummary(row: ReminderEntity, zone: ZoneId): String {
    val atMs = row.atMs
    val repeat = row.repeatEnum()
    if (atMs == null) return stringResource(reminderRepeatRes(repeat))
    if (!repeat.isTimeRepeat) return formatReminderDateTime(atMs, zone)
    val time = formatReminderTime(atMs, zone)
    return when (repeat) {
        ReminderRepeat.DAILY -> joinParts(stringResource(reminderRepeatRes(repeat)), time)
        ReminderRepeat.WEEKDAYS -> joinParts(stringResource(reminderRepeatRes(repeat)), time)
        ReminderRepeat.WEEKLY -> {
            val days = reminderWeekdayNames(row.daysMask)
            if (days.isEmpty()) {
                joinParts(stringResource(reminderRepeatRes(repeat)), time)
            } else {
                joinParts(stringResource(reminderRepeatRes(repeat)), days, time)
            }
        }
        ReminderRepeat.MONTHLY -> stringResource(
            R.string.assistant_v3_reminders_ui_summary_monthly,
            Instant.ofEpochMilli(atMs).atZone(zone).dayOfMonth,
            time,
        )
        ReminderRepeat.YEARLY -> stringResource(
            R.string.assistant_v3_reminders_ui_summary_yearly,
            formatReminderDate(atMs, zone),
            time,
        )
        else -> stringResource(reminderRepeatRes(repeat))
    }
}

@Composable
private fun reminderCarPlaceSummary(row: ReminderEntity, kind: ReminderKind): String {
    val parts = mutableListOf<String>()
    when (kind) {
        ReminderKind.ARRIVE, ReminderKind.LEAVE -> {
            parts += stringResource(reminderKindRes(kind))
            val place = reminderPlaceName(row.label)
            if (place.isNotEmpty()) parts += place
            val radius = row.radiusM
            if (radius != null) parts += stringResource(R.string.assistant_v3_reminders_ui_summary_distance, radius)
        }
        ReminderKind.BATTERY_BELOW ->
            parts += stringResource(R.string.assistant_v3_reminders_ui_summary_battery_below, row.value ?: 0)
        ReminderKind.ODOMETER ->
            parts += stringResource(R.string.assistant_v3_reminders_ui_summary_odometer, row.value ?: 0)
        else -> parts += stringResource(reminderKindRes(kind))
    }
    if (row.daysMask != 0) {
        val days = reminderWeekdayNames(row.daysMask)
        if (days.isNotEmpty()) parts += days
    }
    if (row.repeatEnum() == ReminderRepeat.EVERY_TIME) {
        parts += stringResource(R.string.assistant_v3_reminders_repeat_every_time)
    }
    return parts.joinToString(", ")
}

/** Formats the reminder's wall time as a short date and 24-hour time in [zone] and the user's locale. */
internal fun formatReminderDateTime(ms: Long, zone: ZoneId): String =
    formatter(DATE_TIME_PATTERN).format(Instant.ofEpochMilli(ms).atZone(zone))

/** Formats only the time of day of [ms] in [zone]. */
internal fun formatReminderTime(ms: Long, zone: ZoneId): String =
    formatter(TIME_PATTERN).format(Instant.ofEpochMilli(ms).atZone(zone))

/** Formats only the date of [ms] in [zone], without the year. */
internal fun formatReminderDate(ms: Long, zone: ZoneId): String =
    formatter(DATE_PATTERN).format(Instant.ofEpochMilli(ms).atZone(zone))

/**
 * Formats the edit draft's ISO date (`uuuu-MM-dd`) with its weekday, e.g. `Thu 24 Dec 2026`.
 * Text that is not a valid date is returned unchanged so the stepper never shows an empty label.
 */
internal fun formatReminderDraftDate(dateText: String): String {
    val date = runCatching { LocalDate.parse(dateText.trim()) }.getOrNull() ?: return dateText
    return formatter(DRAFT_DATE_PATTERN).format(date)
}

private fun formatter(pattern: String): DateTimeFormatter =
    DateTimeFormatter.ofPattern(pattern, Locale.getDefault())

private fun joinParts(vararg parts: String): String = parts.filter { it.isNotEmpty() }.joinToString(", ")
