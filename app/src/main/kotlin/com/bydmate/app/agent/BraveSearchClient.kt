package com.bydmate.app.agent

import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.text
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Language codes Brave accepts in its `search_lang` query parameter. Brave rejects codes outside
 * this allowlist, so callers omit unsupported languages instead of sending them.
 */
internal val BRAVE_SEARCH_LANGS = setOf("ar", "de", "en", "es", "nl", "pl", "ro", "ru", "tr", "uk")

/**
 * Normalized `search_lang` value accepted by Brave: trimmed, lowercase, and only when it is in
 * [BRAVE_SEARCH_LANGS]; anything else is omitted from the request.
 */
internal fun braveSearchLang(raw: String?): String? =
    raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it in BRAVE_SEARCH_LANGS }

/** Query options shared by the Brave web-style tools (the upstream web-search option subset). */
internal data class BraveSearchOptions(
    val count: Int = DEFAULT_RESULT_COUNT,
    val freshness: String? = null,
    val country: String? = null,
    val searchLang: String? = null,
    val uiLang: String? = null,
    val safeSearch: String? = null,
    val spellcheck: Boolean? = null,
) {
    companion object {
        /** Upstream `brave_web_search` default page size; the local tool shares its option set. */
        const val DEFAULT_RESULT_COUNT = 10
    }
}

/**
 * Request options of the `web_search` Brave grounding path (`/res/v1/llm/context`): the focused
 * subset the keyed tool schema exposes plus [searchLang], which the app derives from its locale
 * rather than exposing to the model. [count] and [maximumNumberOfTokens] are clamped to the
 * app-approved schema ranges ([MAX_COUNT], [MIN_TOKENS]..[MAX_TOKENS]); Brave's own token range is
 * wider, so 8192 is the approved contract maximum, not a provider limit.
 */
data class BraveLlmContextOptions(
    val count: Int = DEFAULT_COUNT,
    val maximumNumberOfTokens: Int = DEFAULT_MAX_TOKENS,
    val freshness: String? = null,
    val country: String? = null,
    val searchLang: String? = null,
    val spellcheck: Boolean? = null,
) {
    companion object {
        const val DEFAULT_COUNT = 4
        const val MAX_COUNT = 50
        const val DEFAULT_MAX_TOKENS = 4096
        const val MIN_TOKENS = 1024
        const val MAX_TOKENS = 8192
    }
}

/**
 * Endpoint-specific request shape for the Brave web-style search endpoints: [maxCount] clamps the
 * page size, [resultFilter] adds `result_filter` when set, and the two flags drop query parameters
 * the endpoint does not accept.
 */
private data class SearchEndpointSpec(
    val maxCount: Int,
    val resultFilter: String? = null,
    val includeFreshness: Boolean = true,
    val includeUiLang: Boolean = true,
)

/**
 * Brave Search API client (BYOK) for `web_search` (`llm_context`) and the Brave MCP-style tools.
 *
 * Results are parsed in full: there is no local byte, item or snippet clipping, so only the
 * requested `count` / `maximum_number_of_tokens` bound the output. The API key travels only in the
 * `X-Subscription-Token` header and is never logged.
 */
@Singleton
@Suppress("TooManyFunctions") // one client per endpoint family plus their full-result parsers
class BraveSearchClient @Inject constructor(private val http: OkHttpClient) {
    internal var endpoint: String = BASE_URL
    internal var callTimeoutMs: Long = DEFAULT_TIMEOUT_MS

    /**
     * `web_search` grounding context. An empty 200 answer is a success with no results; [options]
     * is the only depth control ([count], [BraveLlmContextOptions.maximumNumberOfTokens]).
     */
    suspend fun llmContext(
        apiKey: String,
        query: String,
        options: BraveLlmContextOptions = BraveLlmContextOptions(),
    ): Result<String> = getBody(apiKey, PATH_LLM_CONTEXT, llmContextParams(query, options))
        .mapCatching { body -> parseLlmContext(body) }

