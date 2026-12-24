package com.bydmate.app.assistant.capabilities.reminders

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.DayOfWeek
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Localized labels of reminder kinds, repeats and weekdays for the Reminders tab of the
 * Automations screen (Section 4.5.9, P10-U4) and the reminder rows. Strings live in
 * `values/strings_v3_reminders.xml` (Russian) and `values-en/strings_v3_reminders.xml` (English).
 */
@Singleton
class ReminderLabels @Inject constructor(@ApplicationContext private val context: Context) {

    /** Localized label of a reminder trigger kind (`Time`, `Arrival`, ...). */
    fun kindLabel(kind: ReminderKind): String = context.getString(
        when (kind) {
            ReminderKind.TIME -> R.string.assistant_v3_reminders_kind_time
            ReminderKind.ARRIVE -> R.string.assistant_v3_reminders_kind_arrive
            ReminderKind.LEAVE -> R.string.assistant_v3_reminders_kind_leave
            ReminderKind.CAR_START -> R.string.assistant_v3_reminders_kind_car_start
            ReminderKind.PARK -> R.string.assistant_v3_reminders_kind_park
            ReminderKind.BATTERY_BELOW -> R.string.assistant_v3_reminders_kind_battery_below
            ReminderKind.ODOMETER -> R.string.assistant_v3_reminders_kind_odometer
        },
    )

    /** Localized label of a repeat rule (`Once`, `Every time`, `Daily`, ...). */
    fun repeatLabel(repeat: ReminderRepeat): String = context.getString(
        when (repeat) {
            ReminderRepeat.ONCE -> R.string.assistant_v3_reminders_repeat_once
            ReminderRepeat.EVERY_TIME -> R.string.assistant_v3_reminders_repeat_every_time
            ReminderRepeat.DAILY -> R.string.assistant_v3_reminders_repeat_daily
            ReminderRepeat.WEEKDAYS -> R.string.assistant_v3_reminders_repeat_weekdays
            ReminderRepeat.WEEKLY -> R.string.assistant_v3_reminders_repeat_weekly
            ReminderRepeat.MONTHLY -> R.string.assistant_v3_reminders_repeat_monthly
            ReminderRepeat.YEARLY -> R.string.assistant_v3_reminders_repeat_yearly
        },
    )

    /** Localized two-letter label of [day] (`Mon` .. `Sun`). */
    fun weekdayLabel(day: DayOfWeek): String = context.getString(
        when (day) {
            DayOfWeek.MONDAY -> R.string.assistant_v3_reminders_weekday_mon
            DayOfWeek.TUESDAY -> R.string.assistant_v3_reminders_weekday_tue
            DayOfWeek.WEDNESDAY -> R.string.assistant_v3_reminders_weekday_wed
            DayOfWeek.THURSDAY -> R.string.assistant_v3_reminders_weekday_thu
            DayOfWeek.FRIDAY -> R.string.assistant_v3_reminders_weekday_fri
            DayOfWeek.SATURDAY -> R.string.assistant_v3_reminders_weekday_sat
            DayOfWeek.SUNDAY -> R.string.assistant_v3_reminders_weekday_sun
        },
    )

    /** Localized weekday labels selected by [daysMask], Monday first; empty for a zero mask. */
    fun weekdayLabels(daysMask: Int): List<String> =
        DayOfWeek.entries.filter { (daysMask and RecurrenceEvaluator.weekdayBit(it)) != 0 }.map(::weekdayLabel)

    /** Localized `where` label of a time reminder ("Phone calendar"). */
    fun phoneCalendarLabel(): String = context.getString(R.string.assistant_v3_reminders_where_phone_calendar)

    /** Localized label of a time reminder stored car-only while the phone is unreachable. */
    fun carOnlyLabel(): String = context.getString(R.string.assistant_v3_reminders_where_car_only)

    /** Localized label of a pending phone-calendar reminder waiting for the link. */
    fun pendingCalendarLabel(): String = context.getString(R.string.assistant_v3_reminders_state_pending_calendar)

    /** Lowercased localized weekday name list joined for display; empty for a zero mask. */
    fun weekdaySummary(daysMask: Int, separator: String = ", "): String =
        weekdayLabels(daysMask).joinToString(separator).lowercase(Locale.getDefault())
}
