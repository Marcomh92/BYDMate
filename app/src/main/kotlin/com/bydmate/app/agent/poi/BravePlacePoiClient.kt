package com.bydmate.app.agent.poi

import android.util.Log
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.braveSearchLang
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.mapOutcome
import com.bydmate.app.data.charging.text
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** Inputs of a Brave place lookup. */
@Suppress("LongParameterList") // one flat input per API query parameter
internal data class BravePlaceQuery(
    val query: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val location: String? = null,
    val radiusMeters: Int? = null,
    val count: Int = DEFAULT_TOOL_COUNT,
    val country: String? = null,
    val searchLang: String? = null,
    val uiLang: String? = null,
    val units: String? = null,
    val safeSearch: String? = null,
    val spellcheck: Boolean? = null,
    /** Whether an empty `results[]` may fall back to the `addresses[]`/`streets[]` POI buckets. */
    val includeBuckets: Boolean = true,
) {
    companion object {
        const val DEFAULT_TOOL_COUNT = 5
    }
}

/** One parsed Brave LocationResult. [id] is ephemeral and never persisted. */
@Suppress("LongParameterList") // the fields of one LocationResult
internal data class BravePlace(
    val id: String,
    val name: String,
    val address: String?,
    val latitude: Double?,
    val longitude: Double?,
    val phone: String?,
    val todayHours: String?,
    val rating: String?,
    val categories: List<String>,
    val url: String?,
)

/**
 * Brave Local Place Search over the route corridor.
 *
 * The API takes a center point and a radius bias, which is a preference rather than a hard bound.
 * The client therefore queries the corridor center with a covering radius and filters every
 * returned coordinate against [CorridorBounds] itself; [DetourRanker] then applies the real detour
 * budget. The cache key is prefixed with `b:` so it can never serve an OSM or Google list.
 *
 * Brave's `country` defaults to `US` when omitted. A route search sends `country=ALL` because the
 * car's country is not known.
 *
 * A named lookup whose `results[]` is empty also reads the `addresses[].pois` and `streets[].pois`
 * buckets, never `pois_nearby`; a corridor search sets [BravePlaceQuery.includeBuckets] false so
 * those buckets are never read. [placeById] reads one place by id (phone enrichment and direct
 * `brave:` ref details) through `/res/v1/local/pois?ids=` inside the 2 s detail budget
 * ([poisCallTimeoutMs]); one request at most, a positional `null` entry in the answer stays
 * "no entry", and only the entry whose returned id equals the requested id is accepted.
 */
