package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import java.io.InterruptedIOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dependencies of [WeatherService], bundled so the service constructor stays short; Hilt injects
 * it through its `@Inject` constructor (`di/AssistantPortsModule.kt` supplies `LocationPort`,
 * `RouteStatusPort`, `MemoryPort` and `SavedPlacesPort`).
 */
data class WeatherSources @Inject constructor(
    val weatherClient: WeatherClient,
    val location: LocationPort,
    val routeStatus: RouteStatusPort,
    val memory: MemoryPort,
    val savedPlaces: SavedPlacesPort,
    val placeRepository: PlaceRepository,
    val assistantSettings: AssistantSettings,
)

/**
 * [WeatherPort] over [WeatherClient], the car's location and the saved place memory
 * (Section 4.7; the `get_weather` tool registers the returned report as a weather entity).
 *
 * `where` resolves `here` (default), `destination` (the active route's destination, or the route's
 * current target when the navigator hides the destination), `home`, `work` or a place name through
 * the memory slots, saved places and the geocoder. An explicit [WeatherRequest.latitude] and
 * [WeatherRequest.longitude] pair takes precedence and skips geocoding, using
 * [WeatherRequest.locationName] as the report's place unless it is a bare country name or a
 * neutral route label. A `destination` request without coordinates that names a stop geocodes its
 * [WeatherRequest.routingText], else its [WeatherRequest.locationName], so a stop of a route never
 * gets the final destination's weather. Neutral route labels are never geocoded.
 * A `destination` request with neither a destination nor a current target fails with
 * [PortFailure.DESTINATION_UNKNOWN]; with no active route it fails with [PortFailure.NO_ROUTE].
 * Its label candidates try the full label, then the address tail when it is not a bare country
 * name, and never geocode a bare country name such as "Netherlands". A location with no saved
 * Place around it is named `here` rather than left blank. `when` narrows the returned forecast to
 * the asked day; an unknown day or unrecognised `when` text fails with [PortFailure.NOT_FOUND]
 * instead of returning another day's weather. The hourly series is passed through unfiltered on
 * [WeatherReport.hourly].
 */
