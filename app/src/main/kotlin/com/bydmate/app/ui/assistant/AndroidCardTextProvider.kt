package com.bydmate.app.ui.assistant

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.assistant.cards.CardTextProvider
import com.bydmate.app.util.appLanguageTag
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.util.localizedContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.TextStyle
import java.util.Locale

/**
 * Resource-backed [CardTextProvider] for the in-app language (Sections 4.11, 4.16).
 *
 * Every call resolves against the app's selected language: the localized [Resources] for the
 * current language tag are reused across the calls of a card build and re-resolved whenever the
 * tag changes, so a language switch in Settings applies to the next card without restarting.
 * The class is safe to share across threads: the tag/resources pair is one immutable object
 * published through a single `@Volatile` reference.
 * This is the production implementation the entity factory and default-card policy should receive.
 */
@Suppress("TooManyFunctions") // one override per CardTextProvider template string
class AndroidCardTextProvider(private val context: Context) : CardTextProvider {

    override fun locale(): Locale = appLocale()

    override fun busyLabel(): String = text(R.string.assistant_v3_card_busy)

    override fun eventRepeatLabel(label: String): String {
        REPEAT_EVERY_RE.matchEntire(label)?.let { match ->
            val interval = match.groupValues[1].toInt()
            val plural = when (match.groupValues[2]) {
                "days" -> R.plurals.assistant_v3_card_repeat_every_days
                "weeks" -> R.plurals.assistant_v3_card_repeat_every_weeks
                "months" -> R.plurals.assistant_v3_card_repeat_every_months
                else -> R.plurals.assistant_v3_card_repeat_every_years
            }
            return resources().getQuantityString(plural, interval, interval)
        }
        return when (label) {
            "daily" -> text(R.string.assistant_v3_card_repeat_daily)
            "weekdays" -> text(R.string.assistant_v3_card_repeat_weekdays)
            "weekly" -> text(R.string.assistant_v3_card_repeat_weekly)
            "monthly" -> text(R.string.assistant_v3_card_repeat_monthly)
            "yearly" -> text(R.string.assistant_v3_card_repeat_yearly)
            "repeating" -> text(R.string.assistant_v3_card_repeat_unknown)
            else -> label
        }
    }

    override fun eventSeriesEnds(day: String): String = text(R.string.assistant_v3_card_event_series_ends, day)

    override fun whichOneTitle(): String = text(R.string.assistant_card_list_which_one)

    override fun navigateButton(): String = text(R.string.assistant_card_action_navigate)

    override fun addStopButton(): String = text(R.string.assistant_card_action_add_stop)

    override fun callButton(numberLabel: String?): String {
        val label = numberLabel?.trim()
        return if (label.isNullOrEmpty()) {
            text(R.string.assistant_card_action_call)
        } else {
            text(R.string.assistant_card_action_call_number, label)
        }
    }

    override fun openUntil(time: String): String = text(R.string.assistant_card_open_until, time)

    override fun opensAt(time: String): String = text(R.string.assistant_card_opens_at, time)

    override fun openNow(): String = text(R.string.assistant_card_open_now)

    override fun closed(): String = text(R.string.assistant_card_closed)

    override fun distance(kilometers: String): String = text(R.string.assistant_card_distance_km, kilometers)

    override fun travelTime(minutes: String): String = text(R.string.assistant_card_travel_min, minutes)

    override fun weatherTitle(location: String): String =
        if (location.isBlank()) {
            text(R.string.assistant_card_weather_title)
        } else {
            text(R.string.assistant_card_weather_title_at, location)
        }

    override fun weatherPrimary(temperature: String, condition: String): String =
        if (condition.isBlank()) {
            text(R.string.assistant_card_weather_temp, temperature)
        } else {
            text(R.string.assistant_card_weather_temp_condition, temperature, condition)
        }

    override fun feelsLike(temperature: String): String =
        text(R.string.assistant_card_weather_feels, temperature)

    override fun wind(speed: String): String = text(R.string.assistant_card_weather_wind, speed)

    override fun rainChance(percent: String): String = text(R.string.assistant_card_weather_rain, percent)

