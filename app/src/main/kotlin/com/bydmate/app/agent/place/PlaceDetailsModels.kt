package com.bydmate.app.agent.place

import java.io.IOException
import java.security.MessageDigest

/**
 * One place found by a details lookup, normalised across the Google / OSM / Brave backends.
 *
 * Only values a backend actually returned are set: an unknown address, opening hours, phone or
 * coordinate stays null so the presentation layer can omit it instead of inventing one. Display
 * text fields are backend-trimmed and otherwise unbounded so the JSON result, the card and the
 * choice rows all see the complete values; [phone] is trimmed only and never clipped because a
 * truncated number would be wrong and undialable.
 */
internal data class PlaceDetails(
    val name: String,
    val address: String?,
    val lat: Double,
    val lon: Double,
    /** Today's opening hours as returned or parsed; null when unknown or unparseable. */
    val hoursToday: String?,
    val id: String = "",
    /** Backend-returned business phone number, trimmed; null when the backend gave none. */
    val phone: String? = null,
    /**
     * Places API `types` of the result as returned; empty when the backend gives none. The
     * geocode chain derives the address precision from them (D3.1).
     */
    val types: List<String> = emptyList(),
)

/**
 * How precisely a geocoded match locates the queried address (D3.1).
 *
 * [HOUSE] is a house-level match (a street number or a named building); [STREET] is a street
 * without a house number; [AREA] is a locality, postcode or larger area; [UNKNOWN] is an
 * unclassified backend result. Only [HOUSE] makes a house-number query an exact match (D3.2).
 */
enum class AddressPrecision {
    HOUSE,
    STREET,
    AREA,
    UNKNOWN,
}

/** Normalises a backend phone number to trimmed non-blank text, or null when absent. */
internal fun placePhone(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

/** Appends [city] to [query] unless the query already names it. */
internal fun queryWithCity(query: String, city: String?): String {
    val trimmedCity = city?.trim().orEmpty()
    if (trimmedCity.isEmpty()) return query
    if (query.contains(trimmedCity, ignoreCase = true)) return query
    return "$query, $trimmedCity"
}

/** Truncated SHA-256 hex digest; keys never contain raw place text or coordinates. */
internal fun sha256Hex(value: String, bytes: Int = 12): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.take(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** Total-deadline expiry reported as the honest `timeout` status. */
internal class PlaceTimeoutException : IOException("timeout")

/** How the travel figure for a place was obtained; wire names match the tool result JSON. */
enum class TravelBasis(val wire: String) {
    TRAFFIC_AWARE("traffic_aware"),
    ESTIMATE("estimate"),
    DISTANCE_UNKNOWN("distance_unknown"),
}

/** Travel from the current position to a place; see [TravelBasis] for the honesty rules. */
internal data class TravelEstimate(
    val seconds: Int? = null,
    val meters: Int? = null,
    val basis: TravelBasis,
    /**
     * True when [seconds] reflects traffic at the current time: no departure was requested, or
     * the Routes backend rejected the requested departure time (Section 4.4.4).
     */
    val trafficNow: Boolean = true,
    /**
     * True when the Routes request failed with an HTTP 4xx answer: a final client error, so
     * the caller must not retry the same request until the inputs change (CAL-14).
     */
    val clientError: Boolean = false,
)

/** Outcome of one place lookup. An empty [Found.places] is the caller's "not found" case. */
internal sealed interface PlaceLookupResult {
    data class Found(val source: String, val places: List<PlaceDetails>) : PlaceLookupResult

    /** [status] is a stable machine tag (`key_missing`, `no_fix`, `timeout`, `failed`). */
    data class Failed(val status: String, val hint: String) : PlaceLookupResult
}
