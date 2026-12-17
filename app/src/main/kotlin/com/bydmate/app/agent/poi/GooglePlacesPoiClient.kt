package com.bydmate.app.agent.poi

import android.util.Log
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.mapOutcome
import com.bydmate.app.data.charging.monotonicMs
import com.bydmate.app.data.charging.text
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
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
 * Places API (New) text search over the route corridor — the keyed POI backend.
 *
 * One request per search regardless of how many places come back, and the price is set by the
 * *highest* SKU present in the field mask (Places docs, Text Search SKU rules). The mask here is
 * deliberately narrow — id, display name, address, location, business status — which lands in the
 * Pro tier; adding a phone number, rating or opening hours would silently move every call to the
 * Enterprise tier, so extend [FIELD_MASK] only with a cost decision.
 *
 * `locationRestriction.rectangle` is a hard filter and is documented for categorical queries, which
 * is exactly what a "fuel/coffee/..." search is. It is mutually exclusive with `locationBias`, so do
 * not add one.
 *
 * REST from an app: the Maps Platform key is restricted by *API*, not by Android package (package +
 * SHA-1 restrictions apply to the on-device SDKs, not to these endpoints), so the key must be treated
 * as extractable and its exposure capped with quotas — see the settings help text.
 */
@Singleton
class GooglePlacesPoiClient @Inject constructor(
    private val http: OkHttpClient,
    private val cache: PoiSearchCache,
) {

    /** Test seams. */
    internal var endpoint = "https://places.googleapis.com/v1/places:searchText"
    internal var callTimeoutMs = 6_000L
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Candidates of [request]'s kind inside its corridor, or a failure. A blank [apiKey] is a
     * failure, not an empty result: the caller must tell the user the key is missing.
     */
    suspend fun search(
        request: PoiSearchRequest,
        apiKey: String,
        language: String,
    ): Result<List<PoiCandidate>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IOException("Maps Platform key required in settings"))
        val box = CorridorBounds.of(request.anchors) ?: return@withContext Result.success(emptyList())
        val cacheKey = "g:${request.kind.name}:${box.key()}:${request.limit}:$language"
        cache.get(cacheKey, nowMs())?.let {
            Log.i(TAG, "places cache hit: ${request.kind.name} ${it.size}")
            return@withContext Result.success(it)
        }
        try {
            val placesHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
            val places = placesHttp.newCall(requestOf(box, request, apiKey, language))
                .awaitRead { resp -> parse(resp.body?.string().orEmpty(), request.kind) }
            cache.put(cacheKey, nowMs(), places)
            Log.i(TAG, "places ok: ${request.kind.name} ${places.size}")
            Result.success(places)
        } catch (e: IOException) {
            // A cancel that raced the failure: report it as a cancel, not as a key/quota problem.
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "places: ${mapOutcome(e)}")
            Result.failure(e)
        }
    }

    private fun requestOf(
        box: CorridorBounds,
        request: PoiSearchRequest,
        apiKey: String,
        language: String,
    ): Request {
        val rectangle = JSONObject()
            .put("low", point(box.south, box.west))
            .put("high", point(box.north, box.east))
        val body = JSONObject()
            // English category words: `languageCode` localizes the returned names, not the query.
            .put("textQuery", QUERY_OF.getValue(request.kind))
            .put("pageSize", (request.limit * 3).coerceIn(5, MAX_PAGE_SIZE))
            .put("languageCode", language)
            .put("locationRestriction", JSONObject().put("rectangle", rectangle))
        return Request.Builder()
            .url(endpoint)
            .header("User-Agent", MAP_USER_AGENT)
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", FIELD_MASK)
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private fun point(latitude: Double, longitude: Double): JSONObject =
        JSONObject().put("latitude", latitude).put("longitude", longitude)

    private fun parse(body: String, kind: PoiKind): List<PoiCandidate> {
        val places = JSONObject(body).optJSONArray("places") ?: return emptyList()
        return (0 until places.length()).mapNotNull { index ->
            val place = places.optJSONObject(index) ?: return@mapNotNull null
            // A permanently closed place is not an offer the driver can use.
            if (place.text("businessStatus") == "CLOSED_PERMANENTLY") return@mapNotNull null
            val name = place.optJSONObject("displayName")?.text("text") ?: return@mapNotNull null
            val location = place.optJSONObject("location") ?: return@mapNotNull null
            val lat = location.optDouble("latitude", Double.NaN)
            val lon = location.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) return@mapNotNull null
            PoiCandidate(
                id = "google:" + place.optString("id"),
                name = name,
                kind = kind,
                lat = lat,
                lon = lon,
                address = place.text("formattedAddress"),
            )
        }
    }

    private companion object {
        const val TAG = "GooglePlacesPoi"
        const val MAX_PAGE_SIZE = 20
        const val FIELD_MASK =
            "places.id,places.displayName,places.formattedAddress,places.location,places.businessStatus"
        val JSON = "application/json; charset=utf-8".toMediaType()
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
