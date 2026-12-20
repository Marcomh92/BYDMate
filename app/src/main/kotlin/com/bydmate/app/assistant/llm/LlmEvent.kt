package com.bydmate.app.assistant.llm

/** Token counts reported by the provider for one round; [cachedTokens] is the cached prompt share. */
data class LlmUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
)

/** Events of one [LlmClient.stream] round. Failures are thrown as [LlmError], never emitted. */
sealed interface LlmEvent {
    /** Incremental reply text; emitted for every content delta, also in a response that calls tools. */
    data class TextDelta(val text: String) : LlmEvent

    /** All tool calls of the response in request order; emitted only when there is at least one. */
    data class ToolCallsComplete(val toolCalls: List<LlmToolCall>) : LlmEvent

    /** Provider-reported usage; emitted when the provider included it. */
    data class Usage(val usage: LlmUsage) : LlmEvent

    /**
     * Last event of a successful round.
     *
     * @property finishReason Provider stop reason (`stop`, `length`, `tool_calls`, and so
     *   on), or null when the provider sent none.
     * @property metadata Provider fields to store on the assistant message for replay, or
     *   null when the provider sent none.
     * @property route Route that answered the round (connection and model), or null when the
     *   transport did not report it.
     * @property upstream Upstream provider that answered the round (OpenRouter's `provider`
     *   field), or null when unreported; used to scope replayed provider metadata to the
     *   same upstream, not to choose the route.
     */
    data class Finish(
        val finishReason: String?,
        val metadata: LlmProviderMetadata? = null,
        val route: LlmRoute? = null,
        val upstream: String? = null,
    ) : LlmEvent
}
