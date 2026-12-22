package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
import com.bydmate.app.agent.BraveLlmContextOptions
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.BraveSearchOptions
import com.bydmate.app.agent.ExaSearchClient
import com.bydmate.app.agent.braveSearchLang
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmProviderExtras
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WebSearchFreshness
import com.bydmate.app.assistant.ports.WebSearchItem
import com.bydmate.app.assistant.ports.WebSearchKind
import com.bydmate.app.assistant.ports.WebSearchOutcome
import com.bydmate.app.assistant.ports.WebSearchPort
import com.bydmate.app.assistant.ports.WebSearchRequest
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * [WebSearchPort] over the search chain of the v1 `web_search` and `brave_news_search` tools:
 * Brave (BYOK) → Exa (BYOK) → the primary LLM connection's native web search (OpenRouter only).
 *
 * A failing leg falls through to the next one; a 200 answer with no results is a success (an
 * honest "nothing found") and is never retried on another backend. Only when the whole chain
 * fails — or the driver has neither a Brave/Exa key nor an OpenRouter connection — does the
 * search return [PortFailure.UNAVAILABLE]. Raw provider errors and keys never leave this class.
 *
 * [WebSearchKind.IMAGE] is the exception: it runs only the Brave image endpoint, gated on a
 * non-blank Brave key (no key or a failed request is an honest [PortFailure.UNAVAILABLE]), and
 * registers every found image URL in [imageRefs] so the returned items carry only opaque
 * `imageRef` values and never a raw image URL.
 */
