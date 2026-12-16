package com.bydmate.app.agent.place

import com.bydmate.app.agent.cards.TravelBasis
import java.io.IOException
import java.security.MessageDigest

/**
 * One place found by a details lookup, normalised across the Google / OSM / Brave backends.
 *
 * Only values a backend actually returned are set: an unknown address, opening hours or coordinate
 * stays null so the presentation layer can omit it instead of inventing one. Text fields are
 * bounded by [placeName], [placeAddress] and [placeHours] so the JSON result, the card and the
 * choice rows all see the same clipped values.
 */
internal data class PlaceDetails(
    val name: String,
    val address: String?,
    val lat: Double,
    val lon: Double,
    /** Today's opening hours as returned or parsed; null when unknown or unparseable. */
    val hoursToday: String?,
    val id: String = "",
)

/** UTF-8 byte budgets shared by every place text path (JSON result, card, choice detail). */
internal object PlaceTextBudget {
    const val NAME_BYTES = 100
    const val ADDRESS_BYTES = 160
    const val HOURS_BYTES = 110
}

/** Normalises a backend place name to the shared unbounded-input-safe budget. */
internal fun placeName(raw: String): String = clipBytes(raw.trim(), PlaceTextBudget.NAME_BYTES)

/** Normalises a backend address, or null when absent, to the shared budget. */
internal fun placeAddress(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { clipBytes(it, PlaceTextBudget.ADDRESS_BYTES) }

/** Normalises backend opening hours, or null when absent, to the shared budget. */
internal fun placeHours(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { clipBytes(it, PlaceTextBudget.HOURS_BYTES) }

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

/** Travel from the current position to a place; see [TravelBasis] for the honesty rules. */
internal data class TravelEstimate(
    val seconds: Int? = null,
    val meters: Int? = null,
    val basis: TravelBasis,
)

/** Outcome of one place lookup. An empty [Found.places] is the caller's "not found" case. */
internal sealed interface PlaceLookupResult {
    data class Found(val source: String, val places: List<PlaceDetails>) : PlaceLookupResult

    /** [status] is a stable machine tag (`key_missing`, `no_fix`, `timeout`, `failed`). */
    data class Failed(val status: String, val hint: String) : PlaceLookupResult
}

/**
 * Clips [value] so its UTF-8 encoding fits [maxBytes], never splitting a surrogate pair, and marks
 * a cut with a trailing ellipsis. Used to keep place results inside the 1,200-byte append cap.
 */
internal fun clipBytes(value: String, maxBytes: Int): String {
    if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
    val ellipsis = "…"
    val ellipsisBytes = ellipsis.toByteArray(Charsets.UTF_8).size
    if (maxBytes <= ellipsisBytes) return ""
    val budget = maxBytes - ellipsisBytes
    var used = 0
    val out = StringBuilder()
    var index = 0
    while (index < value.length) {
        val codePoint = value.codePointAt(index)
        val chars = Character.charCount(codePoint)
        val piece = value.substring(index, index + chars)
        val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
        if (used + pieceBytes > budget) break
        out.append(piece)
        used += pieceBytes
        index += chars
    }
    return out.append(ellipsis).toString()
}