    override fun humidity(percent: String): String = text(R.string.assistant_card_weather_humidity, percent)

    override fun chargerPower(kilowatts: String): String =
        text(R.string.assistant_card_charger_power, kilowatts)

    override fun freeConnectors(count: String): String = text(R.string.assistant_card_charger_free, count)

    override fun routeTitle(): String = text(R.string.assistant_card_route_title)

    override fun eta(time: String): String = text(R.string.assistant_card_eta, time)

    override fun nextManeuver(maneuver: String): String = text(R.string.assistant_card_next_maneuver, maneuver)

    override fun stops(names: String): String = text(R.string.assistant_card_stops, names)

    override fun arrivalBattery(percent: String): String = text(R.string.assistant_card_arrival_battery, percent)

    override fun confirmationCallTitle(name: String): String =
        text(R.string.assistant_card_confirm_call_title, name.trim())

    override fun confirmationGenericTitle(name: String): String =
        text(R.string.assistant_card_confirm_generic_title, name.trim())

    override fun confirmationTarget(name: String, numberLabel: String?, number: String): String {
        val label = numberLabel?.trim().orEmpty()
        return if (label.isEmpty()) {
            text(R.string.assistant_card_confirm_target, name, number)
        } else {
            text3(R.string.assistant_card_confirm_target_labeled, name, label, number)
        }
    }

    override fun confirmationCancel(): String = text(R.string.assistant_card_confirm_cancel)

    override fun confirmationConfirm(): String = text(R.string.assistant_card_confirm_button)

    override fun confirmationVehicleTitle(subject: String): String =
        text(R.string.assistant_card_confirm_vehicle_title, subject.trim())

    override fun confirmationVehicleSubject(command: String, value: String?): String {
        val id = command.trim()
        val subject = when (id) {
            "doors_unlock" -> text(R.string.assistant_card_confirm_cmd_doors_unlock)
            "trunk_open" -> text(R.string.assistant_card_confirm_cmd_trunk_open)
            "front_trunk_open" -> text(R.string.assistant_card_confirm_cmd_front_trunk_open)
            "sentry" -> if (value?.trim().equals("off", ignoreCase = true)) {
                text(R.string.assistant_card_confirm_cmd_sentry_off)
            } else {
                null
            }
            else -> null
        }
        return subject ?: super<CardTextProvider>.confirmationVehicleSubject(command, value)
    }

    override fun confirmationVehicleButton(): String = text(R.string.assistant_card_confirm_vehicle_button)

    override fun confirmationForgetTitle(): String = text(R.string.assistant_card_confirm_forget_title)

    override fun confirmationForgetButton(): String = text(R.string.assistant_card_confirm_forget_button)

    override fun batteryCardTitle(): String = text(R.string.assistant_card_battery_title)

    override fun batteryChargeLabel(): String = text(R.string.assistant_card_battery_charge)

    override fun batteryChargeUnit(): String = text(R.string.assistant_card_battery_charge_unit)

    override fun batteryRangeLabel(): String = text(R.string.assistant_card_battery_range)

    override fun batteryRangeUnit(): String = text(R.string.assistant_card_battery_range_unit)

    override fun batteryFindChargerButton(): String = text(R.string.assistant_card_battery_find_charger)

    override fun batteryFindChargerSay(): String = text(R.string.assistant_card_battery_find_charger_say)

    override fun callNamedButton(name: String): String = text(R.string.assistant_v3_card_call_name, name.trim())

    override fun eventWhenLine(day: String, timeRange: String): String =
        text(R.string.assistant_v3_card_event_when, day, timeRange)

    override fun eventAllDayLine(day: String): String = text(R.string.assistant_v3_card_event_all_day, day)

    override fun onlineLabel(): String = text(R.string.assistant_v3_card_online)

    override fun leaveLine(leaveTime: String, travel: String?): String {
        val duration = travel?.trim().orEmpty()
        return if (duration.isEmpty()) {
            text(R.string.assistant_v3_card_leave, leaveTime)
        } else {
            text(R.string.assistant_v3_card_leave_line, leaveTime, duration)
        }
    }

