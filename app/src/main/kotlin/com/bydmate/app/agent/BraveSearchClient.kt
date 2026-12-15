package com.bydmate.app.agent

import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.text
import java.io.IOException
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

/** Query options shared by the Brave web-style tools. */
internal data class BraveSearchOptions(
    val count: Int = DEFAULT_RESULT_COUNT,
    val freshness: String? = null,
    val country: String? = null,
    val searchLang: String? = null,
    val safeSearch: String? = null,
) {
    companion object {
        const val DEFAULT_RESULT_COUNT = 5
    }
}

/**
 * Brave Search API client (BYOK) for `web_search` (`llm_context`) and the Brave MCP-style tools.
 *
 * Results are pre-compacted to stay under the tool append cap (~1,200 bytes) so the orchestrator
 * does not have to truncate the JSON. The API key travels only in the `X-Subscription-Token` header
 * and is never logged.
 */
@Singleton
@Suppress("TooManyFunctions") // one client per endpoint family plus their compact parsers
class BraveSearchClient @Inject constructor(private val http: OkHttpClient) {
    internal var endpoint: String = BASE_URL
    internal var callTimeoutMs: Long = DEFAULT_TIMEOUT_MS

    /** `web_search` grounding context. An empty 200 answer is a success with no results. */
    suspend fun llmContext(apiKey: String, query: String): Result<String> = getBody(
        apiKey,
        PATH_LLM_CONTEXT,
        listOf(
            "q" to query,
            "count" to LLM_CONTEXT_COUNT.toString(),
            "maximum_number_of_tokens" to LLM_CONTEXT_TOKENS.toString(),
        ),
    ).mapCatching { body -> parseLlmContext(body) }

    /** Localized web + locations search. Falls back to plain web results when no locations came back. */
    internal suspend fun localSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> {
        val body = getBody(
            apiKey,
            PATH_WEB_SEARCH,
            searchParams(query, options, resultFilter = "web,locations", maxCount = MAX_LOCAL_COUNT),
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
        searchParams(query, options, maxCount = MAX_NEWS_COUNT),
    ).mapCatching { body -> parseNews(body) }

    internal suspend fun videoSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> = getBody(
        apiKey,
        PATH_VIDEO_SEARCH,
        searchParams(query, options, maxCount = MAX_VIDEO_COUNT),
    ).mapCatching { body -> parseVideo(body) }

    internal suspend fun imageSearch(
        apiKey: String,
        query: String,
        options: BraveSearchOptions,
    ): Result<String> = getBody(
        apiKey,
        PATH_IMAGE_SEARCH,
        searchParams(query, options, maxCount = MAX_IMAGE_COUNT, includeFreshness = false),
    ).mapCatching { body -> parseImages(body) }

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
        resultFilter: String? = null,
        maxCount: Int,
        includeFreshness: Boolean = true,
    ): List<Pair<String, String>> = buildList {
        add("q" to query)
        add("count" to options.count.coerceIn(1, maxCount).toString())
        resultFilter?.let { add("result_filter" to it) }
        if (includeFreshness) options.freshness?.trim()?.takeIf { it.isNotEmpty() }?.let { add("freshness" to it) }
        options.country?.trim()?.takeIf { it.isNotEmpty() }?.let { add("country" to it) }
        options.searchLang?.trim()?.takeIf { it.isNotEmpty() }?.let { add("search_lang" to it) }
        options.safeSearch?.trim()?.takeIf { it.isNotEmpty() }?.let { add("safesearch" to it) }
    }

