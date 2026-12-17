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
import org.json.JSONObject

/** Inputs of a Brave place search; mirrors the `brave_place_search` tool fields. */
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
 * car's country is not known; the `brave_place_search` tool exposes `country` for explicit requests.
 */
@Singleton
@Suppress("TooManyFunctions") // endpoint request, compact parser and corridor mapper live together
class BravePlacePoiClient @Inject constructor(
    private val http: OkHttpClient,
    private val cache: PoiSearchCache,
) {
    /** Test seams. */
    internal var endpoint = "${BraveSearchClient.BASE_URL}/res/v1/local/place_search"
    internal var callTimeoutMs = 8_000L
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Raw place search for the `brave_place_search` tool. A blank [apiKey] is a failure, not an
     * empty result.
     */
    internal suspend fun placeSearch(
        apiKey: String,
        query: BravePlaceQuery,
    ): Result<List<BravePlace>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IOException("Brave Search key required in settings"))
        try {
            val placesHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
            val places = placesHttp.newCall(requestOf(apiKey, query)).awaitRead { resp ->
                parse(resp.body?.string().orEmpty())
            }
            Result.success(places)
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
     * Candidates of [request]'s kind inside its corridor, or a failure. A blank [apiKey] is a
     * failure, not an empty result: the caller must tell the user the key is missing.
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
        )
        return placeSearch(apiKey, query).map { places ->
            val candidates = places.mapNotNull { place -> candidateOf(place, request.kind, box) }
                .distinctBy { it.id }
            cache.put(cacheKey, nowMs(), candidates)
            Log.i(TAG, "brave places ok: ${request.kind.name} ${candidates.size}")
            candidates
        }
    }

    private fun candidateOf(place: BravePlace, kind: PoiKind, box: CorridorBounds): PoiCandidate? {
        val lat = place.latitude ?: return null
        val lon = place.longitude ?: return null
        if (!box.contains(lat, lon)) return null
        return PoiCandidate(
            id = "brave:" + place.id,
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

    private fun HttpUrl.Builder.addIfPresent(name: String, value: String?) {
        value?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter(name, it) }
    }

    private fun parse(body: String): List<BravePlace> {
        val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { index ->
            val obj = results.optJSONObject(index) ?: return@mapNotNull null
            val name = obj.text("title")?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            val coordinates = obj.optJSONArray("coordinates")
            val lat = coordinates?.optDouble(0, Double.NaN)?.takeIf { it.isFinite() }
            val lon = coordinates?.optDouble(1, Double.NaN)?.takeIf { it.isFinite() }
            val openingHours = obj.optJSONObject("opening_hours")
            val profile = obj.optJSONObject("profile")
            BravePlace(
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
