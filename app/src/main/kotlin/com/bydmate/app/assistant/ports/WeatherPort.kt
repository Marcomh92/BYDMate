package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.entities.Entity

/** A weather request; both fields are optional and default to here and now. */
data class WeatherRequest(
    /** `here`, `destination`, `home`, `work` or a place name; null means here. */
    val where: String? = null,
    /** `now`, `today`, `tonight`, `tomorrow`, a weekday or a date; null means now. */
    val whenText: String? = null,
)

/**
 * A weather report for [location]: current conditions and the forecast days.
 * Condition text is in the driver's language (Section 4.12); [backend] names the source.
 */
data class WeatherReport(
    val location: String,
    val now: Entity.WeatherNow,
    val forecast: List<Entity.WeatherDay> = emptyList(),
    val backend: String,
)

/** Outcome of a weather request. */
sealed interface WeatherOutcome {
    data class Found(val report: WeatherReport) : WeatherOutcome

    data class Failure(val reason: PortFailure) : WeatherOutcome
}

/**
 * Weather now and forecast up to 7 days over the existing weather client (Section 4.7).
 * Implemented in P3-U5; until then the port is bound to an unavailable stub.
 */
interface WeatherPort {
    suspend fun report(request: WeatherRequest): WeatherOutcome
}
