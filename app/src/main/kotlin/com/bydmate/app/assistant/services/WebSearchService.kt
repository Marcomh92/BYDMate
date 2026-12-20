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
 */
@Singleton
@Suppress("TooManyFunctions") // one leg per backend plus their parsers
class WebSearchService @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val braveSearchClient: BraveSearchClient,
    private val exaSearchClient: ExaSearchClient,
    private val llmConnections: LlmConnectionResolver,
    private val openRouterClient: OpenRouterClient,
    @ApplicationContext private val context: Context,
) : WebSearchPort {

    override suspend fun search(request: WebSearchRequest): WebSearchOutcome {
        val query = request.query.trim()
        if (query.isEmpty()) return WebSearchOutcome.Failure(PortFailure.FAILED)
        brave(request, query)?.let { return it }
        exa(query)?.let { return it }
        return nativeSearch(query)
    }

    /** Brave leg: the LLM grounding context for web results, the news endpoint for news. */
    private suspend fun brave(request: WebSearchRequest, query: String): WebSearchOutcome? {
        val key = runCatchingCancellable {
            settingsRepository.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        }.getOrDefault("")
        if (key.isEmpty()) return null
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
        }
        return result.getOrNull()?.let { body ->
            WebSearchOutcome.Results(parseSearchResults(body), BACKEND_BRAVE)
        }
    }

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
