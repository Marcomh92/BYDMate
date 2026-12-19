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
 * @property sessionId Conversation id; sent as OpenRouter `session_id` for sticky routing.
 */
data class LlmRequest(
    val messages: List<LlmMessage>,
    val tools: List<LlmTool> = emptyList(),
    val toolChoice: LlmToolChoice = LlmToolChoice.Auto,
    val sessionId: String? = null,
)