    override fun leaveShort(leaveTime: String): String = text(R.string.assistant_v3_card_leave_short, leaveTime)

    override fun eventRowName(time: String, title: String): String =
        text(R.string.assistant_v3_card_event_row_name, time, title)

    override fun reminderTitle(): String = text(R.string.assistant_v3_card_reminder_title)

    override fun reminderDoneButton(): String = text(R.string.assistant_v3_card_reminder_done)

    override fun reminderLaterButton(): String = text(R.string.assistant_v3_card_reminder_later)

    override fun reminderDeleteButton(): String = text(R.string.assistant_v3_card_reminder_delete)

    override fun messageRowName(sender: String, app: String): String =
        text(R.string.assistant_v3_card_message_row_name, sender, app)

    override fun messageRowSecondary(count: Int, time: String): String =
        resources().getQuantityString(R.plurals.assistant_v3_card_messages_new, count, count, time)

    override fun messageAppLabel(): String = text(R.string.assistant_v3_card_message_app_label)

    override fun messageNewLabel(): String = text(R.string.assistant_v3_card_message_new_label)

    override fun messagePlayButton(): String = text(R.string.assistant_v3_card_message_play)

    override fun messagePlaySay(sender: String): String =
        text(R.string.assistant_v3_card_message_play_say, sender.trim())

    override fun messageReplyButton(): String = text(R.string.assistant_v3_card_message_reply)

    override fun messageReplySay(sender: String): String =
        text(R.string.assistant_v3_card_message_reply_say, sender.trim())

    override fun agendaTitle(): String = text(R.string.assistant_v3_card_agenda_title)

    override fun callsTitle(): String = text(R.string.assistant_v3_card_calls_title)

    override fun messagesTitle(): String = text(R.string.assistant_v3_card_messages_title)

    override fun remindersTitle(): String = text(R.string.assistant_v3_card_reminders_title)

    override fun callTypeMissed(): String = text(R.string.assistant_v3_card_call_type_missed)

    override fun callTypeIncoming(): String = text(R.string.assistant_v3_card_call_type_incoming)

    override fun callTypeOutgoing(): String = text(R.string.assistant_v3_card_call_type_outgoing)

    override fun callCount(count: Int): String = text(R.string.assistant_v3_card_call_count, count.toString())

    override fun eventChangedWhen(from: String, to: String): String =
        text(R.string.assistant_v3_card_when_from_to, from, to)

    override fun eventRenameTo(title: String): String = text(R.string.assistant_v3_card_event_rename, title)

    override fun eventRemoveLocation(): String = text(R.string.assistant_v3_card_event_remove_location)

    override fun eventLocation(location: String): String = text(R.string.assistant_v3_card_event_location, location)

    override fun eventStopRepeating(): String = text(R.string.assistant_v3_card_event_stop_repeat)

    override fun eventRepeat(repeat: String): String = text(R.string.assistant_v3_card_event_repeat, repeat)

    override fun eventNoRepeat(): String = text(R.string.assistant_v3_card_event_no_repeat)

    override fun eventRepeats(repeat: String): String = text(R.string.assistant_v3_card_event_repeats, repeat)

    override fun eventWholeSeries(repeat: String): String =
        text(R.string.assistant_v3_card_event_whole_series, repeat)

    override fun eventMayChangePastDays(): String = text(R.string.assistant_v3_card_event_past_days)

    override fun eventOnlyOneOfSeries(repeat: String): String =
        text(R.string.assistant_v3_card_event_one_of_series, repeat)

    override fun reminderTriggerDisplay(trigger: String): String {
        val raw = trigger.trim()
        if (raw.isEmpty()) return raw
        return localizedTrigger(raw) ?: raw.replaceFirstChar { char ->
            if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
        }
    }

    override fun reminderWhereDisplay(where: String): String {
        val raw = where.trim()
        return when (raw.lowercase(Locale.ROOT)) {
            "phone calendar" -> text(R.string.assistant_v3_card_reminder_where_phone_calendar)
            "car only" -> text(R.string.assistant_v3_card_reminder_where_car_only)
            else -> placeName(raw)
        }
    }

