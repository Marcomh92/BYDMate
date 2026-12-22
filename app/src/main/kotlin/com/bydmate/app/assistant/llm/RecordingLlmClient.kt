package com.bydmate.app.assistant.llm

import android.util.Log
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.LlmRoundCapture
import com.bydmate.app.assistant.core.LlmRoundSink
import com.bydmate.app.assistant.core.SessionTranscriptSanitizer
import com.bydmate.app.assistant.core.providerMetadataBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/**
 * Transparent [LlmClient] decorator that reports each streamed round to a [LlmRoundSink] for the
 * session transcript, keyed by [LlmRequest.sessionId].
 *
 * Every event is re-emitted unchanged in the original order, [stripOnCommit] delegates
 * unchanged, and the delegate's retries, fallbacks and cancellation run exactly as without the
 * decorator. The decorator only observes: it accumulates [LlmEvent.TextDelta] text, takes token
 * counts from [LlmEvent.Usage], and on [LlmEvent.Finish] captures the finish reason, route,
 * upstream and the readable reasoning text extracted from the provider metadata
 * (`reasoning_details`, plus the native OpenCode Go keys `_responses_reasoning`,
 * `_messages_thinking` and `_gemini_parts`; via [SessionTranscriptSanitizer.extractReasoningDetailed],
 * sanitized and capped; an empty list when absent, which is not distinguished from reasoning that
 * was blank or filtered out, plus the `reasoningRedacted` flag) and the provider metadata size in
 * bytes. No raw metadata blob, header or API key is kept.
 *
 * A failed round (any thrown error except cancellation, e.g. [LlmError.Http]) is reported as one
 * capture with the mapped [AssistantFailure], sanitized error message, its `errorMessageRedacted`
 * flag and redacted HTTP body, and the original error is rethrown unchanged. A cancelled round is
 * not reported (the caller's turn trace still carries that round). Sink failures are logged
 * without secrets and never affect the stream.
 *
 * U1-B wiring: in DI wrap the production client, `RecordingLlmClient(delegate, sink = recorder)`,
 * where `recorder` implements [LlmRoundSink]; rounds for a blank session id are not reported.
 */
class RecordingLlmClient(
    private val delegate: LlmClient,
    private val sink: LlmRoundSink = LlmRoundSink.None,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) : LlmClient {

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        val round = RoundCapture(request.sessionId.orEmpty(), clock())
        delegate.stream(request)
            .onEach { event -> observeQuietly(round, event) }
            .catch { error ->
                reportQuietly(round, error)
                throw error
            }
            .collect { event -> emit(event) }
        reportQuietly(round, null)
    }

    override fun stripOnCommit(message: LlmMessage.Assistant): LlmMessage.Assistant = delegate.stripOnCommit(message)

    private fun observeQuietly(round: RoundCapture, event: LlmEvent) {
        runCatching { round.observe(event) }
            .onFailure { error -> Log.w(TAG, "round observation failed: ${error.javaClass.simpleName}") }
    }

    private fun reportQuietly(round: RoundCapture, error: Throwable?) {
        runCatching { report(round, error) }
            .onFailure { reportError -> Log.w(TAG, "round capture failed: ${reportError.javaClass.simpleName}") }
    }

    private fun report(round: RoundCapture, error: Throwable?) {
        if (error is CancellationException) return
        if (round.sessionId.isBlank()) return
        val failure = error?.let { AssistantFailure.fromThrowable(it) }
        sink.onRoundCaptured(round.toCapture(error, failure))
    }

    /** Mutable observation of one round; never touches the streamed events themselves. */
    private inner class RoundCapture(val sessionId: String, private val startedAtMs: Long) {
        private val text = StringBuilder()
        private var firstTextAtMs: Long? = null
        private var usage = LlmUsage()
        private var finishReason: String? = null
        private var route: LlmRoute? = null
        private var upstream: String? = null
        private var metadata: LlmProviderMetadata? = null
        private var reasoning: List<String> = emptyList()
        private var reasoningRedacted: Boolean = false

        fun observe(event: LlmEvent) {
            when (event) {
                is LlmEvent.TextDelta -> {
                    if (firstTextAtMs == null) firstTextAtMs = clock()
                    text.append(event.text)
                }
                is LlmEvent.ToolCallsComplete -> Unit
                is LlmEvent.Usage -> usage = event.usage
                is LlmEvent.Finish -> {
                    finishReason = event.finishReason
                    route = event.route
                    upstream = event.upstream
                    metadata = event.metadata
                    val extracted = SessionTranscriptSanitizer.extractReasoningDetailed(event.metadata)
                    reasoning = extracted.entries
                    reasoningRedacted = extracted.redacted
                }
            }
        }

        fun toCapture(error: Throwable?, failure: AssistantFailure?): LlmRoundCapture {
            val finishedAtMs = clock()
            val sanitizedError = error?.message?.let { SessionTranscriptSanitizer.sanitizeText(it) }
            return LlmRoundCapture(
                sessionId = sessionId,
                atWallMs = wallClock(),
                ttftMs = firstTextAtMs?.let { (it - startedAtMs).coerceAtLeast(0L) },
                durationMs = (finishedAtMs - startedAtMs).coerceAtLeast(0L),
                promptTokens = usage.promptTokens,
                completionTokens = usage.completionTokens,
                cachedTokens = usage.cachedTokens,
                metadataBytes = providerMetadataBytes(metadata),
                finishReason = finishReason,
                failure = failure,
                errorKind = error?.javaClass?.simpleName,
                errorMessage = sanitizedError?.text?.ifBlank { failure?.key },
                errorMessageRedacted = sanitizedError?.redacted ?: false,
                httpBody = (error as? LlmError.Http)?.body,
                text = text.toString(),
                reasoning = reasoning,
                reasoningRedacted = reasoningRedacted,
                route = route ?: metadata?.route,
                upstream = upstream ?: metadata?.upstream,
            )
        }
    }

    private companion object {
        const val TAG = "LlmClient"
    }
}
