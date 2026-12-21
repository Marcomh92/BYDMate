package com.bydmate.app.agent.place

import android.util.Log
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.mapOutcome
import com.bydmate.app.data.charging.text
import java.io.IOException
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Places API (New) text search for one place's details, including opening hours and phone.
 *
 * This client exists separately from `GooglePlacesPoiClient` exactly because its field mask asks
 * for opening hours: that moves a call to the Places Enterprise SKU. The on-route POI search
 * (`find_chargers` and the place search behind `place_details`) stays on its deliberately narrow
 * Pro-tier mask; widening this client's [FIELD_MASK] never raises the cost of that search. Phone
 * fields are Enterprise-tier too, so requesting them here does not raise this client's SKU, and
 * `places.types` (Pro tier) rides along in the same mask to classify the match precision (D3.1).
 *
 * The key is header-only and never logged. A blank key is a failure, not an empty result.
 */
@Singleton
class GooglePlaceDetailsClient @Inject constructor(
    private val http: OkHttpClient,
) {
    /** Test seams. */
    internal var endpoint = "https://places.googleapis.com/v1/places:searchText"
    internal var callTimeoutMs = 6_000L

    /** Clock used to pick today's weekday entry; ordered weekday descriptions are locale-based. */
    internal var todayCalendar: () -> Calendar = { Calendar.getInstance() }

    /**
     * Places matching [query] (with optional [city]) near [location] when known, capped at
     * [MAX_RESULTS], or a failure. A blank [apiKey] fails instead of silently returning nothing.
     */
    internal suspend fun search(
        query: String,
        city: String?,
        location: RouteAnchor?,
        apiKey: String,
        language: String,
    ): Result<List<PlaceDetails>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IOException("Maps Platform key required in settings"))
        try {
            val placesHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
            val today = todayCalendar()
            val places = placesHttp.newCall(requestOf(query, city, location, apiKey, language))
                .awaitRead { resp -> parse(resp.body?.string().orEmpty(), today, language) }
            Log.i(TAG, "place details ok: ${places.size}")
            Result.success(places)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "place details: ${mapOutcome(e)}")
            Result.failure(e)
        }
    }

    private fun requestOf(
        query: String,
        city: String?,
        location: RouteAnchor?,
        apiKey: String,
        language: String,
    ): Request {
        val body = JSONObject()
            .put("textQuery", queryWithCity(query, city))
            .put("pageSize", MAX_RESULTS)
        if (language.isNotBlank()) body.put("languageCode", language)
        if (location != null) {
            body.put(
                "locationBias",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put(
                            "center",
                            JSONObject()
                                .put("latitude", location.lat)
                                .put("longitude", location.lon),
                        )
                        .put("radius", BIAS_RADIUS_METERS),
                ),
            )
        }
        return Request.Builder()
            .url(endpoint)
            .header("User-Agent", MAP_USER_AGENT)
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", FIELD_MASK)
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private fun parse(body: String, today: Calendar, language: String): List<PlaceDetails> {
        val places = JSONObject(body).optJSONArray("places") ?: return emptyList()
        return (0 until places.length()).mapNotNull { index ->
            val place = places.optJSONObject(index) ?: return@mapNotNull null
            // A permanently closed place is not an offer the driver can use.
            if (place.text("businessStatus") == "CLOSED_PERMANENTLY") return@mapNotNull null
            val rawName = place.optJSONObject("displayName")?.text("text") ?: return@mapNotNull null
            val name = rawName.trim()
            if (name.isEmpty()) return@mapNotNull null
            val location = place.optJSONObject("location") ?: return@mapNotNull null
            val lat = location.optDouble("latitude", Double.NaN)
            val lon = location.optDouble("longitude", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) return@mapNotNull null
            val rawId = place.optString("id").trim().takeIf { it.isNotBlank() }
            val id = rawId?.let { "google:$it" } ?: "google:$name|$lat|$lon"
            PlaceDetails(
                id = id,
                name = name,
                address = place.text("formattedAddress")?.trim()?.takeIf { it.isNotEmpty() },
                lat = lat,
                lon = lon,
                hoursToday = todayHoursOf(place, today, language)?.trim()?.takeIf { it.isNotEmpty() },
                phone = phoneOf(place),
                types = typesOf(place),
            )
        }.take(MAX_RESULTS)
    }

    /** The place `types` array, trimmed and without blanks; empty when absent. */
    private fun typesOf(place: JSONObject): List<String> {
        val types = place.optJSONArray("types") ?: return emptyList()
        return (0 until types.length())
            .mapNotNull { index -> types.optString(index).trim().takeIf { it.isNotEmpty() } }
    }

    /** Prefers the national phone number and falls back to the international format when absent. */
    private fun phoneOf(place: JSONObject): String? =
        placePhone(place.text("nationalPhoneNumber"))
            ?: placePhone(place.text("internationalPhoneNumber"))

    /** Prefers current (holiday-aware) hours, falling back to regular hours for today's line. */
    private fun todayHoursOf(place: JSONObject, today: Calendar, language: String): String? =
        descriptionOf(place.optJSONObject("currentOpeningHours"), today, language)
            ?: descriptionOf(place.optJSONObject("regularOpeningHours"), today, language)

    /**
     * Matches today's line by localized weekday name rather than array index: Places API orders
     * `weekdayDescriptions` by locale (Sunday-first in en-US), so positional indexing would show
     * the wrong day. An unmatched line yields null (hours omitted) instead of a guess.
     */
    private fun descriptionOf(hours: JSONObject?, today: Calendar, language: String): String? {
        val descriptions = hours?.optJSONArray("weekdayDescriptions") ?: return null
        val names = weekdayNamesFor(today.get(Calendar.DAY_OF_WEEK), language)
        if (names.isEmpty()) return null
        for (index in 0 until descriptions.length()) {
            val line = descriptions.optString(index).trim()
            val separator = line.indexOf(':')
            if (separator > 0 && normalizeWeekday(line.substring(0, separator)) in names) {
                val hoursText = line.substring(separator + 1).trim()
                return hoursText.ifEmpty { null }
            }
        }
        return null
    }

    private fun weekdayNamesFor(calendarDay: Int, language: String): Set<String> {
        val dayOfWeek = when (calendarDay) {
            Calendar.SUNDAY -> DayOfWeek.SUNDAY
            Calendar.MONDAY -> DayOfWeek.MONDAY
            Calendar.TUESDAY -> DayOfWeek.TUESDAY
            Calendar.WEDNESDAY -> DayOfWeek.WEDNESDAY
            Calendar.THURSDAY -> DayOfWeek.THURSDAY
            Calendar.FRIDAY -> DayOfWeek.FRIDAY
            Calendar.SATURDAY -> DayOfWeek.SATURDAY
            else -> return emptySet()
        }
        val locales = buildList {
            if (language.isNotBlank()) {
                Locale.forLanguageTag(language).takeIf { it.language.isNotEmpty() }?.let(::add)
            }
            add(Locale.getDefault())
            add(Locale.US)
        }.distinct()
        val styles = listOf(
            TextStyle.FULL,
            TextStyle.FULL_STANDALONE,
            TextStyle.SHORT,
            TextStyle.SHORT_STANDALONE,
        )
        return buildSet {
            for (locale in locales) {
                for (style in styles) {
                    add(normalizeWeekday(dayOfWeek.getDisplayName(style, locale)))
                }
            }
        }
    }

    private fun normalizeWeekday(value: String): String {
        val withoutMarks = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
        return withoutMarks.replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ', '\u00A0')
    }

    private companion object {
        const val TAG = "GooglePlaceDetails"
        const val MAX_RESULTS = 5
        const val BIAS_RADIUS_METERS = 50_000.0
        const val FIELD_MASK =
            "places.id,places.displayName,places.formattedAddress,places.location," +
                "places.businessStatus,places.currentOpeningHours,places.regularOpeningHours," +
                "places.nationalPhoneNumber,places.internationalPhoneNumber,places.types"
        val JSON = "application/json; charset=utf-8".toMediaType()
        val COMBINING_MARKS = Regex("\\p{M}+")
    }
}
