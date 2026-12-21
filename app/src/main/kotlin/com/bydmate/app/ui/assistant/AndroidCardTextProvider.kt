package com.bydmate.app.ui.assistant

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.assistant.cards.CardTextProvider
import com.bydmate.app.util.appLanguageTag
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.util.localizedContext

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

/** Resolves the template strings of one shown card through the in-app language at call time. */
internal fun cardStrings(context: Context): CardStrings = CardStrings(
    closeDescription = context.appLocalizedContext().resources.getString(R.string.assistant_card_close),
)
