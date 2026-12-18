package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Key-gated Brave Search tool pack: local, news, video and image search.
 *
 * The four tools are the supported subset of upstream `brave-search-mcp-server` v2.2.0 (the
 * other five — `brave_web_search`, `brave_llm_context`, `brave_answers`, deprecated
 * `brave_summarizer` and `brave_place_search` — are deliberately not advertised: `web_search`
 * uses `/res/v1/llm/context` directly when the key is set, and `place_details` is the single
 * place tool whose backend the driver selects in Settings). Descriptions, supported functional
 * parameters and defaults follow upstream where compatible. Documented deviations: MCP
 * transport/header fields (`api-version`, `accept`, `cache-control`, `user-agent`) stay on the
 * HTTP client; Brave API parameters not modelled by this pack (`offset`, `goggles`,
 * `extra_snippets`, `geoloc`, `text_decorations`, `result_filter`) are omitted, as is `units` on
 * `brave_local_search`; descriptions are adapted to the fields this client actually emits (no
 * upstream Pro-plan or MCP-transport wording); results are returned in full rather than
 * byte-clipped; `brave_local_search` still calls `/res/v1/web/search` with
 * `result_filter=web,locations` as upstream does.
 *
 * The pack is advertised only while [SettingsRepository.KEY_BRAVE_API_KEY] is configured
 * ([available]); [execute] reads the key live again so a key removed mid-session fails closed.
 * `offeredInAutomation` is false because these calls spend the driver's paid Brave quota and an
 * automation has no user watching the bill. Every failure collapses to a fixed English JSON
 * error; raw Throwable messages and the API key never reach the model or the log.
 */
@Singleton
@Suppress("TooManyFunctions") // four tool branches plus their schema and argument helpers
class BraveToolContributor @Inject constructor(
    private val search: BraveSearchClient,
    private val settings: SettingsRepository,
) : AgentToolContributor {

    override val key: String = "brave"

    override val offeredInAutomation: Boolean = false

    override suspend fun available(): Boolean = readKey() != null

    override fun schemas(): List<JSONObject> = toolSchemas

    override fun supports(name: String): Boolean = name in TOOL_NAMES

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_LOCAL -> localSearch(args)
        TOOL_NEWS -> newsSearch(args)
        TOOL_VIDEO -> videoSearch(args)
        TOOL_IMAGE -> imageSearch(args)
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
            "Local business info from Brave: ratings, reviews, hours and AI summaries. Information " +
                "only — never shows a Place card or starts calls. Use place_details when the driver " +
                "wants a place card, call_place, navigation, or named/area place lookup.",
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
    )

    internal companion object {
        const val TAG = "BraveTools"
        const val TOOL_LOCAL = "brave_local_search"
        const val TOOL_NEWS = "brave_news_search"
        const val TOOL_VIDEO = "brave_video_search"
        const val TOOL_IMAGE = "brave_image_search"
        val TOOL_NAMES = setOf(TOOL_LOCAL, TOOL_NEWS, TOOL_VIDEO, TOOL_IMAGE)

        // Defaults aligned with upstream brave-search-mcp-server v2.2.0.
        const val DEFAULT_LOCAL_COUNT = 10
        const val DEFAULT_NEWS_COUNT = 20
        const val DEFAULT_VIDEO_COUNT = 20
        const val DEFAULT_IMAGE_COUNT = 50
        const val DEFAULT_SAFESEARCH = "moderate"
        const val DEFAULT_IMAGE_SAFESEARCH = "strict"
        const val DEFAULT_SPELLCHECK = true

        val ERROR_NO_KEY = ToolResultContract.error(
            "Brave Search unavailable: no key",
            "Ask the driver to add a Brave Search API key in Settings → Assistant, or use another available search tool.",
        )
        val ERROR_NO_QUERY = ToolResultContract.error(
            "query not specified",
            "Ask for the search terms, then call again with query.",
        )
        val ERROR_FAILED = ToolResultContract.error(
            "Brave search failed",
            "Tell the driver Brave search failed and try another available search tool once.",
        )
    }
}