@Singleton
class WeatherService @Inject constructor(
    private val sources: WeatherSources,
) : WeatherPort {
    /** Test seam: wall clock that anchors `tomorrow` and weekday names. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private sealed interface LocationResult {
        data class Resolved(val lat: Double, val lon: Double, val name: String) : LocationResult
        data class Failed(val reason: PortFailure) : LocationResult
    }

    override suspend fun report(request: WeatherRequest): WeatherOutcome {
        val language = sources.assistantSettings.voiceLanguage()
        val explicitLat = request.latitude
        val explicitLon = request.longitude
        val resolved = if (explicitLat != null && explicitLon != null) {
            val name = request.locationName?.trim().orEmpty()
                .takeUnless { isBareCountry(it) || it in NEUTRAL_ROUTE_LABELS }
                .orEmpty()
            LocationResult.Resolved(explicitLat, explicitLon, name)
        } else {
            resolveRequestedLocation(request, language)
        }
        val target = when (resolved) {
            is LocationResult.Failed -> return WeatherOutcome.Failure(resolved.reason)
            is LocationResult.Resolved -> resolved
        }
        val forecastJson = sources.weatherClient.forecast(target.lat, target.lon, language)
            .getOrElse { return WeatherOutcome.Failure(WeatherErrors.map(it)) }
        val parsed = WeatherJson.parse(forecastJson) ?: return WeatherOutcome.Failure(PortFailure.FAILED)
        val forecast = WeatherTime.filter(parsed.days, request.whenText, nowMs())
            ?: return WeatherOutcome.Failure(PortFailure.NOT_FOUND)
        val locationName = target.name.ifBlank { placeNameAt(target.lat, target.lon) ?: DEFAULT_LOCATION }
        return WeatherOutcome.Found(
            WeatherReport(
                location = locationName,
                now = parsed.now,
                forecast = forecast,
                backend = BACKEND,
                hourly = parsed.hourly,
            ),
        )
    }

    /** The point of [request], which carries no coordinates. */
    private suspend fun resolveRequestedLocation(request: WeatherRequest, language: VoiceLanguage): LocationResult {
        val where = request.where
        val whereKey = where?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        return when (whereKey) {
            null, WHERE_HERE -> resolveHere()
            WHERE_DESTINATION -> resolveStop(request, language) ?: resolveDestination(language)
            WHERE_HOME -> resolveHomeWork(LABEL_HOME, language)
            WHERE_WORK -> resolveHomeWork(LABEL_WORK, language)
            else -> geocode(where?.trim().orEmpty(), language)
        }
    }

    /**
     * The stop [request] names, by its routing text before its label; null when it names none. A
     * named stop never falls back to the route's final destination.
     */
    private suspend fun resolveStop(request: WeatherRequest, language: VoiceLanguage): LocationResult? {
        val names = listOfNotNull(request.routingText, request.locationName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (names.isEmpty()) return null
        val name = names.firstOrNull { it !in NEUTRAL_ROUTE_LABELS }
            ?: return LocationResult.Failed(PortFailure.NOT_FOUND)
        return geocodeLabel(name, language)
    }

    private suspend fun resolveHere(): LocationResult {
        return when (val outcome = sources.location.currentFix()) {
            is LocationOutcome.Failure -> LocationResult.Failed(outcome.reason)
            is LocationOutcome.Fix -> {
                val fix = outcome.fix
                LocationResult.Resolved(fix.lat, fix.lon, placeNameAt(fix.lat, fix.lon).orEmpty())
            }
        }
    }

    private suspend fun resolveDestination(language: VoiceLanguage): LocationResult {
        return when (val current = sources.routeStatus.current()) {
            is RouteStatusOutcome.Failure -> LocationResult.Failed(current.reason)
            RouteStatusOutcome.None -> LocationResult.Failed(PortFailure.NO_ROUTE)
            is RouteStatusOutcome.Active -> {
                // A hidden destination falls back to the honest current-target label, never to a
                // fabricated destination; neither known means the request cannot be answered.
                val route = current.route
                val destination = route.destination?.trim()?.takeIf { it.isNotEmpty() }
                val label = destination
                    ?: route.currentTarget?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return LocationResult.Failed(PortFailure.DESTINATION_UNKNOWN)
                val lat = route.destinationLat
                val lon = route.destinationLon
                if (destination != null && lat != null && lon != null) {
                    LocationResult.Resolved(lat, lon, label.takeUnless { it in NEUTRAL_ROUTE_LABELS }.orEmpty())
                } else {
                    // A neutral label such as "Appointment" names no place; the routing text does.
                    val query = route.destinationQuery?.trim()?.takeIf { it.isNotEmpty() }
                    geocodeLabel(if (label in NEUTRAL_ROUTE_LABELS && query != null) query else label, language)
                }
            }
        }
    }

    /** The first of [label]'s [destinationCandidates] that geocodes, else the last failure. */
    private suspend fun geocodeLabel(label: String, language: VoiceLanguage): LocationResult {
        var failure: LocationResult.Failed = LocationResult.Failed(PortFailure.NOT_FOUND)
        for (candidate in destinationCandidates(label)) {
            val outcome = geocode(candidate, language)
            if (outcome !is LocationResult.Failed) return outcome
            failure = outcome
        }
        return failure
    }

    private suspend fun resolveHomeWork(label: String, language: VoiceLanguage): LocationResult {
        return when (val outcome = sources.memory.placeSlot(label)) {
            is PlaceSlotOutcome.Failure -> LocationResult.Failed(outcome.reason)
            PlaceSlotOutcome.NotSet -> resolveSavedPlace(label, label)
            is PlaceSlotOutcome.Found -> {
                val slot = outcome.slot
                val lat = slot.lat
                val lon = slot.lon
                when {
                    lat != null && lon != null ->
                        LocationResult.Resolved(lat, lon, slot.address?.takeIf { it.isNotBlank() } ?: label)
                    slot.address.isNullOrBlank() -> resolveSavedPlace(label, label)
                    else -> geocode(slot.address.trim(), language)
                }
            }
        }
    }

    private suspend fun resolveSavedPlace(name: String, fallbackName: String?): LocationResult {
        return when (val outcome = sources.savedPlaces.findSavedPlace(name)) {
            is SavedPlaceOutcome.Found -> LocationResult.Resolved(
                outcome.place.lat,
                outcome.place.lon,
                outcome.place.name.ifBlank { fallbackName ?: name },
            )
            SavedPlaceOutcome.NotFound -> LocationResult.Failed(PortFailure.NOT_FOUND)
            is SavedPlaceOutcome.Failure -> LocationResult.Failed(outcome.reason)
        }
    }

    private suspend fun geocode(query: String, language: VoiceLanguage): LocationResult {
        if (query.isBlank()) return LocationResult.Failed(PortFailure.NO_LOCATION)
        val point = sources.weatherClient.geocode(query, language)
            .getOrElse { return LocationResult.Failed(WeatherErrors.map(it)) }
        return LocationResult.Resolved(point.lat, point.lon, point.name.ifBlank { query })
    }

    /** Open-Meteo has no reverse geocoding; the forecast is named after the saved Place we are in. */
    private suspend fun placeNameAt(lat: Double, lon: Double): String? =
        safeCallCancellable { sources.placeRepository.getAllSnapshot() }.getOrNull()
            ?.firstOrNull { PlaceGeometry.isInside(lat, lon, it.lat, it.lon, it.radiusM) }
            ?.name

    private companion object {
        const val BACKEND = "open_meteo"
        const val WHERE_HERE = "here"
        const val WHERE_DESTINATION = "destination"
        const val WHERE_HOME = "home"
        const val WHERE_WORK = "work"
        const val LABEL_HOME = "home"
        const val LABEL_WORK = "work"
        const val DEFAULT_LOCATION = "here"
    }
}

/** App-made route labels that name no place. */
private val NEUTRAL_ROUTE_LABELS = setOf(APPOINTMENT_ROUTE_LABEL, DESTINATION_ROUTE_LABEL)

/** English country names; a bare country is never geocoded as a destination. */
private val COUNTRY_NAMES: Set<String> = Locale.getISOCountries()
    .mapNotNull { code ->
        Locale("", code).getDisplayCountry(Locale.ENGLISH)
            .takeIf { it.isNotBlank() }
            ?.trim()
            ?.lowercase(Locale.ROOT)
    }
    .toSet()

/**
 * Geocoding candidates for a route label. The full label is tried first, then the old
 * address tail (after `·` and the last comma) when it is not a bare country name. Only
 * when that tail is missing or a bare country (the PRO-06 "Netherlands" fallback) are the
 * address without the trailing country and the label before `·` tried instead. Bare
 * country names are never candidates.
 */
private fun destinationCandidates(label: String): List<String> {
    val normalizedLabel = label.trim()
    val tail = normalizedLabel.substringAfterLast('\u00B7').substringAfterLast(',').trim()
    val validTail = tail.isNotEmpty() && tail != normalizedLabel && !isBareCountry(tail)
    val candidates = mutableListOf<String>()
    if (normalizedLabel.isNotEmpty() && !isBareCountry(normalizedLabel)) candidates += normalizedLabel
    if (validTail) {
        candidates += tail
    } else {
        val afterSeparator = normalizedLabel.substringAfter('\u00B7', "").trim()
        val address = afterSeparator.ifEmpty { normalizedLabel }
        val segments = address.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size >= 2 && isBareCountry(segments.last())) {
            candidates += segments.dropLast(1).joinToString(", ")
        }
        if (afterSeparator.isNotEmpty()) candidates += afterSeparator
        val beforeSeparator = normalizedLabel.substringBefore('\u00B7').trim()
        if (beforeSeparator.isNotEmpty()) candidates += beforeSeparator
    }
    return candidates
        .filter { it.isNotEmpty() && !isBareCountry(it) && it !in NEUTRAL_ROUTE_LABELS }
        .distinct()
}

