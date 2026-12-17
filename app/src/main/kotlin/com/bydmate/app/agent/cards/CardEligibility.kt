package com.bydmate.app.agent.cards

/**
 * Closed allow-list of tools whose results may be shown as an information card.
 *
 * Eligibility is a property of the emitter, not of the result text: a driving-relevant tool is
 * added here in the same change that emits its card. Web-search tools are never eligible (their
 * results are not something to read on screen while driving), with one narrow exception:
 * `brave_place_search` emits a Place card for its selected place so the same cached place and
 * calling path works for both place tools. Place emitters (`place_details`, `brave_place_search`,
 * `call_place`) produce the Place card, and `call_contact` produces the Contact card for the
 * two-step contact-calling flow. The automation turn gate in [CardEmissionGate] still denies
 * every card when no user is present.
 */
object CardEligibility {
    enum class Kind { WEATHER, PLACE, CONTACT }

    /** Emitting tool name → card kind it produces. This is the authoritative closed set. */
    val SOURCES: Map<String, Kind> = mapOf(
        "get_weather" to Kind.WEATHER,
        "place_details" to Kind.PLACE,
        "brave_place_search" to Kind.PLACE,
        "call_place" to Kind.PLACE,
        "call_contact" to Kind.CONTACT,
    )

    /** Web-search shaped tools that must never emit a card (guard-tested); no place exception. */
    val WEB_SEARCH_TOOLS: Set<String> = setOf(
        "web_search",
        "brave_local_search",
        "brave_news_search",
        "brave_video_search",
        "brave_image_search",
    )

    /** The card kind [toolName] may emit, or null when the tool is not a card emitter. */
    fun kindOf(toolName: String): Kind? = SOURCES[toolName]

    /** True when [toolName] is allowed to emit cards. */
    fun allows(toolName: String): Boolean = toolName in SOURCES
}
