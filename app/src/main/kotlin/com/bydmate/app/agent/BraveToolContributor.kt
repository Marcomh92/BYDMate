package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.PlaceCandidate
import com.bydmate.app.agent.place.PlaceCandidateStore
import com.bydmate.app.agent.place.PlaceCardContext
import com.bydmate.app.agent.place.PlaceCardTarget
import com.bydmate.app.agent.place.PlaceDetailsToolContributor
import com.bydmate.app.agent.place.toPlaceDetails
import com.bydmate.app.agent.poi.BravePlace
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.BravePlaceQuery
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** `brave_place_search` description when `place_details` is not offered in the same schema set. */
private const val PLACE_SEARCH_DESCRIPTION =
    "Searches for points of interest (POIs) in a specified geographic area using Brave's Place " +
        "Search API. Returns title, address, phone, today's hours, rating, categories, coordinates " +
        "and url. At least one of query, location, or latitude+longitude is required."

/** Preference/fallback line appended only when both `place_details` and `brave_place_search` are offered. */
private const val PLACE_SEARCH_PREFERENCE_LINE =
    "Prefer place_details for one specific named place (address, hours, travel time, phone or a " +
        "call); use brave_place_search for area or near-me searches, or as the fallback when " +
        "place_details finds nothing."

/**
 * Description of `brave_place_search` for one session schema build: the base text alone when
 * [placeDetailsAvailable] is false; the base text plus the `place_details` preference/fallback
 * line when both place tools are offered.
 */
internal fun bravePlaceSearchDescription(placeDetailsAvailable: Boolean): String =
    if (placeDetailsAvailable) "$PLACE_SEARCH_DESCRIPTION $PLACE_SEARCH_PREFERENCE_LINE"
    else PLACE_SEARCH_DESCRIPTION

/**
 * Key-gated Brave Search tool pack: local, news, video, image and place search.
 *
 * The five tools are the supported subset of upstream `brave-search-mcp-server` v2.2.0 (the
 * other four — `brave_web_search`, `brave_llm_context`, `brave_answers`, deprecated
 * `brave_summarizer` — are deliberately not advertised: `web_search` uses `/res/v1/llm/context`
 * directly when the key is set). Descriptions, supported functional parameters and defaults follow
 * upstream where compatible. Documented deviations: MCP transport/header fields (`api-version`,
 * `accept`, `cache-control`, `user-agent`) stay on the HTTP client; Brave API parameters not
 * modelled by this pack (`offset`, `goggles`, `extra_snippets`, `geoloc`, `text_decorations`,
 * `result_filter`) are omitted, as is `units` on `brave_local_search`; descriptions are adapted
 * to the fields this client actually emits (no upstream Pro-plan or MCP-transport wording);
 * results are returned in full rather than byte-clipped; `brave_local_search` still calls
 * `/res/v1/web/search` with `result_filter=web,locations` as upstream does.
 *
 * `brave_place_search` additionally bridges its complete place results into the same
 * [PlaceCandidateStore] / Place card path as `place_details`: every result with finite
 * coordinates and a name is cached as a full PlaceDetails (backend phone and coordinates
 * included), and a single result emits its selected Place card for calling using the live
 * location origin when available; a later `place_details`/`call_place` for a returned place
 * reuses the cache without another API call.
 *
 * The pack is advertised only while [SettingsRepository.KEY_BRAVE_API_KEY] is configured
 * ([available]); [execute] reads the key live again so a key removed mid-session fails closed.
 * `offeredInAutomation` is false because these calls spend the driver's paid Brave quota and an
 * automation has no user watching the bill. Every failure collapses to a fixed Russian JSON error;
 * raw Throwable messages and the API key never reach the model or the log.
 */
