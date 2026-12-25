package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.entities.Entity
import kotlin.math.abs

/** A weather request; all fields are optional and default to here and now. */
data class WeatherRequest(
    /** `here`, `destination`, `home`, `work` or a place name; null means here. */
    val where: String? = null,
    /** `now`, `today`, `tonight`, `tomorrow`, a weekday or a date; null means now. */
    val whenText: String? = null,
    /** Explicit latitude of the place; takes precedence over [where] when paired with [longitude]. */
    val latitude: Double? = null,
    /** Explicit longitude of the place; takes precedence over [where] when paired with [latitude]. */
    val longitude: Double? = null,
    /** Display name of the explicitly located place; blank lets the service resolve a saved name. */
    val locationName: String? = null,
    /**
     * Text a route stop without coordinates is routed by. A `destination` request geocodes it in
     * preference to [locationName], which is only the name the driver knows the stop by.
     */
    val routingText: String? = null,
)

/**
 * One hour of the location's hourly forecast (Open-Meteo).
 *
 * [time] is the local wall-clock hour returned with `timezone=auto`; [epochMs] is its UTC instant,
 * so an arrival time can be compared across time zones. Open-Meteo fixes one `utc_offset_seconds`
 * per response and does not adjust [time] for DST changes inside that window, so match arrival
 * times on [epochMs], never on [time]. Null fields mean the provider returned no value for that
 * hour.
 */
data class WeatherHour(
    /** Local ISO-8601 hour as returned by Open-Meteo, e.g. `2026-12-23T15:00`. */
    val time: String,
    /** UTC instant of [time] in epoch milliseconds. */
    val epochMs: Long,
    /** Air temperature in degrees Celsius. */
    val tempC: Double? = null,
    /** Precipitation total for the hour in millimetres. */
    val precipitationMm: Double? = null,
    /** Probability of precipitation in percent, when the provider gives it. */
    val precipitationChancePct: Int? = null,
    /** Raw WMO weather code, for the heavy rain, snow and thunderstorm checks. */
    val weatherCode: Int? = null,
    /** Condition text in the driver's language. */
    val text: String = "",
    /** Wind gusts in m/s (the 60 km/h threshold is about 16.67 m/s). */
    val gustMs: Double? = null,
)

/** Selection helpers over a [WeatherReport]'s hourly series. */
object WeatherHours {
    private const val HOUR_MS = 3_600_000L

    /**
     * Returns the hours of [hourly] within `windowMs` of [atEpochMs], in time order.
     * With the one-hour default a mid-hour arrival gets the arrival hour and the following hour;
     * an arrival exactly on the hour also gets the preceding hour. Empty when no hourly data
     * covers that time.
     */
    fun around(
        hourly: List<WeatherHour>,
        atEpochMs: Long,
        windowMs: Long = HOUR_MS,
    ): List<WeatherHour> =
        hourly.filter { abs(it.epochMs - atEpochMs) <= windowMs }.sortedBy { it.epochMs }
}

/**
 * A weather report for [location]: current conditions, the forecast days and the additive hourly
 * series. Condition text is in the driver's language (Section 4.12); [backend] names the source.
 * [hourly] is the location's three-day series, independent of the requested `when`.
 */
data class WeatherReport(
    val location: String,
    val now: Entity.WeatherNow,
    val forecast: List<Entity.WeatherDay> = emptyList(),
    val backend: String,
    val hourly: List<WeatherHour> = emptyList(),
)

/** Outcome of a weather request. */
sealed interface WeatherOutcome {
    data class Found(val report: WeatherReport) : WeatherOutcome

    data class Failure(val reason: PortFailure) : WeatherOutcome
}

/**
 * Weather now and forecast up to 7 days over the existing weather client (Section 4.7), plus the
 * hourly series that the briefing's notable changes (Section 4.9.1) and the destination weather
 * around an arrival hour (Section 4.9.4) read. Implemented by `WeatherService`.
 */
interface WeatherPort {
    suspend fun report(request: WeatherRequest): WeatherOutcome
}
