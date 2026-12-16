package com.bydmate.app.agent.poi

import com.bydmate.app.R
import com.bydmate.app.agent.place.OpeningHoursDisplay
import com.bydmate.app.util.AppStrings
import java.util.Locale

/**
 * Localized display templates for [PoiPresentation]'s choice overlay.
 *
 * The POI pack keeps labels, hints and the result JSON's `hours` array in stable raw form for the
 * model; only the overlay title and option details use these app-language strings.
 *
 * @property titles choice-overlay title for every [PoiKind].
 * @property todayHoursFormat `%1$s` positional placeholder for localized today's hours.
 * @property closed localized label replacing the raw closed-hours token.
 * @property alwaysOpen localized label replacing the raw always-open token.
 * @property detourTrafficFormat `%1$s` placeholder for a measured detour duration.
 * @property detourEstimateFormat `%1$s` placeholder for an estimated detour distance.
 * @property underMinute duration label for a measured detour under one minute.
 * @property minutesFormat `%1$d` placeholder for a whole number of minutes.
 * @property metersFormat `%1$d` placeholder for a distance in metres.
 * @property kilometersFormat `%1$s` placeholder for a one-decimal kilometre value.
 */
internal data class PoiDisplayWords(
    val titles: Map<PoiKind, String>,
    val todayHoursFormat: String,
    val closed: String,
    val alwaysOpen: String,
    val detourTrafficFormat: String,
    val detourEstimateFormat: String,
    val underMinute: String,
    val minutesFormat: String,
    val metersFormat: String,
    val kilometersFormat: String,
) {
    /** Localizes today's raw hours status tokens and wraps them with [todayHoursFormat]. */
    fun todayDetail(hours: String): String {
        val localized = OpeningHoursDisplay.localize(hours, closed, alwaysOpen)
        return String.format(Locale.getDefault(), todayHoursFormat, localized)
    }

    /** Formats the overlay detour for [poi], using the measured duration when available. */
    fun detourDetail(poi: RankedPoi, basis: DetourBasis): String {
        val seconds = poi.detourSeconds
        return if (basis == DetourBasis.TRAFFIC_AWARE && seconds != null) {
            String.format(Locale.getDefault(), detourTrafficFormat, formatDuration(seconds))
        } else {
            String.format(Locale.getDefault(), detourEstimateFormat, formatDistance(poi.detourMeters))
        }
    }

    private fun formatDuration(seconds: Int): String {
        if (seconds < MINUTE_SECONDS) return underMinute
        val minutes = (seconds / MINUTE_SECONDS).coerceAtLeast(1)
        return String.format(Locale.getDefault(), minutesFormat, minutes)
    }

    private fun formatDistance(meters: Int): String {
        if (meters < 1_000) return String.format(Locale.getDefault(), metersFormat, meters)
        val kilometers = String.format(Locale.getDefault(), "%.1f", meters / 1_000.0)
        return String.format(Locale.getDefault(), kilometersFormat, kilometers)
    }

    private companion object {
        const val MINUTE_SECONDS = 60
    }
}

/** Resolves the POI display templates from the app-language resources. */
internal fun poiDisplayWords(strings: AppStrings): PoiDisplayWords = PoiDisplayWords(
    titles = mapOf(
        PoiKind.FUEL to strings.get(R.string.poi_choice_title_fuel),
        PoiKind.CHARGING to strings.get(R.string.poi_choice_title_charging),
        PoiKind.FOOD to strings.get(R.string.poi_choice_title_food),
        PoiKind.COFFEE to strings.get(R.string.poi_choice_title_coffee),
        PoiKind.PARKING to strings.get(R.string.poi_choice_title_parking),
        PoiKind.PHARMACY to strings.get(R.string.poi_choice_title_pharmacy),
        PoiKind.TOILET to strings.get(R.string.poi_choice_title_toilet),
        PoiKind.SUPERMARKET to strings.get(R.string.poi_choice_title_supermarket),
    ),
    todayHoursFormat = strings.get(R.string.place_choice_today_hours),
    closed = strings.get(R.string.card_place_closed),
    alwaysOpen = strings.get(R.string.card_place_open_24_7),
    detourTrafficFormat = strings.get(R.string.poi_choice_detour_traffic),
    detourEstimateFormat = strings.get(R.string.poi_choice_detour_estimate),
    underMinute = strings.get(R.string.card_place_less_minute),
    minutesFormat = strings.get(R.string.card_place_minutes),
    metersFormat = strings.get(R.string.card_place_meters),
    kilometersFormat = strings.get(R.string.card_place_km),
)
