package com.bydmate.app.assistant.llm

import kotlinx.coroutines.flow.Flow

/**
 * LLM transport port of the assistant harness: one streamed chat-completions round.
 *
 * Implementations resolve the connection from settings, replay provider metadata only to the
 * route that produced it, and report transport failures as typed [LlmError] values.
 */
interface LlmClient {
    /**
     * Streams one round. Emits [LlmEvent.TextDelta] as text arrives, then
     * [LlmEvent.ToolCallsComplete] when the response requested tool calls, [LlmEvent.Usage]
     * when the provider reported usage, and finally [LlmEvent.Finish]. Fails with [LlmError]
     * when no response could be produced or the stream broke after a text delta already
     * reached the collector. Cancelling the collector cancels the HTTP call.
     */
    fun stream(request: LlmRequest): Flow<LlmEvent>

    /**
     * Hook for turn commit: returns [message] as it is to be stored in committed history,
     * dropping provider metadata when the route that produced it is flagged for
     * strip-on-commit. The default keeps the message unchanged.
     */
    fun stripOnCommit(message: LlmMessage.Assistant): LlmMessage.Assistant = message
}
