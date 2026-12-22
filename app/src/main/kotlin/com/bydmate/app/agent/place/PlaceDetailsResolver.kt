package com.bydmate.app.agent.place

import android.util.Log
import com.bydmate.app.agent.braveSearchLang
import com.bydmate.app.agent.poi.BravePlace
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.BravePlaceQuery
import com.bydmate.app.agent.poi.PoiBackendResolver
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.repository.SettingsRepository
import java.io.InterruptedIOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

private const val BRAVE_REF_PREFIX = "brave:"

/** Synthetic fallback ids join coordinates and name with this marker; never sent. */
private const val SYNTHETIC_ID_MARKER = "|"

/**
 * The normalized `brave:` id of [providerId], the only refs read directly by id, or null when it
 * is not `brave:` prefixed after trimming, has an empty raw id or carries the synthetic marker.
 */
internal fun braveRefIdOf(providerId: String): String? {
    val trimmed = providerId.trim()
    if (!trimmed.startsWith(BRAVE_REF_PREFIX)) return null
    val rawId = trimmed.removePrefix(BRAVE_REF_PREFIX).trim()
    if (rawId.isEmpty() || rawId.contains(SYNTHETIC_ID_MARKER)) return null
    return BRAVE_REF_PREFIX + rawId
}

/**
 * Maps one Brave place result to a complete [PlaceDetails], or null when it has no finite
 * coordinates or name.
 */
internal fun BravePlace.toPlaceDetails(): PlaceDetails? {
    val lat = latitude ?: return null
    val lon = longitude ?: return null
    if (!lat.isFinite() || !lon.isFinite()) return null
    val trimmedName = name.trim()
    if (trimmedName.isEmpty()) return null
    return PlaceDetails(
        id = BRAVE_REF_PREFIX + id,
        name = trimmedName,
        address = address?.trim()?.takeIf { it.isNotEmpty() },
        lat = lat,
        lon = lon,
        hoursToday = todayHours?.trim()?.takeIf { it.isNotEmpty() },
        phone = placePhone(phone),
    )
}

/**
 * Picks the place backend behind `place_details` and the place fallback of `call`, and owns the
 * honest-key rule.
 *
 * `poi_source` is the single backend choice shared with the on-route POI search: `auto` uses
 * Google when a Maps Platform key is set and falls back to OSM when Google fails, otherwise OSM;
 * `auto` never picks Brave. An explicit `google` or `brave` setting is a promise: a missing key or
 * backend failure is reported honestly instead of silently switching providers. Keys are read
 * live on every call. A Brave match that came back without a phone can be enriched by its id
 * through [bravePhone]; the caller decides which single match is enriched.
 * [braveRefDetails] reads a Brave ref's full details directly by id while `poi_source` selects
 * Brave.
 */