    private fun parseLlmContext(body: String): String {
        val grounding = JSONObject(body).optJSONObject("grounding")
        val items = ArrayList<JSONObject>()
        grounding?.optJSONArray("generic")?.let { appendLlmItems(items, it) }
        grounding?.optJSONObject("poi")?.let { llmItem(it) }?.let { items += it }
        grounding?.optJSONArray("map")?.let { appendLlmItems(items, it) }
        return compactResults(items)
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
            .put("title", clip(title, MAX_TITLE))
            .put("url", clip(url, MAX_URL))
            .put("text", clip(snippets.joinToString("\n"), MAX_TEXT))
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
        if (locationItems.isNotEmpty()) return compactResults(locationItems)
        return compactResults(webItems(root.optJSONObject("web")?.optJSONArray("results")))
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
            val out = JSONObject().put("title", clip(title, MAX_TITLE))
            obj.text("url")?.trim()?.takeIf { it.isNotEmpty() }?.let { out.put("url", clip(it, MAX_URL)) }
            val id = obj.text("id")?.trim().orEmpty()
            val description = descriptions[id] ?: obj.text("description")?.trim().orEmpty()
            description.takeIf { it.isNotEmpty() }?.let { out.put("description", clip(it, MAX_TEXT)) }
            obj.optJSONObject("postal_address")?.text("displayAddress")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("address", clip(it, MAX_ADDRESS)) }
            obj.optJSONObject("contact")?.text("telephone")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("phone", clip(it, MAX_PHONE)) }
            currentDayHours(obj.optJSONObject("opening_hours"))?.let { out.put("hours", clip(it, MAX_HOURS)) }
            obj.optJSONObject("rating")?.text("ratingValue")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { out.put("rating", clip(it, MAX_RATING)) }
            out
        }

    private fun webItems(web: JSONArray?): List<JSONObject> {
        web ?: return emptyList()
        return itemsOf(web) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", clip(title.ifEmpty { url }, MAX_TITLE))
                .put("url", clip(url, MAX_URL))
                .put("description", clip(obj.text("description").orEmpty(), MAX_TEXT))
        }
    }

    private fun parseNews(body: String): String = compactResults(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", clip(title.ifEmpty { url }, MAX_TITLE))
                .put("url", clip(url, MAX_URL))
                .put("description", clip(obj.text("description").orEmpty(), MAX_TEXT))
                .put("age", clip(obj.text("age").orEmpty(), MAX_AGE))
        },
    )

    private fun parseVideo(body: String): String = compactResults(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val url = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (title.isEmpty() && url.isEmpty()) return@itemsOf null
            val video = obj.optJSONObject("video")
            JSONObject()
                .put("title", clip(title.ifEmpty { url }, MAX_TITLE))
                .put("url", clip(url, MAX_URL))
                .put("description", clip(obj.text("description").orEmpty(), MAX_TEXT))
                .put("age", clip(obj.text("age").orEmpty(), MAX_AGE))
                .put("creator", clip(video?.text("creator") ?: obj.text("creator").orEmpty(), MAX_CREATOR))
                .put("duration", clip(video?.text("duration") ?: obj.text("duration").orEmpty(), MAX_DURATION))
        },
    )

    private fun parseImages(body: String): String = compactResults(
        itemsOf(JSONObject(body).optJSONArray("results")) { obj ->
            val imageUrl = obj.optJSONObject("properties")?.text("url")?.trim().orEmpty()
            val pageUrl = obj.text("url")?.trim().orEmpty()
            val title = obj.text("title")?.trim().orEmpty()
            if (imageUrl.isEmpty() && pageUrl.isEmpty()) return@itemsOf null
            JSONObject()
                .put("title", clip(title.ifEmpty { pageUrl }, MAX_TITLE))
                .put("url", clip(pageUrl, MAX_URL))
                .put("image", clip(imageUrl, MAX_URL))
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
        internal const val MAX_OUTPUT_BYTES = 1_150
        internal const val MAX_OUTPUT_ITEMS = 5
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val PATH_LLM_CONTEXT = "/res/v1/llm/context"
        private const val PATH_WEB_SEARCH = "/res/v1/web/search"
        private const val PATH_LOCAL_DESCRIPTIONS = "/res/v1/local/descriptions"
        private const val PATH_NEWS_SEARCH = "/res/v1/news/search"
        private const val PATH_VIDEO_SEARCH = "/res/v1/videos/search"
        private const val PATH_IMAGE_SEARCH = "/res/v1/images/search"
        private const val LLM_CONTEXT_COUNT = 5
        private const val LLM_CONTEXT_TOKENS = 4096
        private const val DESCRIPTIONS_LIMIT = 20
        internal const val MAX_LOCAL_COUNT = 20
        internal const val MAX_NEWS_COUNT = 50
        internal const val MAX_VIDEO_COUNT = 50
        internal const val MAX_IMAGE_COUNT = 200
        internal const val MAX_PLACE_COUNT = 50
        internal const val MAX_TITLE = 90
        internal const val MAX_URL = 120
        internal const val MAX_TEXT = 180
        internal const val MAX_ADDRESS = 120
        internal const val MAX_PHONE = 40
        internal const val MAX_AGE = 40
        internal const val MAX_CREATOR = 60
        internal const val MAX_DURATION = 20
        internal const val MAX_HOURS = 40
        internal const val MAX_RATING = 16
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

        /** Compact result list; stops adding entries before the JSON exceeds [MAX_OUTPUT_BYTES]. */
        internal fun compactResults(items: List<JSONObject>): String {
            val chosen = ArrayList<JSONObject>()
            for (item in items.take(MAX_OUTPUT_ITEMS)) {
                chosen += item
                if (chosen.size > 1 && jsonBytes(chosen) > MAX_OUTPUT_BYTES) {
                    chosen.removeAt(chosen.size - 1)
                    break
                }
            }
            return JSONObject().put("results", JSONArray(chosen)).toString()
        }

        private fun jsonBytes(items: List<JSONObject>): Int =
            JSONObject().put("results", JSONArray(items)).toString().toByteArray(Charsets.UTF_8).size

        /** Clips [value] to [max] chars without splitting a surrogate pair. */
        internal fun clip(value: String, max: Int): String {
            if (value.length <= max) return value
            var end = max
            if (end > 0 && Character.isHighSurrogate(value[end - 1])) end -= 1
            return value.substring(0, end)
        }
    }
}