    /** Localized web + locations search. Falls back to plain web results when no locations came back. */
    internal suspend fun localSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> {
        val body = getBody(
            apiKey,
            PATH_WEB_SEARCH,
            searchParams(query, options, SearchEndpointSpec(maxCount = MAX_LOCAL_COUNT, resultFilter = "web,locations")),
        ).getOrElse { return Result.failure(it) }
        return try {
            Result.success(parseLocal(apiKey, body))
        } catch (e: CancellationException) {
            throw e
        } catch (e: JSONException) {
            Result.failure(e)
        }
    }

    internal suspend fun newsSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> = getBody(
        apiKey,
        PATH_NEWS_SEARCH,
        searchParams(query, options, SearchEndpointSpec(maxCount = MAX_NEWS_COUNT)),
    ).mapCatching { body -> parseNews(body) }

    internal suspend fun videoSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> = getBody(
        apiKey,
        PATH_VIDEO_SEARCH,
        searchParams(query, options, SearchEndpointSpec(maxCount = MAX_VIDEO_COUNT)),
    ).mapCatching { body -> parseVideo(body) }

    internal suspend fun imageSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> = getBody(
        apiKey,
        PATH_IMAGE_SEARCH,
        searchParams(
            query,
            options,
            SearchEndpointSpec(
                maxCount = MAX_IMAGE_COUNT,
                includeFreshness = false,
                includeUiLang = false,
            ),
        ),
    ).mapCatching { body -> parseImages(body) }

    private fun llmContextParams(
        query: String,
        options: BraveLlmContextOptions,
    ): List<Pair<String, String>> = buildList {
        add("q" to query)
        add("count" to options.count.coerceIn(1, BraveLlmContextOptions.MAX_COUNT).toString())
        val tokens = options.maximumNumberOfTokens
            .coerceIn(BraveLlmContextOptions.MIN_TOKENS, BraveLlmContextOptions.MAX_TOKENS)
        add("maximum_number_of_tokens" to tokens.toString())
        options.freshness?.trim()?.takeIf { it.isNotEmpty() }?.let { add("freshness" to it) }
        options.country?.trim()?.takeIf { it.isNotEmpty() }?.let { add("country" to it) }
        braveSearchLang(options.searchLang)?.let { add("search_lang" to it) }
        options.spellcheck?.let { add("spellcheck" to it.toString()) }
    }