@Singleton
@Suppress("TooManyFunctions") // endpoint request, compact parser and corridor mapper live together
class BravePlacePoiClient @Inject constructor(
    private val http: OkHttpClient,
    private val cache: PoiSearchCache,
) {
    /** Test seams. */
    internal var endpoint = "${BraveSearchClient.BASE_URL}/res/v1/local/place_search"
    internal var poisEndpoint = "${BraveSearchClient.BASE_URL}/res/v1/local/pois"
    internal var callTimeoutMs = 8_000L

    /** Detail budget of one `/res/v1/local/pois?ids=` enrichment request. */
    internal var poisCallTimeoutMs = 2_000L
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Raw Brave place lookup used by the place resolver and on-route POI search. A blank [apiKey]
     * is a failure, not an empty result.
     */
    internal suspend fun placeSearch(
        apiKey: String,
        query: BravePlaceQuery,
    ): Result<List<BravePlace>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IOException("Brave Search key required in settings"))
        try {
            val placesHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
            val parsed = placesHttp.newCall(requestOf(apiKey, query)).awaitRead { resp ->
                parse(resp.body?.string().orEmpty(), query.includeBuckets)
            }
            val withPhone = parsed.places.count { !it.phone.isNullOrBlank() }
            Log.i(TAG, "brave place bucket=${parsed.bucket} with_phone=$withPhone/${parsed.places.size}")
            Result.success(parsed.places)
        } catch (e: IOException) {
            // A cancel that raced the failure: report it as a cancel, not as a key/quota problem.
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "brave places: ${mapOutcome(e)}")
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "brave places: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    /**
     * Reads the details of one Brave place through `/res/v1/local/pois?ids=<id>`.
     *
     * [id] may carry the `brave:` prefix this module adds to provider ids. Only an entry whose
     * returned id equals the requested id (after prefix stripping) is accepted; a mismatched id,
     * an entry without a real id (synthetic fallback) or a positional `null` counts as no entry.
     * Returns null when the API has no matching entry, and on any request failure or timeout
     * within [poisCallTimeoutMs]; a synthetic fallback id is not sent. One request at most.
     */
    internal suspend fun placeById(apiKey: String, id: String): BravePlace? = withContext(Dispatchers.IO) {
        val rawId = id.trim().removePrefix(BRAVE_ID_PREFIX).trim()
        if (apiKey.isBlank() || rawId.isEmpty() || rawId.contains(SYNTHETIC_ID_MARKER)) return@withContext null
        try {
            val poisHttp = http.newBuilder().callTimeout(poisCallTimeoutMs, TimeUnit.MILLISECONDS).build()
            poisHttp.newCall(poisRequestOf(apiKey, rawId)).awaitRead { resp ->
                parsePois(resp.body?.string().orEmpty(), rawId)
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "brave pois: ${mapOutcome(e)}")
            null
        } catch (e: IllegalArgumentException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "brave pois: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Candidates of [request]'s kind inside its corridor, or a failure. A blank [apiKey] is a
     * failure, not an empty result: the caller must tell the user the key is missing. Only
     * `results[]` is read: the address/street POI buckets belong to named lookups, not to a
     * corridor search.
     */
    suspend fun search(
        request: PoiSearchRequest,
        apiKey: String,
        language: String,
    ): Result<List<PoiCandidate>> {
        if (apiKey.isBlank()) return Result.failure(IOException("Brave Search key required in settings"))
        val box = CorridorBounds.of(request.anchors) ?: return Result.success(emptyList())
        val languageCode = braveSearchLang(language).orEmpty()
        val cacheKey = "b:${request.kind.name}:${box.key()}:${request.limit}:$languageCode"
        cache.get(cacheKey, nowMs())?.let {
            Log.i(TAG, "brave places cache hit: ${request.kind.name} ${it.size}")
            return Result.success(it)
        }
        val query = BravePlaceQuery(
            query = QUERY_OF.getValue(request.kind),
            latitude = box.centerLat(),
            longitude = box.centerLon(),
            radiusMeters = box.coveringRadiusMeters(),
            count = (request.limit * 3).coerceIn(MIN_POI_COUNT, MAX_POI_COUNT),
            country = SEARCH_COUNTRY_ALL,
            searchLang = searchLangOf(languageCode),
            includeBuckets = false,
        )
        return placeSearch(apiKey, query).map { places ->
            val candidates = places.mapNotNull { place -> candidateOf(place, request.kind, box) }
                .distinctBy { it.id }
            cache.put(cacheKey, nowMs(), candidates)
            val withPhone = candidates.count { it.phone != null }
            Log.i(TAG, "brave places ok: ${request.kind.name} ${candidates.size} with_phone=$withPhone/${candidates.size}")
            candidates
        }
    }

    private fun candidateOf(place: BravePlace, kind: PoiKind, box: CorridorBounds): PoiCandidate? {
        val lat = place.latitude ?: return null
        val lon = place.longitude ?: return null
        if (!box.contains(lat, lon)) return null
        return PoiCandidate(
            id = BRAVE_ID_PREFIX + place.id,
            name = place.name,
            kind = kind,
            lat = lat,
            lon = lon,
            address = place.address,
            openingHours = place.todayHours,
            // Mirrors placePhone; poi does not depend on the place package.
            phone = place.phone?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun requestOf(apiKey: String, query: BravePlaceQuery): Request {
        val builder = endpoint.toHttpUrl().newBuilder()
        builder.addIfPresent("q", query.query)
        if (query.latitude != null && query.longitude != null) {
            builder.addQueryParameter("latitude", query.latitude.toString())
            builder.addQueryParameter("longitude", query.longitude.toString())
        }
        builder.addIfPresent("location", query.location)
        query.radiusMeters?.let { builder.addQueryParameter("radius", it.coerceAtLeast(0).toString()) }
        builder.addQueryParameter("count", query.count.coerceIn(1, BraveSearchClient.MAX_PLACE_COUNT).toString())
        builder.addIfPresent("country", query.country)
        builder.addIfPresent("search_lang", braveSearchLang(query.searchLang))
        builder.addIfPresent("ui_lang", query.uiLang)
        builder.addIfPresent("units", query.units)
        builder.addIfPresent("safesearch", query.safeSearch)
        query.spellcheck?.let { builder.addQueryParameter("spellcheck", it.toString()) }
        return Request.Builder()
            .url(builder.build())
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey)
            .header("User-Agent", MAP_USER_AGENT)
            .get()
            .build()
    }

    private fun poisRequestOf(apiKey: String, rawId: String): Request =
        Request.Builder()
            .url(poisEndpoint.toHttpUrl().newBuilder().addQueryParameter("ids", rawId).build())
            .header("Accept", "application/json")
            .header("X-Subscription-Token", apiKey)
            .header("User-Agent", MAP_USER_AGENT)
            .get()
            .build()

    private fun HttpUrl.Builder.addIfPresent(name: String, value: String?) {
        value?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter(name, it) }
    }

    /**
     * Parses one place-search body: `results[]` wins; when it is empty and [includeBuckets] is
     * true, the POIs at `addresses[].pois` and `streets[].pois` are read together. A corridor
     * search passes [includeBuckets] false so those buckets are never read. `pois_nearby` is
     * never read: a nearby business is not the place the driver named.
     */
    private fun parse(body: String, includeBuckets: Boolean): ParsedPlaces {
        val root = JSONObject(body)
        val results = placeListOf(root.optJSONArray("results"))
        if (results.isNotEmpty()) return ParsedPlaces(results, BUCKET_RESULTS)
        if (!includeBuckets) return ParsedPlaces(emptyList(), BUCKET_NONE)
        val addresses = bucketPlaces(root.optJSONArray("addresses"))
        val streets = bucketPlaces(root.optJSONArray("streets"))
        val fromBuckets = addresses + streets
        return when {
            fromBuckets.isEmpty() -> ParsedPlaces(emptyList(), BUCKET_NONE)
            addresses.isNotEmpty() && streets.isNotEmpty() -> ParsedPlaces(fromBuckets, BUCKET_ADDRESSES_STREETS)
            addresses.isNotEmpty() -> ParsedPlaces(fromBuckets, BUCKET_ADDRESSES)
            else -> ParsedPlaces(fromBuckets, BUCKET_STREETS)
        }
    }

    /**
     * Parses one `/res/v1/local/pois?ids=` body: the LocationResult whose id equals
     * [requestedId] from `results[]`, or from the top-level `pois[]` array the same endpoint is
     * documented with. A positional `null` entry (an id Brave has no details for) is skipped,
     * not fatal. An entry with another id never matches; a missing id becomes a synthetic
     * fallback carrying `|`, which the caller's request gate excludes from the requested id, so
     * it never matches either.
     */
    private fun parsePois(body: String, requestedId: String): BravePlace? {
        val root = JSONObject(body)
        val candidates = placeListOf(root.optJSONArray("results")) +
            placeListOf(root.optJSONArray("pois"))
        return candidates.firstOrNull { place -> place.id == requestedId }
    }

    /** LocationResult objects of a `results` or `pois` array; a null, nameless or unparseable entry is skipped. */
    private fun placeListOf(array: JSONArray?): List<BravePlace> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::placeOf) }
    }

    /** LocationResult objects carried by the `pois` array of each address or street bucket entry. */
    private fun bucketPlaces(array: JSONArray?): List<BravePlace> {
        if (array == null) return emptyList()
        return (0 until array.length()).flatMap { index ->
            val entry = array.optJSONObject(index) ?: return@flatMap emptyList()
            placeListOf(entry.optJSONArray("pois"))
        }
    }

    private fun placeOf(obj: JSONObject): BravePlace? {
        val name = obj.text("title")?.trim().orEmpty()
        if (name.isEmpty()) return null
        val coordinates = obj.optJSONArray("coordinates")
        val lat = coordinates?.optDouble(0, Double.NaN)?.takeIf { it.isFinite() }
        val lon = coordinates?.optDouble(1, Double.NaN)?.takeIf { it.isFinite() }
        val openingHours = obj.optJSONObject("opening_hours")
        val profile = obj.optJSONObject("profile")
        return BravePlace(
            id = obj.text("id")?.trim().orEmpty().ifEmpty { fallbackId(name, lat, lon) },
            name = name,
            address = obj.optJSONObject("postal_address")?.text("displayAddress")?.trim(),
            latitude = lat,
            longitude = lon,
            phone = obj.optJSONObject("contact")?.text("telephone")?.trim(),
            todayHours = BraveSearchClient.currentDayHours(openingHours),
            rating = ratingOf(obj),
            categories = categoriesOf(obj),
            url = profile?.text("url")?.trim() ?: obj.text("url")?.trim(),
        )
    }

    private fun ratingOf(obj: JSONObject): String? {
        val rating = obj.optJSONObject("rating") ?: return null
        val value = rating.opt("ratingValue") ?: return null
        if (value == JSONObject.NULL) return null
        return value.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun categoriesOf(obj: JSONObject): List<String> {
        val array = obj.optJSONArray("categories") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            if (array.isNull(index)) null else array.optString(index).trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun fallbackId(name: String, lat: Double?, lon: Double?): String =
        "${lat ?: 0.0}|${lon ?: 0.0}|$name"

    /** Brave rejects languages outside its `search_lang` allowlist; omit unsupported codes. */
    private fun searchLangOf(language: String): String? = braveSearchLang(language)

    private companion object {
        const val TAG = "BravePlacePoi"
        const val MIN_POI_COUNT = 5
        const val MAX_POI_COUNT = 20
        const val SEARCH_COUNTRY_ALL = "ALL"
        const val BRAVE_ID_PREFIX = "brave:"

        /** [fallbackId] joins coordinates and the name with `|` when Brave gave no id; such an id is never sent. */
        const val SYNTHETIC_ID_MARKER = "|"
        const val BUCKET_RESULTS = "results"
        const val BUCKET_ADDRESSES = "addresses"
        const val BUCKET_STREETS = "streets"
        const val BUCKET_ADDRESSES_STREETS = "addresses+streets"
        const val BUCKET_NONE = "none"
        val QUERY_OF = mapOf(
            PoiKind.FUEL to "gas station",
            PoiKind.CHARGING to "electric vehicle charging station",
            PoiKind.FOOD to "restaurant",
            PoiKind.COFFEE to "cafe",
            PoiKind.PARKING to "parking",
            PoiKind.PHARMACY to "pharmacy",
            PoiKind.TOILET to "public toilet",
            PoiKind.SUPERMARKET to "supermarket",
        )
    }
}

/** One parsed place-search body: the places and the response bucket they came from. */
private data class ParsedPlaces(val places: List<BravePlace>, val bucket: String)