private fun isBareCountry(text: String): Boolean {
    val normalized = normalizePlaceText(text)
    if (normalized.isEmpty()) return false
    return normalized in COUNTRY_NAMES
}

/** Maps [WeatherClient] failures to typed port failures. */
private object WeatherErrors {
    fun map(error: Throwable): PortFailure = when {
        error is WeatherClient.UserError -> PortFailure.NOT_FOUND
        error is WeatherClient.HttpError -> if (error.code == 404) PortFailure.NOT_FOUND else PortFailure.FAILED
        error is InterruptedIOException -> PortFailure.TIMEOUT
        else -> PortFailure.FAILED
    }
}

/** Turns the forecast JSON produced by [WeatherClient.forecast] into entity weather values. */
private object WeatherJson {
    data class Parsed(
        val now: Entity.WeatherNow,
        val days: List<Entity.WeatherDay>,
        val hourly: List<WeatherHour>,
    )

    fun parse(json: String): Parsed? {
        val root = safeCallCancellable { JSONObject(json) }.getOrNull() ?: return null
        val nowNode = root.optJSONObject("now") ?: return null
        val tempC = double(nowNode, "temp_c") ?: return null
        val days = parseDays(root.optJSONArray("days"))
        val hourly = parseHours(root.optJSONArray("hourly"))
        val now = Entity.WeatherNow(
            tempC = tempC,
            text = nowNode.optString("text"),
            feelsC = double(nowNode, "feels_c"),
            windMs = double(nowNode, "wind_ms"),
            humidityPct = int(nowNode, "humidity"),
            precipChancePct = int(nowNode, "precip_prob") ?: days.firstOrNull()?.precipChancePct,
        )
        return Parsed(now, days, hourly)
    }