    /**
     * The app-language word for a neutral place label the reminders code stored instead of phone
     * text, as the Reminders tab shows it; any other place name as it is.
     */
    private fun placeName(label: String): String = when (val name = label.trim()) {
        APPOINTMENT_ROUTE_LABEL -> text(R.string.assistant_v3_reminders_ui_place_appointment)
        DESTINATION_ROUTE_LABEL -> text(R.string.assistant_v3_reminders_ui_place_destination)
        else -> name
    }

    private fun localizedTrigger(raw: String): String? {
        val locale = appLocale()
        val lower = raw.lowercase(Locale.ROOT)
        when {
            lower == "when the car starts" -> return text(R.string.assistant_v3_card_reminder_car_starts)
            lower == "when parked" -> return text(R.string.assistant_v3_card_reminder_parked)
            lower == "arriving at the place" -> return text(R.string.assistant_v3_card_reminder_arriving_place)
            lower == "arriving home" -> return text(R.string.assistant_v3_card_reminder_arriving_home)
            lower == "arriving at work" -> return text(R.string.assistant_v3_card_reminder_arriving_work)
            lower == "leaving the place" -> return text(R.string.assistant_v3_card_reminder_leaving_place)
        }
        BATTERY_BELOW_RE.matchEntire(lower)?.let { match ->
            return text(R.string.assistant_v3_card_reminder_battery_below, match.groupValues[1])
        }
        AT_KM_RE.matchEntire(lower)?.let { match ->
            return text(R.string.assistant_v3_card_reminder_at_km, match.groupValues[1])
        }
        ARRIVING_AT_RE.matchEntire(raw)?.let { match ->
            return text(R.string.assistant_v3_card_reminder_arriving_label, placeName(match.groupValues[1]))
        }
        LEAVING_RE.matchEntire(raw)?.let { match ->
            return text(R.string.assistant_v3_card_reminder_leaving_label, placeName(match.groupValues[1]))
        }
        localizeTimeTrigger(raw, locale)?.let { return it }
        return localizeWeekdayTrigger(raw, locale)
    }

    private fun localizeTimeTrigger(raw: String, locale: Locale): String? {
        val lower = raw.lowercase(Locale.ROOT)
        prefixedTimeLabel(raw, lower)?.let { return it }
        MONTHLY_RE.matchEntire(raw)?.let { match ->
            return text(
                R.string.assistant_v3_card_reminder_every_month,
                match.groupValues[1],
                match.groupValues[2],
            )
        }
        YEARLY_RE.matchEntire(raw)?.let { match ->
            val dayMonth = localizedDayMonth(match.groupValues[1], match.groupValues[2], locale) ?: return null
            return text(R.string.assistant_v3_card_reminder_every_year, dayMonth, match.groupValues[3])
        }
        WEEKDAY_DATE_RE.matchEntire(raw)?.let { match ->
            val weekday = localizeWeekday(match.groupValues[1], short = true, locale) ?: return null
            return text(R.string.assistant_v3_card_reminder_weekday, weekday, match.groupValues[2])
        }
        DATE_RE.matchEntire(raw)?.let { match ->
            val dayMonth = localizedDayMonth(match.groupValues[1], match.groupValues[2], locale) ?: return null
            return text(R.string.assistant_v3_card_reminder_date, dayMonth, match.groupValues[3])
        }
        return null
    }

    /** The localized time for a `today | tomorrow | every day | weekdays HH:MM` trigger, else null. */
    private fun prefixedTimeLabel(raw: String, lower: String): String? {
        val prefixes = listOf(
            "today " to R.string.assistant_v3_card_reminder_today,
            "tomorrow " to R.string.assistant_v3_card_reminder_tomorrow,
            "every day " to R.string.assistant_v3_card_reminder_every_day,
            "weekdays " to R.string.assistant_v3_card_reminder_weekdays,
        )
        val (prefix, labelRes) = prefixes.firstOrNull { (prefix, _) -> lower.startsWith(prefix) } ?: return null
        val time = raw.substring(prefix.length).trim()
        return if (TIME_RE.matches(time)) text(labelRes, time) else null
    }