@Singleton
@Suppress("TooManyFunctions") // one leg per backend plus their parsers
class WebSearchService @Inject @Suppress("LongParameterList") constructor(
    private val settingsRepository: SettingsRepository,
    private val braveSearchClient: BraveSearchClient,
    private val exaSearchClient: ExaSearchClient,
    private val llmConnections: LlmConnectionResolver,
    private val openRouterClient: OpenRouterClient,
    @ApplicationContext private val context: Context,
    private val imageRefs: ImageRefStore = ImageRefStore(),
) : WebSearchPort {

    override suspend fun search(request: WebSearchRequest): WebSearchOutcome {
        val query = request.query.trim()
        if (query.isEmpty()) return WebSearchOutcome.Failure(PortFailure.FAILED)
        if (request.kind == WebSearchKind.IMAGE) return imageSearch(query)
        brave(request, query)?.let { return it }
        exa(query)?.let { return it }
        return nativeSearch(query)
    }

    /**
     * Brave leg for text searches: the LLM grounding context for web results and the news
     * endpoint for news. Null when no Brave key is set or the request failed, so text searches
     * fall through to the next backend; image requests are answered by [imageSearch] before
     * reaching this leg.
     */
    private suspend fun brave(request: WebSearchRequest, query: String): WebSearchOutcome? {
        val key = braveKey() ?: return null
        val language = currentVoiceLanguage(context, TAG)
        val result = when (request.kind) {
            WebSearchKind.WEB -> braveSearchClient.llmContext(
                key,
                query,
                BraveLlmContextOptions(
                    freshness = braveFreshness(request.freshness),
                    searchLang = braveSearchLang(language.code),
                ),
            )
            WebSearchKind.NEWS -> braveSearchClient.newsSearch(
                key,
                query,
                BraveSearchOptions(
                    freshness = braveFreshness(request.freshness),
                    searchLang = braveSearchLang(language.code),
                ),
            )
            // Unreachable through search(), which routes IMAGE to imageSearch first; kept so the
            // when stays exhaustive over WebSearchKind.
            WebSearchKind.IMAGE -> return imageSearch(query)
        }
        return result.getOrNull()?.let { body ->
            WebSearchOutcome.Results(parseSearchResults(body), BACKEND_BRAVE)
        }
    }

    /**
     * Image leg: the Brave image endpoint only, gated on a non-blank Brave key, with no
     * fallthrough to the text backends. Missing key or a failed request is an honest
     * [PortFailure.UNAVAILABLE]; an empty 200 answer is a successful empty result.
     */
    private suspend fun imageSearch(query: String): WebSearchOutcome {
        val key = braveKey() ?: return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        val language = currentVoiceLanguage(context, TAG)
        val body = braveSearchClient.imageSearch(
            key,
            query,
            BraveSearchOptions(searchLang = braveSearchLang(language.code)),
        ).getOrNull() ?: return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        return WebSearchOutcome.Results(parseImageResults(body), BACKEND_BRAVE)
    }

    /** The configured Brave Search API key, trimmed; null when unset or unreadable. */
    private suspend fun braveKey(): String? = runCatchingCancellable {
        settingsRepository.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** Exa leg: skipped with no key; a failed request falls through to the connection search. */
    private suspend fun exa(query: String): WebSearchOutcome? {
        val key = runCatchingCancellable {
            settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "").trim()
        }.getOrDefault("")
        if (key.isEmpty()) return null
        return exaSearchClient.search(key, query).getOrNull()?.let { body ->
            WebSearchOutcome.Results(parseSearchResults(body), BACKEND_EXA)
        }
    }

    /** Native leg: only the OpenRouter primary connection has a server-side web search tool. */
    @Suppress("TooGenericExceptionCaught") // a failing connection lookup becomes "search unavailable"
    private suspend fun nativeSearch(query: String): WebSearchOutcome {
        val connection = try {
            llmConnections.primary()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "primary connection lookup failed: ${error.javaClass.simpleName}")
            null
        } ?: return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        if (connection.id != LlmConnectionResolver.ID_OPENROUTER) {
            return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        }
        return openRouterSearch(connection, query)
    }

    /** One-shot completion with the `openrouter:web_search` server tool doing the search. */
    @Suppress("TooGenericExceptionCaught") // a failing extras builder degrades to the plain request
    private suspend fun openRouterSearch(connection: LlmConnection, query: String): WebSearchOutcome {
        val language = currentVoiceLanguage(context, TAG)
        val systemPrompt = "Find up-to-date information on the web for the user's query and summarize " +
            "the facts concisely in ${language.promptName}, with dates and sources."
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", query))
        val tools = JSONArray().put(JSONObject().put("type", TOOL_OPENROUTER_WEB_SEARCH))
        val extras = try {
            LlmProviderExtras.providerExtras(connection, streaming = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "provider extras failed: ${error.javaClass.simpleName}")
            null
        }
        val message = openRouterClient.chatRaw(
            connection.baseUrl,
            connection.apiKey,
            connection.model,
            messages,
            tools,
            extras,
        ).getOrNull() ?: return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        val content = if (message.isNull("content")) {
            null
        } else {
            message.optString("content").takeIf { it.isNotBlank() }
        } ?: return WebSearchOutcome.Failure(PortFailure.UNAVAILABLE)
        val item = WebSearchItem(title = SEARCH_SUMMARY_TITLE, source = BACKEND_CONNECTION, snippet = content)
        return WebSearchOutcome.Results(listOf(item), BACKEND_CONNECTION)
    }

    /**
     * Parses the `{"results":[{title,url,text|description,age?}]}` JSON every backend returns into
     * port items; the item's source is the URL host without a leading `www.`.
     */
    @Suppress("TooGenericExceptionCaught") // an unparseable provider body means no results, never a crash
    private fun parseSearchResults(body: String): List<WebSearchItem> {
        val results = try {
            JSONObject(body).optJSONArray("results")
        } catch (error: Exception) {
            Log.w(TAG, "search result parse failed: ${error.javaClass.simpleName}")
            null
        } ?: return emptyList()
        return buildList {
            for (index in 0 until results.length()) {
                val entry = results.optJSONObject(index) ?: continue
                val url = entry.optString("url").trim()
                val title = entry.optString("title").trim().ifEmpty { url }
                val snippet = entry.optString("text").trim().ifEmpty { entry.optString("description").trim() }
                val age = entry.optString("age").trim().takeIf { it.isNotEmpty() }
                add(WebSearchItem(title = title, source = sourceOf(url), age = age, snippet = snippet))
            }
        }
    }

    /**
     * Parses Brave image results `{"results":[{title,url,image}]}` into port items: every entry
     * whose `image` URL is an absolute http/https URL is registered in [imageRefs] and returned
     * with its opaque ref; the page host (else the image host) is the item source. The
     * [BraveSearchClient] image parser substitutes the page URL for a missing title, so a title
     * equal to the page or image URL, or URL-shaped at all, counts as absent and falls back to the
     * source host; entries without a usable image URL are dropped. No raw URL ever appears in an
     * item's title, source, snippet or stored entry title — only the opaque ref.
     */
    @Suppress("TooGenericExceptionCaught") // an unparseable provider body means no results, never a crash
    private fun parseImageResults(body: String): List<WebSearchItem> {
        val results = try {
            JSONObject(body).optJSONArray("results")
        } catch (error: Exception) {
            Log.w(TAG, "image result parse failed: ${error.javaClass.simpleName}")
            null
        } ?: return emptyList()
        val now = System.currentTimeMillis()
        return buildList {
            for (index in 0 until results.length()) {
                val entry = results.optJSONObject(index) ?: continue
                parseImageEntry(entry, now)?.let(::add)
            }
        }
    }

    /**
     * Registers one image result entry in [imageRefs] and returns its port item, or null when
     * its `image` URL is not an absolute http/https URL. Source and title follow the hygiene
     * rules of [parseImageResults]; the stored entry never carries a raw URL in its title.
     */
    private fun parseImageEntry(entry: JSONObject, now: Long): WebSearchItem? {
        val imageUrl = entry.optString("image").trim()
        val pageUrl = entry.optString("url").trim()
        val source = hostOf(pageUrl).ifEmpty { hostOf(imageUrl) }
        val title = imageTitle(entry.optString("title").trim(), pageUrl, imageUrl) ?: source
        val ref = imageRefs.register(
            url = imageUrl,
            sourceHost = source,
            title = title,
            fetchedAtMs = now,
        ) ?: return null
        return WebSearchItem(title = title, source = source, snippet = "", imageRef = ref)
    }

    /**
     * The model-safe title of one image result: a blank title, a title equal to [pageUrl] or
     * [imageUrl], or any URL-shaped title (carrying `://` or a `data:` prefix) becomes null so
     * the caller falls back to the source host and no raw URL reaches a model-facing field.
     */
    private fun imageTitle(raw: String, pageUrl: String, imageUrl: String): String? {
        if (raw.isEmpty() || raw == pageUrl || raw == imageUrl) return null
        if (raw.contains("://") || raw.startsWith("data:", ignoreCase = true)) return null
        return raw
    }

    /** The lowercased host of [url] without a leading `www.`, or an empty string. */
    private fun hostOf(url: String): String {
        if (url.isEmpty()) return ""
        val host = try {
            URI(url).host
        } catch (ignored: URISyntaxException) {
            return ""
        }
        return host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // a malformed URL falls back to the raw string
    private fun sourceOf(url: String): String {
        if (url.isEmpty()) return ""
        val host = try {
            URI(url).host
        } catch (error: Exception) {
            null
        } ?: url
        return host.lowercase(Locale.ROOT).removePrefix("www.")
    }

    private fun braveFreshness(freshness: WebSearchFreshness): String? = when (freshness) {
        WebSearchFreshness.DAY -> "pd"
        WebSearchFreshness.WEEK -> "pw"
        WebSearchFreshness.MONTH -> "pm"
        WebSearchFreshness.ANY -> null
    }

    @Suppress("TooGenericExceptionCaught") // keeps the failure in the Result instead of escaping the search
    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private companion object {
        const val TAG = "WebSearchService"
        const val TOOL_OPENROUTER_WEB_SEARCH = "openrouter:web_search"
        const val BACKEND_BRAVE = "brave"
        const val BACKEND_EXA = "exa"
        const val BACKEND_CONNECTION = "connection"
        const val SEARCH_SUMMARY_TITLE = "Web search summary"
    }
}