@Suppress("TooManyFunctions") // backend policy, key lookup, caching and result mapping for one tool
@Singleton
class PlaceDetailsResolver @Inject constructor(
    private val settings: SettingsRepository,
    private val googleClient: GooglePlaceDetailsClient,
    private val overpassClient: OverpassPlaceDetailsClient,
    private val braveClient: BravePlacePoiClient,
    private val cache: PlaceDetailsCache,
) {
    /** Test seam for cache timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Finds places matching [query] (optionally narrowed by [city]) near [location], or reports why
     * it could not. Each provider performs at most one backend lookup; `auto` makes a single
     * Google attempt and falls back to OSM when that attempt fails.
     */
    internal suspend fun lookup(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
    ): PlaceLookupResult {
        settings.migrateLegacyPlaceDetailsToggle()
        val sourceSetting = settings.getString(SettingsRepository.KEY_POI_SOURCE, "")
            .trim()
            .lowercase(Locale.ROOT)
        val mapsKey = settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "").trim()
        return when (sourceSetting) {
            PoiBackendResolver.SOURCE_OSM -> osm(query, city, location, language)
            PoiBackendResolver.SOURCE_GOOGLE -> {
                if (mapsKey.isEmpty()) {
                    PlaceLookupResult.Failed("key_missing", GOOGLE_KEY_MISSING)
                } else {
                    google(query, city, location, language, mapsKey)
                }
            }
            PoiBackendResolver.SOURCE_BRAVE, PoiBackendResolver.SOURCE_BRAVE_ALIAS ->
                brave(query, city, location, language)
            // auto (blank or unknown value): Google when a Maps key is set, else OSM.
            else -> {
                if (mapsKey.isEmpty()) {
                    osm(query, city, location, language)
                } else {
                    auto(query, city, location, language, mapsKey)
                }
            }
        }
    }

    /**
     * Looks up the business phone of a Brave place by [providerId] through
     * `/res/v1/local/pois?ids=`, at most one request inside the client's 2 s detail budget.
     *
     * Returns the backend phone trimmed, or null when the place has none, the Brave key is not
     * configured, or the request fails or times out; cancellation still cancels the caller.
     */
    internal suspend fun bravePhone(providerId: String): String? {
        val apiKey = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        if (apiKey.isEmpty()) return null
        return braveClient.placeById(apiKey, providerId)?.let { placePhone(it.phone) }
    }

    /**
     * Reads the full details of one Brave ref by [providerId] through
     * `/res/v1/local/pois?ids=`, at most one request inside the client's detail budget.
     *
     * Returns the mapped [PlaceDetails] (address, today's hours, coordinates and trimmed phone
     * parsed like a search match, carrying the normalized id the client verified), or null when
     * [providerId] is not a real `brave:` id, `poi_source` does not select Brave, the Brave key
     * is not configured, the place has no usable entry (no result, a result whose id does not
     * match the requested id, or missing or non-finite coordinates or name), or the request
     * fails or times out; cancellation still cancels the caller.
     */
    internal suspend fun braveRefDetails(providerId: String): PlaceDetails? {
        val braveId = braveRefIdOf(providerId) ?: return null
        if (!braveSelected()) return null
        val apiKey = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        if (apiKey.isEmpty()) return null
        return braveClient.placeById(apiKey, braveId)?.toPlaceDetails()?.takeIf { it.id == braveId }
    }

    /** True when `poi_source` resolves to Brave, the same branch [lookup] sends to [brave]. */
    private suspend fun braveSelected(): Boolean {
        settings.migrateLegacyPlaceDetailsToggle()
        val source = settings.getString(SettingsRepository.KEY_POI_SOURCE, "")
            .trim()
            .lowercase(Locale.ROOT)
        return source == PoiBackendResolver.SOURCE_BRAVE || source == PoiBackendResolver.SOURCE_BRAVE_ALIAS
    }

    private suspend fun auto(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
        apiKey: String,
    ): PlaceLookupResult {
        val googleResult = google(query, city, location, language, apiKey)
        if (googleResult !is PlaceLookupResult.Failed) return googleResult
        // Auto is a preference, not a promise: a broken key or a quota must not remove the feature.
        Log.i(TAG, "google place details failed (${googleResult.status}); falling back to OSM")
        return osm(query, city, location, language)
    }

    private suspend fun google(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
        apiKey: String,
    ): PlaceLookupResult = cachedLookup(Lookup(SOURCE_GOOGLE, query, city, location, language)) {
        googleClient.search(query, city, location, apiKey, language)
    }

    private suspend fun osm(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
    ): PlaceLookupResult {
        if (location == null) return PlaceLookupResult.Failed("no_fix", NO_FIX_HINT)
        return cachedLookup(Lookup(SOURCE_OSM, query, city, location, language)) {
            overpassClient.search(query, location, city)
        }
    }

    private suspend fun brave(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
    ): PlaceLookupResult {
        val apiKey = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        if (apiKey.isEmpty()) return PlaceLookupResult.Failed("key_missing", BRAVE_KEY_MISSING)
        return cachedLookup(Lookup(SOURCE_BRAVE, query, city, location, language)) {
            braveClient.placeSearch(apiKey, braveQuery(query, city, location, language))
                .map { places -> places.mapNotNull { it.toPlaceDetails() } }
        }
    }

    private data class Lookup(
        val source: String,
        val query: String,
        val city: String?,
        val location: RouteAnchor?,
        val language: String,
    )

    private fun braveQuery(
        query: String,
        city: String?,
        location: RouteAnchor?,
        language: String,
    ): BravePlaceQuery = BravePlaceQuery(
        query = queryWithCity(query, city),
        latitude = location?.lat,
        longitude = location?.lon,
        radiusMeters = if (location != null) BRAVE_RADIUS_METERS else null,
        count = MAX_RESULTS,
        country = "ALL",
        searchLang = braveSearchLang(language),
        // Brave's ui_lang enum only accepts <lang>-<REGION> locales; omit it like the on-route client.
        uiLang = null,
    )

    private suspend fun cachedLookup(
        lookup: Lookup,
        fetch: suspend () -> Result<List<PlaceDetails>>,
    ): PlaceLookupResult {
        val key = lookupKey(lookup)
        cache.getLookup(key, nowMs())?.let { return PlaceLookupResult.Found(lookup.source, it) }
        return fetch().fold(
            onSuccess = { places ->
                val sorted = sortedOf(places, lookup.location)
                cache.putLookup(key, nowMs(), sorted)
                PlaceLookupResult.Found(lookup.source, sorted)
            },
            onFailure = { error ->
                if (error is CancellationException) throw error
                PlaceLookupResult.Failed(statusOf(error), hintFor(lookup.source))
            },
        )
    }

    private fun sortedOf(places: List<PlaceDetails>, location: RouteAnchor?): List<PlaceDetails> {
        val distinct = places.distinctBy { if (it.id.isNotBlank()) it.id else "${it.name}|${it.address.orEmpty()}" }
        if (location == null) return distinct.take(MAX_RESULTS)
        return distinct
            .sortedBy { PlaceGeometry.distanceMeters(location.lat, location.lon, it.lat, it.lon) }
            .take(MAX_RESULTS)
    }

    private fun statusOf(error: Throwable): String =
        if (error is InterruptedIOException || error is PlaceTimeoutException) "timeout" else "failed"

    private fun hintFor(source: String): String = when (source) {
        SOURCE_GOOGLE -> GOOGLE_FAILED_HINT
        SOURCE_BRAVE -> BRAVE_FAILED_HINT
        else -> OSM_FAILED_HINT
    }

    /** Hashes source, query, city, language and rounded position; no user text sits in the key. */
    private fun lookupKey(lookup: Lookup): String {
        val origin = lookup.location?.let { String.format(Locale.US, "%.2f,%.2f", it.lat, it.lon) } ?: "-"
        val raw = listOf(
            lookup.source,
            lookup.language.trim().lowercase(Locale.ROOT),
            origin,
            lookup.query.trim().lowercase(Locale.ROOT),
            lookup.city?.trim()?.lowercase(Locale.ROOT).orEmpty(),
        ).joinToString("|")
        return "l:${lookup.source}:${sha256Hex(raw)}"
    }

    private companion object {
        const val TAG = "PlaceDetailsResolver"
        const val SOURCE_GOOGLE = "google"
        const val SOURCE_OSM = "osm"
        const val SOURCE_BRAVE = "brave"
        const val MAX_RESULTS = 5
        const val BRAVE_RADIUS_METERS = 20_000

        const val GOOGLE_KEY_MISSING = "Google Maps Platform key required in settings"
        const val BRAVE_KEY_MISSING = "Brave Search key required in settings"
        const val NO_FIX_HINT = "no fresh GPS fix — cannot find a place nearby"
        const val GOOGLE_FAILED_HINT = "place search in Google failed"
        const val OSM_FAILED_HINT = "place search in OSM failed"
        const val BRAVE_FAILED_HINT = "place search in Brave failed"
    }
}