    private fun localizeWeekdayTrigger(raw: String, locale: Locale): String? {
        val match = EVERY_WEEKDAY_RE.matchEntire(raw) ?: return null
        val time = match.groupValues[2]
        val names = match.groupValues[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return null
        val localized = names.map { name ->
            localizeWeekday(name, short = names.size > 1 || name.length <= 3, locale) ?: return null
        }
        return text(R.string.assistant_v3_card_reminder_every_weekday, localized.joinToString(", "), time)
    }

    private fun localizeWeekday(name: String, short: Boolean, locale: Locale): String? {
        val pattern = if (short) "EEE" else "EEEE"
        val parser = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(pattern)
            .toFormatter(Locale.ENGLISH)
        val day = runCatching { DayOfWeek.from(parser.parse(name)) }.getOrNull() ?: return null
        val style = if (short) TextStyle.SHORT else TextStyle.FULL
        return day.getDisplayName(style, locale)
    }

    private fun localizedDayMonth(day: String, month: String, locale: Locale): String? {
        val parser = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("uuuu d MMM")
            .toFormatter(Locale.ENGLISH)
        val date = runCatching { LocalDate.parse("2000 $day $month", parser) }.getOrNull() ?: return null
        return DateTimeFormatter.ofPattern("d MMM", locale).format(date)
    }

    private fun appLocale(): Locale =
        Locale.forLanguageTag(context.appLanguageTag().ifBlank { "en" })

    /** Language tag and its localized resources, kept together so a reader never sees them torn. */
    private class Localized(val tag: String, val resources: Resources)

    @Volatile
    private var cached: Localized? = null

    /**
     * Returns the localized [Resources] for the current app language tag. Re-resolves when the tag
     * changed; concurrent callers always observe a consistent tag/resources pair.
     */
    private fun resources(): Resources {
        val tag = context.appLanguageTag()
        val current = cached
        if (current != null && current.tag == tag) return current.resources
        val resolved = Localized(tag, context.localizedContext(tag).resources)
        cached = resolved
        return resolved.resources
    }

    private fun text(@StringRes id: Int): String = resources().getString(id)

    private fun text(@StringRes id: Int, arg: String): String = resources().getString(id, arg)

    private fun text(@StringRes id: Int, first: String, second: String): String =
        resources().getString(id, first, second)

    private fun text3(@StringRes id: Int, first: String, second: String, third: String): String =
        resources().getString(id, first, second, third)
}

private val REPEAT_EVERY_RE = Regex("""^every (\d{1,4}) (days|weeks|months|years)$""")
private val TIME_RE = Regex("""^\d{1,2}:\d{2}$""")
private val MONTHLY_RE = Regex("""^every month on day (\d{1,2}) (\d{1,2}:\d{2})$""", RegexOption.IGNORE_CASE)
private val YEARLY_RE = Regex("""^every year on (\d{1,2}) ([A-Za-z]{3,}) (\d{1,2}:\d{2})$""", RegexOption.IGNORE_CASE)
private val EVERY_WEEKDAY_RE = Regex("""^every ([A-Za-z, ]+?) (\d{1,2}:\d{2})$""", RegexOption.IGNORE_CASE)
private val WEEKDAY_DATE_RE = Regex("""^([A-Za-z]{3}) (\d{1,2}:\d{2})$""")
private val DATE_RE = Regex("""^(\d{1,2}) ([A-Za-z]{3,}) (\d{1,2}:\d{2})$""")
private val BATTERY_BELOW_RE = Regex("""^battery below (\d+)%$""")
private val AT_KM_RE = Regex("""^at (\d+) km$""")
private val ARRIVING_AT_RE = Regex("""^arriving at (.+)$""", RegexOption.IGNORE_CASE)
private val LEAVING_RE = Regex("""^leaving (.+)$""", RegexOption.IGNORE_CASE)

/** Resolves the template strings of one shown card through the in-app language at call time. */
internal fun cardStrings(context: Context): CardStrings = CardStrings(
    closeDescription = context.appLocalizedContext().resources.getString(R.string.assistant_card_close),
)
