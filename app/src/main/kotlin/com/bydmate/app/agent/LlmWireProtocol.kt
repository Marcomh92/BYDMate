package com.bydmate.app.agent

/**
 * Wire protocol family a connection speaks. OpenCode Go models carry the API family from the
 * catalog (`recommended_api` / `api` keys); every other slot speaks [CHAT_COMPLETIONS].
 */
enum class LlmWireProtocol(val wireName: String) {
    CHAT_COMPLETIONS("chat-completions"),
    RESPONSES("responses"),
    MESSAGES("messages"),
    GENERATE_CONTENT("generate-content"),
    ;

    companion object {
        /** Returns the protocol for [raw] (the catalog wire name), or null when blank or unknown. */
        fun fromWire(raw: String?): LlmWireProtocol? {
            val name = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == name }
        }
    }
}
