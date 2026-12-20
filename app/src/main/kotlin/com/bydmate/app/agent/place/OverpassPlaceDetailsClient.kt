package com.bydmate.app.agent.place

import android.util.Log
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.MapBadAnswer
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.mapOutcome
import com.bydmate.app.data.charging.monotonicMs
import com.bydmate.app.data.charging.text
import java.io.IOException
import java.util.Calendar
import java.util.Locale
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * OSM place details via Overpass — the no-key backend for `place_details`.
 *
 * Overpass has no geocoder: a lookup is a search around the current position for either a name
 * regex or a small bilingual category keyword map (pharmacy and its Russian counterpart, …). Opening hours come from
 * the `opening_hours` tag and are reduced to today's line by [OpeningHoursParser]; an unparseable
 * tag yields no hours rather than a guess. Phone is the first non-blank number from the `phone` or
 * `contact:phone` tag (OSM separates multiple numbers with `;`), trimmed, and stays null when
 * neither tag carries one.
 *
 * Same transport rules as `OverpassPoiClient`: form-encoded Overpass QL, shared User-Agent, a per
 * mirror timeout and one total deadline so a slow mirror leaves the next one its turn.
 */
@Singleton
@Suppress("TooManyFunctions") // search, transport, parsing and mapping helpers stay cohesive here
class OverpassPlaceDetailsClient @Inject constructor(
    private val http: OkHttpClient,
) {
    /** Test seams: mirrors tried in order, first clean answer wins. */
    internal var endpoints = listOf(
        "https://overpass.openstreetmap.fr/api/interpreter",
        "https://overpass-api.de/api/interpreter",
    )
    internal var callTimeoutMs = 4_000L
    internal var totalTimeoutMs = 10_000L
    internal var searchRadiusM = 15_000
    internal var calendar: () -> Calendar = { Calendar.getInstance() }

    /**
     * Places near [location] matching [query] by name or category, or a failure. When [city] is
     * given, entries whose OSM `addr:city` is present and does not match are dropped; entries
     * without `addr:city` are kept because the bounded search radius already limits scope. Never
     * returns more than [MAX_RESULTS], nearest first.
     */
    internal suspend fun search(
        query: String,
        location: RouteAnchor,
        city: String? = null,
    ): Result<List<PlaceDetails>> = withContext(Dispatchers.IO) {
        val result = withTimeoutOrNull(totalTimeoutMs) { queryAnyHost(query, location, city) }
            ?: Result.failure(PlaceTimeoutException())
        result
    }

    private suspend fun queryAnyHost(
        query: String,
        location: RouteAnchor,
        city: String?,
    ): Result<List<PlaceDetails>> {
        val body = FormBody.Builder().add("data", queryOf(query, location)).build()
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
                    parse(host, resp.body?.string().orEmpty(), location, city)
                }
                Log.i(TAG, "place $host: ok, ${places.size} places, ${monotonicMs() - startedAt}ms")
                return Result.success(places)
            } catch (e: IOException) {
                // A cancel that raced the failure: stop here instead of trying the next server.
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "place $host: ${mapOutcome(e)}, ${monotonicMs() - startedAt}ms")
                lastError = e
            } catch (e: CancellationException) {
                Log.i(TAG, "place $host: cancelled after ${monotonicMs() - startedAt}ms, in-flight call dropped")
                throw e
            }
        }
        return Result.failure(IOException("OSM servers unavailable: ${lastError?.let(::mapOutcome)}"))
    }

    private fun queryOf(query: String, location: RouteAnchor): String {
        val around = "(around:$searchRadiusM,${location.lat},${location.lon})"
        val filters = (categoryFiltersOf(query) ?: nameFiltersOf(query))
            .joinToString("") { "$it$around;" }
        return "[out:json][timeout:8];($filters);out center $OVERPASS_LIMIT;"
    }

    /** Category keywords map to one Overpass tag family; anything else is a name search. */
    private fun categoryFiltersOf(query: String): List<String>? {
        val normalized = query.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
        if (normalized.isEmpty()) return null
        val stripped = normalized.split(' ').filter { it.isNotEmpty() && it !in FILLER_WORDS }.joinToString(" ")
        return CATEGORY_FILTERS[stripped]
    }

    private fun nameFiltersOf(query: String): List<String> {
        // Choice labels are "name, address"; search the leading name segment, not the whole label.
        val name = query.trim().substringBefore(',').trim().ifEmpty { query.trim() }
        val escaped = escapeRegex(name)
        return listOf(
            """node["name"~"$escaped",i]""",
            """node["brand"~"$escaped",i]""",
            """way["name"~"$escaped",i]""",
            """way["brand"~"$escaped",i]""",
        )
    }

    private fun escapeRegex(value: String): String = buildString {
        for (ch in value) {
            if (ch in REGEX_SPECIALS) append('\\')
            append(ch)
        }
    }

    /** Overpass reports runtime errors inside a 200 answer via `remark`: that is a failed server. */
    private fun parse(
        host: String,
        body: String,
        location: RouteAnchor,
        city: String?,
    ): List<PlaceDetails> {
        val json = JSONObject(body)
        val remark = json.optString("remark")
        // The remark can echo the query and the bounding box: log that it happened, not its text.
        if (remark.isNotEmpty()) Log.i(TAG, "place $host remark present, len=${remark.length}")
        if (remark.contains("error", ignoreCase = true)) throw MapBadAnswer("remark error")
        val elements = json.optJSONArray("elements") ?: throw MapBadAnswer("no elements array")
        val today = calendar()
        val places = (0 until elements.length()).mapNotNull { index ->
            elements.optJSONObject(index)?.let { placeOf(it, city, today) }
        }
        return places
            .sortedBy { PlaceGeometry.distanceMeters(location.lat, location.lon, it.lat, it.lon) }
            .take(MAX_RESULTS)
    }

    private fun placeOf(
        element: JSONObject,
        city: String?,
        today: Calendar,
    ): PlaceDetails? {
        val (lat, lon) = coordinatesOf(element) ?: return null
        val tags = element.optJSONObject("tags") ?: return null
        if (city != null && !matchesCity(tags, city)) return null
        val rawName = nameOf(tags) ?: return null
        val name = rawName.trim()
        if (name.isEmpty()) return null
        return PlaceDetails(
            id = "osm:${element.optString("type")}/${element.optLong("id")}",
            name = name,
            address = addressOf(tags)?.trim()?.takeIf { it.isNotEmpty() },
            lat = lat,
            lon = lon,
            hoursToday = tags.text("opening_hours")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { OpeningHoursParser.today(it, today) }
                ?.trim()
                ?.takeIf { it.isNotEmpty() },
            phone = phoneOf(tags),
        )
    }

    /** Returns the first non-blank `;`-separated number from `phone` or `contact:phone`, or null. */
    private fun phoneOf(tags: JSONObject): String? =
        listOf(tags.text("phone"), tags.text("contact:phone"))
            .firstNotNullOfOrNull { raw -> raw?.split(';')?.firstNotNullOfOrNull(::placePhone) }

    private fun coordinatesOf(element: JSONObject): Pair<Double, Double>? {
        val center = element.optJSONObject("center")
        val lat = if (element.has("lat")) element.optDouble("lat") else center?.optDouble("lat") ?: Double.NaN
        val lon = if (element.has("lon")) element.optDouble("lon") else center?.optDouble("lon") ?: Double.NaN
        if (!lat.isFinite() || !lon.isFinite()) return null
        return lat to lon
    }

    private fun nameOf(tags: JSONObject): String? =
        tags.text("name") ?: tags.text("brand") ?: tags.text("operator")

    private fun addressOf(tags: JSONObject): String? =
        listOfNotNull(tags.text("addr:street"), tags.text("addr:housenumber"))
            .joinToString(", ").ifEmpty { null }

    private fun matchesCity(tags: JSONObject, city: String): Boolean {
        val wanted = city.trim().lowercase(Locale.ROOT)
        if (wanted.isEmpty()) return true
        val tagCity = tags.text("addr:city")?.trim()?.lowercase(Locale.ROOT) ?: return true
        return tagCity == wanted
    }

    private companion object {
        const val TAG = "OverpassPlaceDetails"
        const val OVERPASS_LIMIT = 150
        const val MAX_RESULTS = 5
        val REGEX_SPECIALS = setOf('\\', '"', '.', '^', '$', '|', '?', '*', '+', '(', ')', '[', ']', '{', '}')

        val FILLER_WORDS = setOf(
            "рядом", "поблизости", "ближайшая", "ближайший", "ближайшее",
            "near", "nearby", "around", "me", "мне", "здесь", "тут",
        )

        /** Bilingual category words → Overpass tag filters; matched only when the query is the category itself. */
        val CATEGORY_FILTERS: Map<String, List<String>> = mapOf(
            "аптека" to listOf("""node["amenity"="pharmacy"]""", """way["amenity"="pharmacy"]"""),
            "аптеку" to listOf("""node["amenity"="pharmacy"]""", """way["amenity"="pharmacy"]"""),
            "pharmacy" to listOf("""node["amenity"="pharmacy"]""", """way["amenity"="pharmacy"]"""),
            "заправка" to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            "заправку" to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            "азс" to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            "fuel" to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            "gas station" to listOf("""node["amenity"="fuel"]""", """way["amenity"="fuel"]"""),
            "зарядка" to listOf(
                """node["amenity"="charging_station"]""",
                """way["amenity"="charging_station"]""",
            ),
            "зарядку" to listOf(
                """node["amenity"="charging_station"]""",
                """way["amenity"="charging_station"]""",
            ),
            "charging" to listOf(
                """node["amenity"="charging_station"]""",
                """way["amenity"="charging_station"]""",
            ),
            "кафе" to listOf("""node["amenity"="cafe"]""", """way["amenity"="cafe"]"""),
            "кофейня" to listOf("""node["amenity"="cafe"]""", """way["amenity"="cafe"]"""),
            "cafe" to listOf("""node["amenity"="cafe"]""", """way["amenity"="cafe"]"""),
            "coffee" to listOf("""node["amenity"="cafe"]""", """way["amenity"="cafe"]"""),
            "ресторан" to listOf(
                """node["amenity"="restaurant"]""",
                """node["amenity"="fast_food"]""",
            ),
            "restaurant" to listOf(
                """node["amenity"="restaurant"]""",
                """node["amenity"="fast_food"]""",
            ),
            "еда" to listOf("""node["amenity"="restaurant"]""", """node["amenity"="fast_food"]"""),
            "food" to listOf("""node["amenity"="restaurant"]""", """node["amenity"="fast_food"]"""),
            "парковка" to listOf("""node["amenity"="parking"]""", """way["amenity"="parking"]"""),
            "parking" to listOf("""node["amenity"="parking"]""", """way["amenity"="parking"]"""),
            "туалет" to listOf("""node["amenity"="toilets"]""", """way["amenity"="toilets"]"""),
            "toilet" to listOf("""node["amenity"="toilets"]""", """way["amenity"="toilets"]"""),
            "магазин" to listOf("""node["shop"="supermarket"]""", """way["shop"="supermarket"]"""),
            "супермаркет" to listOf("""node["shop"="supermarket"]""", """way["shop"="supermarket"]"""),
            "supermarket" to listOf("""node["shop"="supermarket"]""", """way["shop"="supermarket"]"""),
        )
    }
}
