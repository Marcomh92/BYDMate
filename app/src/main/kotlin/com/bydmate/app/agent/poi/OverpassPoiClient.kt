package com.bydmate.app.agent.poi

import android.util.Log
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.MapBadAnswer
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/**
 * OpenStreetMap places near the route, via Overpass — the no-key POI backend.
 *
 * The query is one bounding box around the whole anchor chain, not a corridor polygon: Overpass has
 * no "within N metres of a line" filter that stays cheap, and the geometric ranker discards what is
 * far from the route afterwards. On a long route the box is large and the `out center` cap makes
 * this a *sample* of the corridor, which the caller must present as an estimate, never as "all
 * places on the way".
 *
 * Same transport rules as the charging client: form-encoded Overpass QL, a shared User-Agent (the
 * public servers serve clients that name themselves), a per-server call timeout so a slow mirror
 * leaves the next one its turn, one total deadline, and failures as [Result].
 */
@Singleton
class OverpassPoiClient @Inject constructor(
    private val http: OkHttpClient,
    private val cache: PoiSearchCache,
) {

    /** Test seams: mirrors tried in order, first clean answer wins. */
    internal var endpoints = listOf(
        "https://overpass.openstreetmap.fr/api/interpreter",
        "https://overpass-api.de/api/interpreter",
    )
    internal var callTimeoutMs = 4_000L
    internal var totalTimeoutMs = 10_000L
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Candidates of [request]'s kind near its anchors, or a failure. An anchor chain shorter than
     * two points has no corridor; that is [PoiSearchResult.NoRoute]'s job to report, so this returns
     * an empty list rather than an error.
     */
    suspend fun search(request: PoiSearchRequest): Result<List<PoiCandidate>> = withContext(Dispatchers.IO) {
        val box = CorridorBounds.of(request.anchors) ?: return@withContext Result.success(emptyList())
        val key = "${request.kind.name}:${box.key()}:${request.limit}"
        cache.get(key, nowMs())?.let {
            Log.i(TAG, "poi cache hit: ${request.kind.name} ${it.size}")
            return@withContext Result.success(it)
        }
        val result = withTimeoutOrNull(totalTimeoutMs) { queryAnyHost(request.kind, box) }
            ?: Result.failure(IOException("POI servers did not answer within ${totalTimeoutMs / 1000} s"))
        result.getOrNull()?.let { cache.put(key, nowMs(), it) }
        result
    }

    private suspend fun queryAnyHost(kind: PoiKind, box: CorridorBounds): Result<List<PoiCandidate>> {
        val query = queryOf(kind, box)
        val body = FormBody.Builder().add("data", query).build()
        val overpassHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
        var lastError: IOException? = null
        for (endpoint in endpoints) {
            val host = endpoint.toHttpUrl().host
            val startedAt = monotonicMs()
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", MAP_USER_AGENT)
                    .post(body)
                    .build()
                val places = overpassHttp.newCall(request).awaitRead { resp ->
                    parse(host, resp.body?.string().orEmpty(), kind)
                }
                Log.i(TAG, "poi $host: ok, ${places.size} places, ${monotonicMs() - startedAt}ms")
                return Result.success(places)
            } catch (e: IOException) {
                // A cancel that raced the failure: stop here instead of trying the next server.
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "poi $host: ${mapOutcome(e)}, ${monotonicMs() - startedAt}ms")
                lastError = e
            } catch (e: CancellationException) {
                Log.i(TAG, "poi $host: cancelled after ${monotonicMs() - startedAt}ms, in-flight call dropped")
                throw e
            }
        }
        return Result.failure(IOException("POI servers unavailable: ${lastError?.let(::mapOutcome)}"))
    }

    private fun queryOf(kind: PoiKind, box: CorridorBounds): String {
        val bbox = "(${box.south},${box.west},${box.north},${box.east})"
        val filters = OVERPASS_FILTERS.getValue(kind).joinToString("") { "$it$bbox;" }
        return "[out:json][timeout:8];($filters);out center $OVERPASS_LIMIT;"
    }

    /** Overpass reports runtime errors inside a 200 answer via `remark`: that is a failed server. */
    private fun parse(host: String, body: String, kind: PoiKind): List<PoiCandidate> {
        val json = JSONObject(body)
        val remark = json.optString("remark")
        // The remark can echo the query and the bounding box: log that it happened, not its text.
        if (remark.isNotEmpty()) Log.i(TAG, "poi $host remark present, len=${remark.length}")
        if (remark.contains("error", ignoreCase = true)) throw MapBadAnswer("remark error")
        val elements = json.optJSONArray("elements") ?: throw MapBadAnswer("no elements array")
        return (0 until elements.length()).mapNotNull { index ->
            val element = elements.optJSONObject(index) ?: return@mapNotNull null
            val center = element.optJSONObject("center")
            val lat = if (element.has("lat")) element.optDouble("lat") else center?.optDouble("lat") ?: Double.NaN
            val lon = if (element.has("lon")) element.optDouble("lon") else center?.optDouble("lon") ?: Double.NaN
            if (lat.isNaN() || lon.isNaN()) return@mapNotNull null
            val tags = element.optJSONObject("tags")
            // A nameless option cannot be read out as a choice; brand/operator is the useful label.
            val name = tags?.text("name") ?: tags?.text("brand") ?: tags?.text("operator")
                ?: return@mapNotNull null
            val address = listOfNotNull(tags?.text("addr:street"), tags?.text("addr:housenumber"))
                .joinToString(", ").ifEmpty { null }
            PoiCandidate(
                id = "osm:${element.optString("type")}/${element.optLong("id")}",
                name = name,
                kind = kind,
                lat = lat,
                lon = lon,
                address = address,
            )
        }
    }

    private companion object {
        const val TAG = "OverpassPoiClient"
        // Enough for the ranker to choose from; Overpass has no "nearest to this line" ordering.
        const val OVERPASS_LIMIT = 150
        val OVERPASS_FILTERS = mapOf(
            PoiKind.FUEL to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            PoiKind.CHARGING to listOf(
                """node["amenity"="charging_station"]""",
                """way["amenity"="charging_station"]""",
            ),
            PoiKind.FOOD to listOf(
                """node["amenity"="restaurant"]""",
                """node["amenity"="fast_food"]""",
            ),
            PoiKind.COFFEE to listOf("""node["amenity"="cafe"]"""),
            PoiKind.PARKING to listOf("""node["amenity"="parking"]""", """way["amenity"="parking"]"""),
            PoiKind.PHARMACY to listOf("""node["amenity"="pharmacy"]"""),
            PoiKind.TOILET to listOf("""node["amenity"="toilets"]"""),
            PoiKind.SUPERMARKET to listOf(
                """node["shop"="supermarket"]""",
                """way["shop"="supermarket"]""",
            ),
        )
    }
}