    private fun parseDays(array: JSONArray?): List<Entity.WeatherDay> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index -> parseDay(array.optJSONObject(index)) }
    }

    private fun parseDay(node: JSONObject?): Entity.WeatherDay? {
        if (node == null) return null
        val date = node.optString("date").takeIf { it.isNotBlank() } ?: return null
        return Entity.WeatherDay(
            date = date,
            text = node.optString("text"),
            minC = double(node, "min_c"),
            maxC = double(node, "max_c"),
            precipChancePct = int(node, "precip_prob"),
        )
    }

    private fun parseHours(array: JSONArray?): List<WeatherHour> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index -> parseHour(array.optJSONObject(index)) }
    }

    /** An hour without a parsed local time or UTC instant cannot be matched to an arrival time. */
    private fun parseHour(node: JSONObject?): WeatherHour? {
        if (node == null) return null
        val time = node.optString("time").takeIf { it.isNotBlank() } ?: return null
        if (!node.has("epoch_ms") || node.isNull("epoch_ms")) return null
        val epochMs = node.optLong("epoch_ms").takeIf { it > 0L } ?: return null
        return WeatherHour(
            time = time,
            epochMs = epochMs,
            tempC = double(node, "temp_c"),
            precipitationMm = double(node, "precip_mm"),
            precipitationChancePct = int(node, "precip_prob"),
            weatherCode = int(node, "weather_code"),
            text = node.optString("text"),
            gustMs = double(node, "gust_ms"),
        )
    }

    private fun double(node: JSONObject, key: String): Double? {
        if (!node.has(key) || node.isNull(key)) return null
        return node.optDouble(key).takeIf { it.isFinite() }
    }

    private fun int(node: JSONObject, key: String): Int? {
        if (!node.has(key) || node.isNull(key)) return null
        return (node.opt(key) as? Number)?.toInt()
    }
}

/** Narrows a forecast to the day the driver asked for. */
private object WeatherTime {
    private const val DAY_MS = 24L * 3600_000L
    private val ISO_DAY = Regex("""\d{4}-\d{2}-\d{2}""")
    private val USE_FULL_FORECAST = setOf("now", "today", "tonight")
    private val WEEKDAYS = mapOf(
        "sunday" to Calendar.SUNDAY,
        "sun" to Calendar.SUNDAY,
        "monday" to Calendar.MONDAY,
        "mon" to Calendar.MONDAY,
        "tuesday" to Calendar.TUESDAY,
        "tue" to Calendar.TUESDAY,
        "tues" to Calendar.TUESDAY,
        "wednesday" to Calendar.WEDNESDAY,
        "wed" to Calendar.WEDNESDAY,
        "thursday" to Calendar.THURSDAY,
        "thu" to Calendar.THURSDAY,
        "thurs" to Calendar.THURSDAY,
        "friday" to Calendar.FRIDAY,
        "fri" to Calendar.FRIDAY,
        "saturday" to Calendar.SATURDAY,
        "sat" to Calendar.SATURDAY,
    )

    /**
     * Returns the days from the asked one on, or null when the forecast has no matching day or
     * `whenText` names no day this filter understands.
     */
    fun filter(days: List<Entity.WeatherDay>, whenText: String?, nowMs: Long): List<Entity.WeatherDay>? {
        val key = whenText?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return days
        if (key in USE_FULL_FORECAST) return days
        val targetIso = when {
            key == "tomorrow" -> isoDay(nowMs + DAY_MS)
            ISO_DAY.matches(key) -> key
            else -> weekdayTargetIso(WEEKDAYS[key], nowMs) ?: return null
        }
        return days.filter { it.date >= targetIso }.takeIf { it.isNotEmpty() }
    }

    private fun isoDay(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    private fun weekdayTargetIso(weekday: Int?, nowMs: Long): String? {
        if (weekday == null) return null
        val calendar = Calendar.getInstance()
        for (offset in 0..6) {
            val candidate = nowMs + offset * DAY_MS
            calendar.timeInMillis = candidate
            if (calendar.get(Calendar.DAY_OF_WEEK) == weekday) return isoDay(candidate)
        }
        return null
    }
}
