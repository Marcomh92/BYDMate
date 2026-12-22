package com.bydmate.app.assistant.ports

/** What kind of web search the driver asked for. */
enum class WebSearchKind {
    /** General web results. */
    WEB,

    /** Recent news results. */
    NEWS,

    /** Image results; each item carries an opaque image ref, never a raw image URL. */
    IMAGE,
}

/** How recent web results must be. */
enum class WebSearchFreshness { DAY, WEEK, MONTH, ANY }

/** One web search request (Section 4.7). */
data class WebSearchRequest(
    val query: String,
    val kind: WebSearchKind = WebSearchKind.WEB,
    val freshness: WebSearchFreshness = WebSearchFreshness.ANY,
)

/**
 * One web result; all text is untrusted external content (AV-13).
 *
 * [imageRef] is the opaque ref of one image registered in `ImageRefStore` (set by image
 * searches) and emitted by `WebSearchTool` as the snake_case `image_ref` result key, or null
 * for text results; raw image URLs never reach the model through this item.
 */
data class WebSearchItem(
    val title: String,
    val source: String,
    val age: String? = null,
    val snippet: String,
    val imageRef: String? = null,
)

/** Outcome of a web search. */
sealed interface WebSearchOutcome {
    data class Results(val items: List<WebSearchItem>, val backend: String) : WebSearchOutcome

    data class Failure(val reason: PortFailure) : WebSearchOutcome
}

/**
 * Web search through the Brave → Exa → connection chain (Section 4.7).
 * The tool marks its result `untrusted:true` and the executor taints the turn (AV-13).
 * An image request uses the Brave image endpoint only and returns items whose opaque `imageRef`
 * names an image registered in the app-scoped `ImageRefStore`; raw image URLs never reach the model.
 */
interface WebSearchPort {
    suspend fun search(request: WebSearchRequest): WebSearchOutcome
}
