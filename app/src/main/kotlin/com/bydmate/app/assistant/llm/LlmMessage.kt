package com.bydmate.app.assistant.llm

import com.bydmate.app.agent.LlmWireProtocol
import org.json.JSONObject

/** Connection slot, model and wire protocol that identify one provider route for metadata replay. */
data class LlmRoute(
    val connectionId: String,
    val model: String,
    val protocol: LlmWireProtocol = LlmWireProtocol.CHAT_COMPLETIONS,
)

/** One tool call requested by the model; [arguments] is the raw JSON argument string. */
data class LlmToolCall(val id: String, val name: String, val arguments: String)

/**
 * Provider fields captured from one assistant response, tagged with the [route] and [upstream]
 * that produced them. The fields are replayed verbatim only to the same [route] and, once the
 * request names an upstream, the same upstream; the client omits them from requests to any
 * other connection, model or upstream (for example after a fallback).
 *
 * @property messageFields Assistant-message fields as received except `role`, `content` and
 *   `tool_calls`. For OpenRouter chat-completions this holds `reasoning_details` with the
 *   stream deltas concatenated in order; OpenCode Go native codecs keep replayable reasoning
 *   under `_responses_reasoning` (Responses), `_messages_thinking` (Messages) and
 *   `_gemini_parts` (Gemini generate-content). Null when the provider sent no extra message
 *   fields. Whether these fields survive commit and are replayed is gated by the route/upstream
 *   rule and [LlmStripPolicy].
 * @property toolCallFields Extra fields per tool call id as received except `id`, `type` and
 *   `function`. For Google direct this holds `extra_content.google.thought_signature` on the
 *   call that carried it. Calls without extra fields are absent.
 * @property upstream Upstream provider that produced the response (OpenRouter's `provider`
 *   field), or null when unreported. Replay is restricted to the same route and, for a request
 *   with a known upstream, the same upstream.
 *
 * Instances are immutable by convention: the transport deep-copies provider JSON on the way
 * in and nobody may mutate these objects afterwards. Because `JSONObject` compares by
 * identity, equality of messages carrying metadata is not structural.
 */
data class LlmProviderMetadata(
    val route: LlmRoute,
    val messageFields: JSONObject? = null,
    val toolCallFields: Map<String, JSONObject> = emptyMap(),
    val upstream: String? = null,
)

/** One chat message in OpenAI wire vocabulary; assistant messages carry their provider metadata. */
sealed interface LlmMessage {
    /** System prompt block; system messages lead the request so the cached prefix stays stable. */
    data class System(val content: String) : LlmMessage

    /** User-role message, including per-turn context and driver text. */
    data class User(val content: String) : LlmMessage

    /**
     * Assistant response as received.
     *
     * @property content Reply text, or null when the response had none.
     * @property toolCalls Tool calls in the order requested; empty for a text-only reply.
     * @property metadata Provider fields to echo on replay, or null when the provider sent none.
     * @property spoken False when this assistant text was committed only to keep history
     *   truthful after a cancelled or failed turn and was never spoken; true for ordinary
     *   responses. Compaction digests treat unspoken text as not heard by the driver.
     */
    data class Assistant(
        val content: String?,
        val toolCalls: List<LlmToolCall> = emptyList(),
        val metadata: LlmProviderMetadata? = null,
        val spoken: Boolean = true,
    ) : LlmMessage

    /** Result of one tool call; follows the assistant message that requested [toolCallId]. */
    data class Tool(val toolCallId: String, val content: String) : LlmMessage
}
