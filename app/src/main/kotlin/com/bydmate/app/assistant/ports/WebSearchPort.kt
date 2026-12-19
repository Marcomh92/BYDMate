package com.bydmate.app.assistant.ports

/** What kind of web search the driver asked for. */
enum class WebSearchKind { WEB, NEWS }

/** How recent web results must be. */
enum class WebSearchFreshness { DAY, WEEK, MONTH, ANY }

/** One web search request (Section 4.7). */
data class WebSearchRequest(
    val query: String,
    val kind: WebSearchKind = WebSearchKind.WEB,
    val freshness: WebSearchFreshness = WebSearchFreshness.ANY,
)

/** One web result; all text is untrusted external content (AV-13). */
data class WebSearchItem(
    val title: String,
    val source: String,
    val age: String? = null,
    val snippet: String,
)

/** Outcome of a web search. */
sealed interface WebSearchOutcome {
    data class Results(val items: List<WebSearchItem>, val backend: String) : WebSearchOutcome

    data class Failure(val reason: PortFailure) : WebSearchOutcome
}

/**
 * Web search through the Brave → Exa → connection chain (Section 4.7).
 * The tool marks its result `untrusted:true` and the executor taints the turn (AV-13).
 */
interface WebSearchPort {
    suspend fun search(request: WebSearchRequest): WebSearchOutcome
}