    private suspend fun getBody(
        apiKey: String,
        path: String,
        params: List<Pair<String, String>>,
    ): Result<String> = try {
        val key = apiKey.trim()
        if (key.isEmpty()) throw IOException("missing key")
        val url = (endpoint.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", key)
            .header("User-Agent", MAP_USER_AGENT)
            .build()
        val client = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
        val body = client.newCall(request).awaitRead { resp ->
            resp.body?.string().takeUnless { it.isNullOrBlank() } ?: throw IOException("empty body")
        }
        Result.success(body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        Result.failure(e)
    } catch (e: IllegalArgumentException) {
        Result.failure(e)
    }

    private fun searchParams(
        query: String,
        options: BraveSearchOptions,
        spec: SearchEndpointSpec,
    ): List<Pair<String, String>> = buildList {
        add("q" to query)
        add("count" to options.count.coerceIn(1, spec.maxCount).toString())
        spec.resultFilter?.let { add("result_filter" to it) }
        if (spec.includeFreshness) options.freshness?.trim()?.takeIf { it.isNotEmpty() }?.let { add("freshness" to it) }
        options.country?.trim()?.takeIf { it.isNotEmpty() }?.let { add("country" to it) }
        braveSearchLang(options.searchLang)?.let { add("search_lang" to it) }
        if (spec.includeUiLang) options.uiLang?.trim()?.takeIf { it.isNotEmpty() }?.let { add("ui_lang" to it) }
        options.safeSearch?.trim()?.takeIf { it.isNotEmpty() }?.let { add("safesearch" to it) }
        options.spellcheck?.let { add("spellcheck" to it.toString()) }
    }

    private fun parseLlmContext(body: String): String {
        val grounding = JSONObject(body).optJSONObject("grounding")
        val items = ArrayList<JSONObject>()
        grounding?.optJSONArray("generic")?.let { appendLlmItems(items, it) }
        grounding?.optJSONObject("poi")?.let { llmItem(it) }?.let { items += it }
        grounding?.optJSONArray("map")?.let { appendLlmItems(items, it) }
        return resultsJson(items)
    }

    private fun appendLlmItems(target: MutableList<JSONObject>, array: JSONArray) {
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { llmItem(it) }?.let { target += it }
        }
    }

    private fun llmItem(obj: JSONObject): JSONObject? {
        val url = obj.text("url")?.trim().orEmpty()
        if (url.isEmpty()) return null
        val title = obj.text("title")?.trim().orEmpty().ifEmpty {
            obj.text("name")?.trim().orEmpty().ifEmpty { url }
        }
        val snippets = buildList {
            val array = obj.optJSONArray("snippets")
            if (array != null) {
                for (i in 0 until array.length()) {
                    if (array.isNull(i)) continue
                    array.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        }
        return JSONObject()
            .put("title", title)
            .put("url", url)
            .put("text", snippets.joinToString("\n"))
    }

    private suspend fun parseLocal(apiKey: String, body: String): String {
        val root = JSONObject(body)
        val locations = root.optJSONObject("locations")?.optJSONArray("results")
        val locationItems = if (locations != null && locations.length() > 0) {
            val ids = extractIds(locations)
            val descriptions = if (ids.isEmpty()) emptyMap() else fetchDescriptions(apiKey, ids)
            locationItems(locations, descriptions)
        } else {
            emptyList()
        }
        if (locationItems.isNotEmpty()) return resultsJson(locationItems)
        return resultsJson(webItems(root.optJSONObject("web")?.optJSONArray("results")))
    }

    private fun extractIds(locations: JSONArray): List<String> = buildList {
        for (i in 0 until locations.length()) {
            val id = locations.optJSONObject(i)?.text("id")?.trim().orEmpty()
            if (id.isNotEmpty() && id !in this) add(id)
            if (size >= DESCRIPTIONS_LIMIT) break
        }
    }

    private suspend fun fetchDescriptions(apiKey: String, ids: List<String>): Map<String, String> {
        val body = getBody(
            apiKey,
            PATH_LOCAL_DESCRIPTIONS,
            ids.map { "ids" to it },
        ).getOrNull() ?: return emptyMap()
        val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, String>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val id = item.text("id")?.trim().orEmpty()
            val description = item.text("description")?.trim().orEmpty()
            if (id.isNotEmpty() && description.isNotEmpty()) out[id] = description
        }
        return out
    }

    private fun locationItems(locations: JSONArray, descriptions: Map<String, String>): List<JSONObject> =
        itemsOf(locations) { obj ->
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty()) return@itemsOf null
            val out = JSONObject().put("title", title)
            obj.text("url")?.trim()?.takeIf { it.isNotEmpty() }?.let { out.put("url", it) }
            val id = obj.text("id")?.trim().orEmpty()
            val description = descriptions[id] ?: obj.text("description")?.trim().orEmpty()
            description.takeIf { it.isNotEmpty() }?.let { out.put("description", it) }
            obj.optJSONObject("postal_address")?.text("displayAddress")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("address", it) }
            obj.optJSONObject("contact")?.text("telephone")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("phone", it) }
            currentDayHours(obj.optJSONObject("opening_hours"))?.let { out.put("hours", it) }
            obj.optJSONObject("rating")?.text("ratingValue")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("rating", it) }
            out
        }

    private fun webItems(web: JSONArray?): List<JSONObject> {
        web ?: return emptyList()
        return itemsOf(web) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", title.ifEmpty { url })
                .put("url", url)
                .put("description", obj.text("description").orEmpty())
        }
    }

    private fun parseNews(body: String): String = resultsJson(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", title.ifEmpty { url })
                .put("url", url)
                .put("description", obj.text("description").orEmpty())
                .put("age", obj.text("age").orEmpty())
        },
    )

    private fun parseVideo(body: String): String = resultsJson(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            val video = obj.optJSONObject("video")
            JSONObject()
                .put("title", title.ifEmpty { url })
                .put("url", url)
                .put("description", obj.text("description").orEmpty())
                .put("age", obj.text("age").orEmpty())
                .put("creator", video?.text("creator") ?: obj.text("creator").orEmpty())
                .put("duration", video?.text("duration") ?: obj.text("duration").orEmpty())
        },
    )

    private fun parseImages(body: String): String = resultsJson(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val imageUrl = obj.optJSONObject("properties")?.text("url")?.trim().orEmpty()
            val pageUrl = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (imageUrl.isEmpty() && pageUrl.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", title.ifEmpty { pageUrl })
                .put("url", pageUrl)
                .put("image", imageUrl)
        },
    )

    private inline fun itemsOf(array: JSONArray?, mapper: (JSONObject) -> JSONObject?): List<JSONObject> {
        array ?: return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let(mapper)?.let { add(it) }
            }
        }
    }

    companion object {
        internal const val BASE_URL = "https://api.search.brave.com"
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val PATH_LLM_CONTEXT = "/res/v1/llm/context"
        private const val PATH_WEB_SEARCH = "/res/v1/web/search"
        private const val PATH_LOCAL_DESCRIPTIONS = "/res/v1/local/descriptions"
        private const val PATH_NEWS_SEARCH = "/res/v1/news/search"
        private const val PATH_VIDEO_SEARCH = "/res/v1/videos/search"
        private const val PATH_IMAGE_SEARCH = "/res/v1/images/search"
        private const val DESCRIPTIONS_LIMIT = 20
        internal const val MAX_LOCAL_COUNT = 20
        internal const val MAX_NEWS_COUNT = 50
        internal const val MAX_VIDEO_COUNT = 50
        internal const val MAX_IMAGE_COUNT = 200
        internal const val MAX_PLACE_COUNT = 50
        internal const val CLOSED_TODAY = "закрыто"

        /**
         * Today's intervals from `opening_hours.current_day`. Null when the hours block or its
         * `current_day` key is absent, or the array has no usable interval; [CLOSED_TODAY] when the
         * array is explicitly empty.
         */
        internal fun currentDayHours(openingHours: JSONObject?): String? {
            if (openingHours == null) return null
            val today = openingHours.optJSONArray("current_day") ?: return null
            if (today.length() == 0) return CLOSED_TODAY
            val intervals = buildList {
                for (i in 0 until today.length()) {
                    val entry = today.optJSONObject(i) ?: continue
                    val opens = entry.text("opens")?.trim().orEmpty()
                    val closes = entry.text("closes")?.trim().orEmpty()
                    if (opens.isNotEmpty() && closes.isNotEmpty()) add("$opens–$closes")
                }
            }
            return intervals.joinToString(", ").ifEmpty { null }
        }

        /** Full result list as the tool JSON `{"results":[...]}`: every item, no byte or item cap. */
        internal fun resultsJson(items: List<JSONObject>): String =
            JSONObject().put("results", JSONArray(items)).toString()
    }
}

/** Trimmed non-blank string argument for [name]; null when absent, JSON null or blank. */
internal fun JSONObject.optTrimmedString(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }

/**
 * Strict optional boolean argument for [name]: a JSON boolean or a `"true"`/`"false"` string,
 * any other shape is treated as absent. `org.json`'s `optBoolean` would turn an unexpected value
 * into `false`, which silently disables the flag instead of falling back to the default.
 */
internal fun JSONObject.optBooleanOrNull(name: String): Boolean? {
    if (!has(name) || isNull(name)) return null
    return when (val value = opt(name)) {
        is Boolean -> value
        is String -> when (value.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}
