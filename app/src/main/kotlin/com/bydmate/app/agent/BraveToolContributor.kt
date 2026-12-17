package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardSurfaceHints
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

/**
 * Base `brave_place_search` description (used alone or as the base when `place_details` is also
 * offered); [bravePlaceSearchDescription] appends the preference/fallback line when both tools
 * are offered.
 */
private const val PLACE_SEARCH_DESCRIPTION =
    "Area/near-me POI search: returns title, address, phone, today's hours, rating, categories, " +
        "coordinates (when available) and url; no travel time/route. Requires query, location, " +
        "or latitude+longitude."

/** Preference/fallback line appended only when both `place_details` and `brave_place_search` are offered. */
private const val PLACE_SEARCH_PREFERENCE_LINE =
    "For one specific named place, use place_details first. Use brave_place_search for " +
        "area/near-me searches, or when place_details is unavailable, finds no match, or returns " +
        "no phone for a requested call; pick from its matches before falling back."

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
 * location origin when available; the result then carries the additive `surface`/`hint` of that
 * attempt (shown, queued behind a foreground surface, unavailable or failed). A later
 * `place_details`/`call_place` for a returned place reuses the cache without another API call.
 *
 * The pack is advertised only while [SettingsRepository.KEY_BRAVE_API_KEY] is configured
 * ([available]); [execute] reads the key live again so a key removed mid-session fails closed.
 * `offeredInAutomation` is false because these calls spend the driver's paid Brave quota and an
 * automation has no user watching the bill. Every failure collapses to a fixed English JSON
 * error; raw Throwable messages and the API key never reach the model or the log.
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
                val presentation = bridgePlaceResults(list)
                placeResultsJson(list, presentation)
            },
            onFailure = { failureJson(it) },
        )
    }

    /** Caches the complete place candidates and emits the selected card for a single result. */
    private suspend fun bridgePlaceResults(
        places: List<BravePlace>,
    ): PlaceDetailsToolContributor.PlacePresentation? {
        val candidates = places.mapNotNull(::toPlaceCandidate)
        val atMs = nowMs()
        placeCandidates?.putSearchCandidates(city = null, candidates = candidates)
        val selected = candidates.singleOrNull() ?: return null
        return placeDetails?.presentResolved(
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

    /** Full Brave list plus the additive card disposition when a single result emitted a card. */
    private fun placeResultsJson(
        places: List<BravePlace>,
        presentation: PlaceDetailsToolContributor.PlacePresentation?,
    ): String {
        val base = BraveSearchClient.resultsJson(places.map { placeItem(it) })
        if (presentation == null) return base
        val disposition = presentation.disposition
        val hint = when (disposition) {
            CardDisposition.SHOWN ->
                "The place card is on screen; use only the facts in this result."
            CardDisposition.QUEUED -> CardSurfaceHints.QUEUED
            CardDisposition.FAILED -> CardSurfaceHints.FAILED
            CardDisposition.UNAVAILABLE -> CardSurfaceHints.UNAVAILABLE
        }
        return JSONObject(base)
            .put("surface", disposition.wire)
            .put("hint", hint)
            .toString()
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
            "Local businesses: ratings/reviews/hours/AI summaries. For web-style local info; " +
                "prefer place_details for one named place, brave_place_search for area POI search. " +
                "Not for named-place, area POI, charger or on-route queries; info only.",
            JSONObject()
                .put("query", prop("Query (max 400 chars, 50 words)"))
                .put("count", prop("Results 1-20, default 10", "integer"))
                .put("freshness", prop("Freshness: pd|pw|pm|py|YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country (default US)"))
                .put("search_lang", prop("Lang (default en)"))
                .put("ui_lang", prop("UI lang, default en-US"))
                .put("safesearch", prop("Safesearch: off|moderate|strict, default moderate"))
                .put("spellcheck", prop("Spellcheck, default true", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_NEWS,
            "Search news with freshness; results carry title, url, description and age. For " +
                "news/recent events; use web_search for general facts.",
            JSONObject()
                .put("query", prop("Query (max 400 chars, 50 words)"))
                .put("count", prop("Results 1-50, default 20", "integer"))
                .put("freshness", prop("Freshness: pd|pw|pm|py|YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country (default US)"))
                .put("search_lang", prop("Lang (default en)"))
                .put("ui_lang", prop("UI lang, default en-US"))
                .put("safesearch", prop("Safesearch: off|moderate|strict, default moderate"))
                .put("spellcheck", prop("Spellcheck, default true", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_VIDEO,
            "Search web videos; results carry title, url, description, age, creator and duration. " +
                "For video discovery; use youtube to play/search YouTube.",
            JSONObject()
                .put("query", prop("Query (max 400 chars, 50 words)"))
                .put("count", prop("Results 1-50, default 20", "integer"))
                .put("freshness", prop("Freshness: pd|pw|pm|py|YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("Country (default US)"))
                .put("search_lang", prop("Lang (default en)"))
                .put("ui_lang", prop("UI lang, default en-US"))
                .put("safesearch", prop("Safesearch: off|moderate|strict, default moderate"))
                .put("spellcheck", prop("Spellcheck, default true", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_IMAGE,
            "Search web images; results carry title, page url and image url. For explicit image " +
                "requests only; describe findings (images cannot be shown).",
            JSONObject()
                .put("query", prop("Query (max 400 chars, 50 words)"))
                .put("count", prop("Results 1-200, default 50", "integer"))
                .put("country", prop("Country (default US)"))
                .put("search_lang", prop("Lang (default en)"))
                .put("safesearch", prop("Safesearch: off|strict, default strict"))
                .put("spellcheck", prop("Spellcheck, default true", "boolean")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_PLACE,
            bravePlaceSearchDescription(placeDetailsAvailable = false),
            JSONObject()
                .put("query", prop("Query refining POI search (max 400 chars/50 words); omit for general POIs in the area."))
                .put("latitude", prop("Latitude (-90..90) with longitude.", "number"))
                .put("longitude", prop("Longitude (-180..180) with latitude.", "number"))
                .put("location", prop("Location string instead of lat/lon (e.g. 'san francisco ca')."))
                .put("radius", prop("Radius around coordinates, meters.", "integer"))
                .put("count", prop("Results 1-50, default 20.", "integer"))
                .put("country", prop("Country (2-letter), default US."))
                .put("search_lang", prop("Lang, default en."))
                .put("ui_lang", prop("UI lang, default en-US."))
                .put("units", prop("Units: metric|imperial, default metric."))
                .put("safesearch", prop("Safe search: off|moderate|strict, default strict."))
                .put("spellcheck", prop("Spellcheck, default true.", "boolean")),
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
        val ERROR_NO_KEY = ToolResultContract.error(
            "Brave Search unavailable: no key",
            "Ask the driver to add a Brave Search API key in Settings → Assistant, or use another available search tool.",
        )
        val ERROR_NO_QUERY = ToolResultContract.error(
            "query not specified",
            "Ask for the search terms, then call again with query.",
        )
        val ERROR_NEED_ANCHOR = ToolResultContract.error(
            "query or place not specified",
            "Provide a query or an anchor location, then call again.",
        )
        val ERROR_FAILED = ToolResultContract.error(
            "Brave search failed",
            "Tell the driver Brave search failed and try another available search tool once.",
        )
    }
}
