package com.bydmate.app.assistant.llm

import org.json.JSONObject

/** `tool_choice` of one round; the tools array stays in the request for both values. */
enum class LlmToolChoice(val wire: String) {
    /** The model decides whether to call a tool. */
    Auto("auto"),

    /** The model must answer with text only; tools stay in the request so the cached prefix survives. */
    None("none"),
}

/** One model-facing tool in OpenAI `tools[]` wire shape. */
data class LlmTool(
    val name: String,
    val description: String,
    /** JSON Schema of the arguments; serialized unchanged into `function.parameters`. */
    val parameters: JSONObject,
)

/**
 * One streamed chat-completions round. Temperature (0.2) and max_tokens (1024) are internal
 * to the client.
 *
 * @property messages Sent in the given order: system blocks first, then history, with the
 *   per-turn dynamic message last, so the provider cache prefix stays byte-stable.
 * @property tools Tool schemas in byte-stable order; empty when no tools are offered.
 * @property sessionId Conversation id: sent as OpenRouter `session_id` for sticky routing and
 *   as the OpenCode Go `x-opencode-session` header (a fresh id when the caller has none, e.g.
 *   one-shot probes). Never sent as body `session_id` to any other slot.
 * @property preferredRoute Route that answered the previous round of this turn, so the next
 *   round starts on the same connection/model instead of falling back to the primary again.
 * @property preferredUpstream Upstream provider that answered the previous round; replayed
 *   provider metadata is then sent only for the same route and upstream. Null on the first
 *   round of a turn (or when the provider reports no upstream), where same-route metadata is
 *   still replayed.
 */
data class LlmRequest(
    val messages: List<LlmMessage>,
    val tools: List<LlmTool> = emptyList(),
    val toolChoice: LlmToolChoice = LlmToolChoice.Auto,
    val sessionId: String? = null,
    val preferredRoute: LlmRoute? = null,
    val preferredUpstream: String? = null,
)