@Singleton
@Suppress("TooManyFunctions") // five tool branches plus their schema and argument helpers
class BraveToolContributor @Inject constructor(
    private val search: BraveSearchClient,
    private val places: BravePlacePoiClient,
    private val settings: SettingsRepository,
) : AgentToolContributor {

    override val key: String = "brave"

    override val offeredInAutomation: Boolean = false

    /** Test seam for the single-result card context timestamp. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    // Method injection keeps the three-argument constructor for tests that only check the pack.
    private var placeCandidates: PlaceCandidateStore? = null
    private var placeDetails: PlaceDetailsToolContributor? = null
    private var turnGate: AgentTurnGate? = null
    private var location: CurrentLocationSource? = null

    /** Called by Hilt after construction; call manually in unit tests that reuse place results. */
    @Inject
    internal fun injectPlaceCandidates(store: PlaceCandidateStore) {
        placeCandidates = store
    }

    /** Called by Hilt after construction; supplies the live origin for a single-result Place card. */
    @Inject
    internal fun injectLocation(source: CurrentLocationSource) {
        location = source
    }

    /** Called by Hilt after construction; emits the selected Place card for single results. */
    @Inject
    internal fun injectPlaceDetails(placeDetails: PlaceDetailsToolContributor) {
        this.placeDetails = placeDetails
    }

    /** Called by Hilt after construction; stamps presented cards with the live turn id. */
    @Inject
    internal fun injectTurnGate(gate: AgentTurnGate) {
        turnGate = gate
    }

    override suspend fun available(): Boolean = readKey() != null

    override fun schemas(): List<JSONObject> = toolSchemas

    override fun supports(name: String): Boolean = name in TOOL_NAMES

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_LOCAL -> localSearch(args)
        TOOL_NEWS -> newsSearch(args)
        TOOL_VIDEO -> videoSearch(args)
        TOOL_IMAGE -> imageSearch(args)
        TOOL_PLACE -> placeSearch(args)
        else -> null
    }

    private suspend fun readKey(): String? = try {
        settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim().takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun localSearch(args: JSONObject): String {
        val query = args.optTrimmedString("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(
            args,
            maxCount = BraveSearchClient.MAX_LOCAL_COUNT,
            defaultCount = DEFAULT_LOCAL_COUNT,
            defaultSafeSearch = DEFAULT_SAFESEARCH,
        )
        return search.localSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun newsSearch(args: JSONObject): String {
        val query = args.optTrimmedString("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(
            args,
            maxCount = BraveSearchClient.MAX_NEWS_COUNT,
            defaultCount = DEFAULT_NEWS_COUNT,
            defaultSafeSearch = DEFAULT_SAFESEARCH,
        )
        return search.newsSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun videoSearch(args: JSONObject): String {
        val query = args.optTrimmedString("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(
            args,
            maxCount = BraveSearchClient.MAX_VIDEO_COUNT,
            defaultCount = DEFAULT_VIDEO_COUNT,
            defaultSafeSearch = DEFAULT_SAFESEARCH,
        )
        return search.videoSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun imageSearch(args: JSONObject): String {
        val query = args.optTrimmedString("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(
            args,
            maxCount = BraveSearchClient.MAX_IMAGE_COUNT,
            defaultCount = DEFAULT_IMAGE_COUNT,
            defaultSafeSearch = DEFAULT_IMAGE_SAFESEARCH,
        )
        return search.imageSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun placeSearch(args: JSONObject): String {
        val query = args.optTrimmedString("query")
        val location = args.optTrimmedString("location")
        val lat = args.optDouble("latitude", Double.NaN).takeIf { it.isFinite() }
        val lon = args.optDouble("longitude", Double.NaN).takeIf { it.isFinite() }
        val hasCoords = lat != null && lon != null
        if (query == null && location == null && !hasCoords) return ERROR_NEED_ANCHOR
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val radius = args.optDouble("radius", Double.NaN)
            .takeIf { it.isFinite() && it >= 0 }
            ?.coerceIn(0.0, MAX_RADIUS_METERS)
            ?.toInt()
        val queryParams = BravePlaceQuery(
            query = query,
            latitude = lat?.takeIf { lon != null },
            longitude = lon?.takeIf { lat != null },
            location = location,
            radiusMeters = radius,
            count = args.optInt("count", DEFAULT_PLACE_COUNT)
                .coerceIn(1, BraveSearchClient.MAX_PLACE_COUNT),
            country = args.optTrimmedString("country"),
            searchLang = braveSearchLang(args.optTrimmedString("search_lang")),
            uiLang = args.optTrimmedString("ui_lang"),
            units = args.optTrimmedString("units") ?: DEFAULT_PLACE_UNITS,
            safeSearch = args.optTrimmedString("safesearch") ?: DEFAULT_PLACE_SAFESEARCH,
            spellcheck = args.optBooleanOrNull("spellcheck") ?: DEFAULT_SPELLCHECK,
        )
        return places.placeSearch(apiKey, queryParams).fold(
            onSuccess = { list ->
                bridgePlaceResults(list)
                BraveSearchClient.resultsJson(list.map { placeItem(it) })
            },
            onFailure = { failureJson(it) },
        )
    }

    /** Caches the complete place candidates and emits the selected card for a single result. */
    private suspend fun bridgePlaceResults(places: List<BravePlace>) {
        val candidates = places.mapNotNull(::toPlaceCandidate)
        val atMs = nowMs()
        placeCandidates?.putSearchCandidates(city = null, candidates = candidates)
        val selected = candidates.singleOrNull() ?: return
        placeDetails?.presentResolved(
            target = PlaceCardTarget(
                place = selected.place,
                source = selected.source,
                origin = location?.current(),
                city = null,
            ),
            context = PlaceCardContext(
                toolName = TOOL_PLACE,
                atMs = atMs,
                turnId = turnGate?.currentTurnId() ?: 0L,
            ),
        )
    }

    private fun toPlaceCandidate(place: BravePlace): PlaceCandidate? {
        val details = place.toPlaceDetails() ?: return null
        val address = details.address
        val label = if (address == null) details.name else "${details.name}, $address"
        return PlaceCandidate(details, PLACE_SOURCE, label)
    }

    private fun optionsFrom(
        args: JSONObject,
        maxCount: Int,
        defaultCount: Int,
        defaultSafeSearch: String,
    ): BraveSearchOptions = BraveSearchOptions(
        count = args.optInt("count", defaultCount).coerceIn(1, maxCount),
        freshness = args.optTrimmedString("freshness"),
        country = args.optTrimmedString("country"),
        searchLang = braveSearchLang(args.optTrimmedString("search_lang")),
        uiLang = args.optTrimmedString("ui_lang"),
        safeSearch = args.optTrimmedString("safesearch") ?: defaultSafeSearch,
        spellcheck = args.optBooleanOrNull("spellcheck") ?: DEFAULT_SPELLCHECK,
    )

    private fun placeItem(place: BravePlace): JSONObject {
        val item = JSONObject().put("title", place.name)
        place.address?.takeIf { it.isNotBlank() }?.let { item.put("address", it) }
        place.phone?.takeIf { it.isNotBlank() }?.let { item.put("phone", it) }
        place.todayHours?.let { item.put("hours", it) }
        place.rating?.let { item.put("rating", it) }
        if (place.categories.isNotEmpty()) {
            item.put("categories", place.categories.joinToString(", "))
        }
        place.latitude?.let { item.put("lat", roundCoordinate(it)) }
        place.longitude?.let { item.put("lon", roundCoordinate(it)) }
        place.url?.takeIf { it.isNotBlank() }?.let { item.put("url", it) }
        return item
    }

    private fun roundCoordinate(value: Double): Double = Math.round(value * COORD_SCALE) / COORD_SCALE

    private fun failureJson(error: Throwable): String {
        if (error is CancellationException) throw error
        Log.w(TAG, "brave tool failed: ${error.javaClass.simpleName}")
        return ERROR_FAILED
    }

    private fun functionSchema(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): JSONObject = JSONObject().put("type", "function").put(
        "function",
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required)),
            ),
    )

    private fun prop(description: String, type: String = "string"): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private val toolSchemas: List<JSONObject> = listOf(
        functionSchema(
            TOOL_LOCAL,
            "Searches for local businesses and places with detailed information including ratings, hours, and AI-generated descriptions.",
            JSONObject()
                .put("query", prop("Search terms (max 400 chars, 50 words)"))
                .put("count", prop("Results per page 1-20, default 10", "integer"))
                .put("freshness", prop("Time filter: pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country code (default US)"))
                .put("search_lang", prop("Search language (default en)"))
                .put("ui_lang", prop("UI language (default en-US)"))
                .put("safesearch", prop("Content filtering: off|moderate|strict (default moderate)"))
                .put("spellcheck", prop("Enable spell checking (default true)", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_NEWS,
            "Searches for news articles with freshness controls; results carry title, url, description and age.",
            JSONObject()
                .put("query", prop("Search terms (max 400 chars, 50 words)"))
                .put("count", prop("Results per page 1-50, default 20", "integer"))
                .put("freshness", prop("Time filter: pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country code (default US)"))
                .put("search_lang", prop("Search language (default en)"))
                .put("ui_lang", prop("UI language (default en-US)"))
                .put("safesearch", prop("Content filtering: off|moderate|strict (default moderate)"))
                .put("spellcheck", prop("Enable spell checking (default true)", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_VIDEO,
            "Searches for videos; results carry title, url, description, age, creator and duration.",
            JSONObject()
                .put("query", prop("Search terms (max 400 chars, 50 words)"))
                .put("count", prop("Results per page 1-50, default 20", "integer"))
                .put("freshness", prop("Time filter: pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country code (default US)"))
                .put("search_lang", prop("Search language (default en)"))
                .put("ui_lang", prop("UI language (default en-US)"))
                .put("safesearch", prop("Content filtering: off|moderate|strict (default moderate)"))
                .put("spellcheck", prop("Enable spell checking (default true)", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_IMAGE,
            "Searches for images; results carry title, page url and image url.",
            JSONObject()
                .put("query", prop("Search terms (max 400 chars, 50 words)"))
                .put("count", prop("Results per page 1-200, default 50", "integer"))
                .put("country", prop("Country code (default US)"))
                .put("search_lang", prop("Search language (default en)"))
                .put("safesearch", prop("Content filtering: off|strict (default strict)"))
                .put("spellcheck", prop("Enable spell checking (default true)", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_PLACE,
            bravePlaceSearchDescription(placeDetailsAvailable = false),
            JSONObject()
                .put("query", prop("Query string used to refine the POI search (max 400 chars, 50 words). When omitted, returns general points of interest in the supplied area."))
                .put("latitude", prop("Latitude of the search center (-90 to 90). Typically paired with longitude.", "number"))
                .put("longitude", prop("Longitude of the search center (-180 to 180). Typically paired with latitude.", "number"))
                .put("location", prop("Location string as an alternative to latitude/longitude, e.g. 'san francisco ca united states' or 'tokyo japan'."))
                .put("radius", prop("Search radius around the supplied coordinates, in meters.", "integer"))
                .put("count", prop("Number of results to return 1-50, default 20.", "integer"))
                .put("country", prop("Two-letter country code (default US)."))
                .put("search_lang", prop("Search language (default en)."))
                .put("ui_lang", prop("UI language (default en-US)."))
                .put("units", prop("Distance units: metric or imperial (default metric)."))
                .put("safesearch", prop("Safe search level: off|moderate|strict (default strict)."))
                .put("spellcheck", prop("Whether to spellcheck the query (default true).", "boolean")),
        ),
    )

    internal companion object {
        const val TAG = "BraveTools"
        const val TOOL_LOCAL = "brave_local_search"
        const val TOOL_NEWS = "brave_news_search"
        const val TOOL_VIDEO = "brave_video_search"
        const val TOOL_IMAGE = "brave_image_search"
        const val TOOL_PLACE = "brave_place_search"
        val TOOL_NAMES = setOf(TOOL_LOCAL, TOOL_NEWS, TOOL_VIDEO, TOOL_IMAGE, TOOL_PLACE)

        // Defaults aligned with upstream brave-search-mcp-server v2.2.0.
        const val DEFAULT_LOCAL_COUNT = 10
        const val DEFAULT_NEWS_COUNT = 20
        const val DEFAULT_VIDEO_COUNT = 20
        const val DEFAULT_IMAGE_COUNT = 50
        const val DEFAULT_PLACE_COUNT = 20
        const val DEFAULT_SAFESEARCH = "moderate"
        const val DEFAULT_IMAGE_SAFESEARCH = "strict"
        const val DEFAULT_PLACE_SAFESEARCH = "strict"
        const val DEFAULT_PLACE_UNITS = "metric"
        const val DEFAULT_SPELLCHECK = true

        const val MAX_RADIUS_METERS = 1_000_000.0
        const val COORD_SCALE = 100_000.0
        const val PLACE_SOURCE = "brave"
        const val ERROR_NO_KEY = """{"error":"Brave Search недоступен: нет ключа"}"""
        const val ERROR_NO_QUERY = """{"error":"не указан запрос"}"""
        const val ERROR_NEED_ANCHOR = """{"error":"не указан запрос или место"}"""
        const val ERROR_FAILED = """{"error":"поиск Brave не удался"}"""
    }
}
