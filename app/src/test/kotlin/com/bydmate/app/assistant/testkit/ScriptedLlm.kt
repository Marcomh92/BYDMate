package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.llm.LlmClient
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmEvent
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.assistant.llm.LlmRequest
import com.bydmate.app.assistant.llm.LlmRoute
import com.bydmate.app.assistant.llm.LlmStripPolicy
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.llm.LlmUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds Gemini `thought_signature` provider metadata for [ScriptedLlm] (Section 4.4):
 * `toolCallFields[callId]` holds `extra_content.google.thought_signature`, keyed per call —
 * never concatenated across calls, exactly as the Google direct route sends it.
 *
 * @param signatures Tool call id to thought signature, in call order.
 */
fun geminiProviderMetadata(
    route: LlmRoute,
    vararg signatures: Pair<String, String>,
): LlmProviderMetadata {
    val fields = LinkedHashMap<String, JSONObject>()
    for ((callId, signature) in signatures) {
        fields[callId] = JSONObject()
            .put(
                "extra_content",
                JSONObject().put("google", JSONObject().put("thought_signature", signature)),
            )
    }
    return LlmProviderMetadata(route = route, toolCallFields = fields)
}

/**
 * Builds OpenRouter `reasoning_details` provider metadata for [ScriptedLlm] (Section 4.4):
 * [reasoningDetailsJson] is a JSON array text as received, echoed unmodified in
 * `messageFields.reasoning_details`.
 */
fun openRouterProviderMetadata(route: LlmRoute, reasoningDetailsJson: String): LlmProviderMetadata {
    val details = JSONArray(reasoningDetailsJson)
    return LlmProviderMetadata(
        route = route,
        messageFields = JSONObject().put("reasoning_details", details),
    )
}

/** Merges two metadata parts (for example Gemini call fields plus OpenRouter message fields) of one round. */
fun LlmProviderMetadata.mergedWith(other: LlmProviderMetadata): LlmProviderMetadata {
    require(route == other.route) { "Cannot merge metadata of different routes: $route vs ${other.route}" }
    val message = JSONObject()
    messageFields?.let { fields -> fields.keys().forEach { key -> message.put(key, fields.opt(key)) } }
    other.messageFields?.let { fields -> fields.keys().forEach { key -> message.put(key, fields.opt(key)) } }
    val calls = LinkedHashMap<String, JSONObject>()
    calls.putAll(toolCallFields)
    calls.putAll(other.toolCallFields)
    return LlmProviderMetadata(
        route = route,
        messageFields = if (message.length() > 0) message else null,
        toolCallFields = calls,
    )
}

/**
 * One scripted [LlmClient] round: the exact event sequence [ScriptedLlm] will stream.
 *
 * Build with the factories ([text], [toolCalls], [error]) or the [ScriptedRoundBuilder] DSL
 * through [ScriptedLlm.enqueue]. All timing fields are virtual: delays go through
 * `kotlinx.coroutines.delay`, so they are skipped by `runTest` time control and driven by the
 * test scheduler everywhere else. Gates ([gateBeforeFirstEvent] and friends) suspend the stream
 * until the test completes them; that suspension is cancellable like a real stream.
 *
 * @property textDeltas Text chunks emitted as [LlmEvent.TextDelta], in order.
 * @property toolCalls Tool calls emitted as one [LlmEvent.ToolCallsComplete], when non-empty.
 * @property usage Usage emitted as [LlmEvent.Usage] before [LlmEvent.Finish]; null emits none.
 * @property finishReason Provider stop reason; null derives `"tool_calls"` when [toolCalls] is
 *   non-empty and `"stop"` otherwise.
 * @property metadata Provider fields carried by [LlmEvent.Finish], stored verbatim by the harness.
 * @property error Failure thrown instead of finishing, after [errorAfterDeltas] text deltas
 *   (or after the deltas when the index is past the end, before the tool-calls event).
 * @property errorAfterDeltas Number of text deltas to emit before throwing [error];
 *   `Int.MAX_VALUE` means "after every delta".
 * @property delayBeforeMs Virtual delay before the first event.
 * @property delayBetweenDeltasMs Virtual delay between consecutive text deltas (and before the
 *   tool-calls event when deltas ran out).
 * @property delayBeforeFinishMs Virtual delay after tool calls/usage, before [LlmEvent.Finish].
 * @property gateBeforeFirstEvent When set, the stream suspends on it before the first event.
 * @property gateBeforeToolCalls When set, the stream suspends on it before the tool-calls event.
 * @property gateBeforeFinish When set, the stream suspends on it before the finish event.
 */
@Suppress("LongParameterList") // one field per knob a scripted round can turn
class ScriptedResponse(
    val textDeltas: List<String> = emptyList(),
    val toolCalls: List<LlmToolCall> = emptyList(),
    val usage: LlmUsage? = null,
    val finishReason: String? = null,
    val metadata: LlmProviderMetadata? = null,
    val error: Throwable? = null,
    val errorAfterDeltas: Int = Int.MAX_VALUE,
    val delayBeforeMs: Long = 0L,
    val delayBetweenDeltasMs: Long = 0L,
    val delayBeforeFinishMs: Long = 0L,
    val gateBeforeFirstEvent: CompletableDeferred<Unit>? = null,
    val gateBeforeToolCalls: CompletableDeferred<Unit>? = null,
    val gateBeforeFinish: CompletableDeferred<Unit>? = null,
) {
    init {
        require(errorAfterDeltas >= 0) { "errorAfterDeltas must not be negative: $errorAfterDeltas" }
        require(delayBeforeMs >= 0L) { "delayBeforeMs must not be negative: $delayBeforeMs" }
        require(delayBetweenDeltasMs >= 0L) { "delayBetweenDeltasMs must not be negative: $delayBetweenDeltasMs" }
        require(delayBeforeFinishMs >= 0L) { "delayBeforeFinishMs must not be negative: $delayBeforeFinishMs" }
        require(error == null || errorAfterDeltas <= textDeltas.size || errorAfterDeltas == Int.MAX_VALUE) {
            "errorAfterDeltas $errorAfterDeltas exceeds the ${textDeltas.size} scripted deltas"
        }
    }

    /** The finish reason this round reports when it completes (see the class doc). */
    fun effectiveFinishReason(): String? =
        finishReason ?: if (toolCalls.isNotEmpty()) "tool_calls" else "stop"

    companion object {
        /** A text-only round streaming [deltas] in order, then finish. */
        fun text(
            vararg deltas: String,
            usage: LlmUsage? = null,
            finishReason: String? = null,
            metadata: LlmProviderMetadata? = null,
            delayBeforeMs: Long = 0L,
            delayBetweenDeltasMs: Long = 0L,
        ): ScriptedResponse = ScriptedResponse(
            textDeltas = deltas.toList(),
            usage = usage,
            finishReason = finishReason,
            metadata = metadata,
            delayBeforeMs = delayBeforeMs,
            delayBetweenDeltasMs = delayBetweenDeltasMs,
        )

        /** A round that calls [calls], optionally with leading text the harness must not speak. */
        fun toolCalls(
            calls: List<LlmToolCall>,
            textDeltas: List<String> = emptyList(),
            usage: LlmUsage? = null,
            finishReason: String? = null,
            metadata: LlmProviderMetadata? = null,
            delayBeforeMs: Long = 0L,
            delayBetweenDeltasMs: Long = 0L,
        ): ScriptedResponse = ScriptedResponse(
            textDeltas = textDeltas,
            toolCalls = calls,
            usage = usage,
            finishReason = finishReason,
            metadata = metadata,
            delayBeforeMs = delayBeforeMs,
            delayBetweenDeltasMs = delayBetweenDeltasMs,
        )

        /** A round that fails with [error] after emitting [afterDeltas] of [partialDeltas]. */
        fun error(
            error: Throwable,
            partialDeltas: List<String> = emptyList(),
            afterDeltas: Int = 0,
            delayBeforeMs: Long = 0L,
            delayBetweenDeltasMs: Long = 0L,
        ): ScriptedResponse = ScriptedResponse(
            textDeltas = partialDeltas,
            error = error,
            errorAfterDeltas = afterDeltas,
            delayBeforeMs = delayBeforeMs,
            delayBetweenDeltasMs = delayBetweenDeltasMs,
        )
    }
}

/**
 * Builder for one [ScriptedResponse], used by [ScriptedLlm.enqueue] (Section 4.3 rounds).
 *
 * Tool call ids are explicit unless the overload without an id is used, which assigns
 * deterministic `call_1`, `call_2`, ... in declaration order. Provider metadata helpers attach
 * Gemini/OpenRouter fields tagged with the owning [ScriptedLlm]'s route at build time.
 */
class ScriptedRoundBuilder internal constructor(private val route: LlmRoute) {

    private val deltas = ArrayList<String>()
    private val calls = ArrayList<LlmToolCall>()
    private var usage: LlmUsage? = null
    private var finishReason: String? = null
    private var metadata: LlmProviderMetadata? = null
    private var error: Throwable? = null
    private var errorAfterDeltas: Int = Int.MAX_VALUE
    private var delayBeforeMs: Long = 0L
    private var delayBetweenDeltasMs: Long = 0L
    private var delayBeforeFinishMs: Long = 0L
    private var gateBeforeFirst: CompletableDeferred<Unit>? = null
    private var gateBeforeToolCalls: CompletableDeferred<Unit>? = null
    private var gateBeforeFinish: CompletableDeferred<Unit>? = null

    /** Appends text [deltas] to the round, in order. */
    fun text(vararg deltas: String): ScriptedRoundBuilder = apply { this.deltas += deltas.toList() }

    /** Appends one tool call with an explicit provider [id], [name] and raw JSON [arguments]. */
    fun toolCall(id: String, name: String, arguments: String = "{}"): ScriptedRoundBuilder =
        apply { calls += LlmToolCall(id = id, name = name, arguments = arguments) }

    /** Appends one tool call with a deterministic auto id (`call_1`, `call_2`, ...). */
    fun toolCall(name: String, arguments: String = "{}"): ScriptedRoundBuilder =
        toolCall(id = "call_${calls.size + 1}", name = name, arguments = arguments)

    /** Appends prebuilt [toolCalls], in order. */
    fun toolCalls(toolCalls: List<LlmToolCall>): ScriptedRoundBuilder = apply { calls += toolCalls }

    /** Sets the usage reported before finish. */
    fun usage(promptTokens: Int, completionTokens: Int, cachedTokens: Int = 0): ScriptedRoundBuilder =
        apply { usage = LlmUsage(promptTokens, completionTokens, cachedTokens) }

    /** Sets the reported usage object. */
    fun usage(usage: LlmUsage): ScriptedRoundBuilder = apply { this.usage = usage }

    /** Overrides the finish reason (default derives from the presence of tool calls). */
    fun finishReason(reason: String?): ScriptedRoundBuilder = apply { finishReason = reason }

    /** Attaches provider [metadata], replacing any previously attached metadata. */
    fun metadata(metadata: LlmProviderMetadata?): ScriptedRoundBuilder = apply { this.metadata = metadata }

    /** Attaches a Gemini `thought_signature` for [callId], merging into any attached metadata. */
    fun geminiThoughtSignature(callId: String, signature: String): ScriptedRoundBuilder =
        apply { metadata = (metadata ?: geminiProviderMetadata(route)).mergedWith(geminiProviderMetadata(route, callId to signature)) }

    /** Attaches OpenRouter `reasoning_details` (JSON array text), merging into attached metadata. */
    fun openRouterReasoningDetails(reasoningDetailsJson: String): ScriptedRoundBuilder =
        apply { metadata = (metadata ?: openRouterProviderMetadata(route, reasoningDetailsJson)).mergedWith(openRouterProviderMetadata(route, reasoningDetailsJson)) }

    /** Fails the round with [error] after emitting [afterDeltas] of the text deltas so far. */
    fun error(error: Throwable, afterDeltas: Int = Int.MAX_VALUE): ScriptedRoundBuilder = apply {
        this.error = error
        errorAfterDeltas = afterDeltas
    }

    /** Sets the virtual delay before the first event. */
    fun delayBefore(ms: Long): ScriptedRoundBuilder = apply { delayBeforeMs = ms }

    /** Sets the virtual delay between text deltas. */
    fun delayBetweenDeltas(ms: Long): ScriptedRoundBuilder = apply { delayBetweenDeltasMs = ms }

    /** Sets the virtual delay before the finish event. */
    fun delayBeforeFinish(ms: Long): ScriptedRoundBuilder = apply { delayBeforeFinishMs = ms }

    /**
     * Holds the stream before the first event until the returned gate completes.
     * Completing the gate from the test resumes the round; cancelling the collector cancels the wait.
     */
    fun holdBeforeFirstEvent(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { gateBeforeFirst = it }

    /** Holds the stream before the tool-calls event; see [holdBeforeFirstEvent]. */
    fun holdBeforeToolCalls(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { gateBeforeToolCalls = it }

    /** Holds the stream before the finish event; see [holdBeforeFirstEvent]. */
    fun holdBeforeFinish(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { gateBeforeFinish = it }

    internal fun build(): ScriptedResponse = ScriptedResponse(
        textDeltas = deltas.toList(),
        toolCalls = calls.toList(),
        usage = usage,
        finishReason = finishReason,
        metadata = metadata,
        error = error,
        errorAfterDeltas = errorAfterDeltas,
        delayBeforeMs = delayBeforeMs,
        delayBetweenDeltasMs = delayBetweenDeltasMs,
        delayBeforeFinishMs = delayBeforeFinishMs,
        gateBeforeFirstEvent = gateBeforeFirst,
        gateBeforeToolCalls = gateBeforeToolCalls,
        gateBeforeFinish = gateBeforeFinish,
    )
}

/**
 * Deterministic scripted [LlmClient] for assistant v2 tests (P1-T0 kit, Section 7).
 *
 * Scripts are consumed FIFO, one per collected [stream] round (multi-round turns enqueue one
 * response per round). Every collected request is recorded with the route in effect when the
 * round started, so tests can assert messages, tools, `toolChoice`, session id and the
 * connection/model the round was addressed to. Changing [route] between rounds models a
 * mid-turn fallback.
 *
 * Timing is virtual and cancellable: delays use `kotlinx.coroutines.delay` (driven by the
 * `runTest` scheduler) and holds suspend on a [CompletableDeferred] the test completes.
 * Cancelling the collector cancels delays and holds, exactly like cancelling the HTTP call.
 *
 * Collecting a round with no script left is a test bug, not a provider outcome: it fails loudly
 * with an [AssertionError] instead of mimicking an empty provider reply. Set [onExhausted] to
 * supply a fallback round (for example a repeating final reply) when a scenario legitimately
 * tolerates extra rounds.
 *
 * [stripOnCommit] mirrors the production client: metadata is dropped only for routes the
 * [stripPolicy] flags, so commit-stripping tests inject the route under test explicitly.
 */
@Suppress("TooManyFunctions") // one enqueue helper per scripted shape
class ScriptedLlm @JvmOverloads constructor(
    var route: LlmRoute = DEFAULT_ROUTE,
    private val stripPolicy: LlmStripPolicy = LlmStripPolicy.Never,
) : LlmClient {

    /** One recorded [stream] round: the request as collected plus the route it was addressed to. */
    data class RecordedRequest(
        val index: Int,
        val route: LlmRoute,
        val request: LlmRequest,
    ) {
        /** Convenience views over [request] for assertions. */
        val messages: List<LlmMessage> get() = request.messages
        val toolNames: List<String> get() = request.tools.map { it.name }
        val toolChoice = request.toolChoice
    }

    private val lock = Any()
    private val scripts = ArrayDeque<ScriptedResponse>()
    private val recorded = ArrayList<RecordedRequest>()
    private var lastScript: ScriptedResponse? = null

    /**
     * Supplies a round when the script queue is empty; null (default) fails loudly.
     * The supplier runs at collection time, so it may read the recorded requests.
     */
    var onExhausted: ((RecordedRequest) -> ScriptedResponse)? = null

    /** Snapshot of every recorded request, in collection order. */
    val requests: List<RecordedRequest>
        get() = synchronized(lock) { recorded.toList() }

    /** Number of recorded requests. */
    val requestCount: Int
        get() = synchronized(lock) { recorded.size }

    /** Number of scripted rounds not yet consumed. */
    val remainingScripts: Int
        get() = synchronized(lock) { scripts.size }

    /** The most recently consumed script, or null when no round was collected yet. */
    val lastConsumedScript: ScriptedResponse?
        get() = synchronized(lock) { lastScript }

    /** Appends one ready-made [ScriptedResponse] to the FIFO queue. Returns `this` for chaining. */
    fun enqueue(response: ScriptedResponse): ScriptedLlm = apply {
        synchronized(lock) { scripts.addLast(response) }
    }

    /** Appends several ready-made responses, in order. */
    fun enqueueAll(responses: Iterable<ScriptedResponse>): ScriptedLlm = apply {
        synchronized(lock) { responses.forEach { scripts.addLast(it) } }
    }

    /**
     * Appends a round built with the DSL. The returned gate handles are captured from the
     * builder block (see [ScriptedRoundBuilder.holdBeforeFirstEvent]); the round's provider
     * metadata is tagged with the route in effect now.
     */
    fun enqueue(block: ScriptedRoundBuilder.() -> Unit): ScriptedLlm {
        val response = ScriptedRoundBuilder(route).apply(block).build()
        return enqueue(response)
    }

    /** Appends a text-only round streaming [deltas]. */
    fun enqueueText(
        vararg deltas: String,
        usage: LlmUsage? = null,
        finishReason: String? = null,
        metadata: LlmProviderMetadata? = null,
    ): ScriptedLlm = enqueue(
        ScriptedResponse.text(deltas = deltas, usage = usage, finishReason = finishReason, metadata = metadata),
    )

    /** Appends a round requesting [calls], optionally led by unspoken [textDeltas]. */
    fun enqueueToolCalls(
        calls: List<LlmToolCall>,
        textDeltas: List<String> = emptyList(),
        usage: LlmUsage? = null,
        metadata: LlmProviderMetadata? = null,
    ): ScriptedLlm = enqueue(
        ScriptedResponse.toolCalls(calls = calls, textDeltas = textDeltas, usage = usage, metadata = metadata),
    )

    /** Appends a round failing with [error] (typically an [LlmError] variant). */
    fun enqueueError(
        error: Throwable,
        partialDeltas: List<String> = emptyList(),
        afterDeltas: Int = 0,
    ): ScriptedLlm = enqueue(
        ScriptedResponse.error(error = error, partialDeltas = partialDeltas, afterDeltas = afterDeltas),
    )

    /** Drops all recorded requests and un-consumed scripts; the route and [onExhausted] stay. */
    fun reset() {
        synchronized(lock) {
            recorded.clear()
            scripts.clear()
            lastScript = null
        }
    }

    /** The recorded request at [index], or throws when fewer rounds were collected. */
    fun requestAt(index: Int): RecordedRequest {
        val snapshot = requests
        require(index in snapshot.indices) {
            "No recorded request #$index (only ${snapshot.size} collected)"
        }
        return snapshot[index]
    }

    /** The most recently recorded request, or throws when no round was collected yet. */
    fun lastRequest(): RecordedRequest = synchronized(lock) {
        recorded.lastOrNull() ?: error("ScriptedLlm recorded no requests yet")
    }

    /**
     * Suspends until at least [count] requests were recorded, polling on virtual time.
     * Bounded by [timeoutMs] of (virtual or real, per the caller's dispatcher) time so a broken
     * scenario fails instead of hanging the suite; cancellation propagates.
     */
    suspend fun awaitRequestCount(count: Int, timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS): List<RecordedRequest> {
        var waitedMs = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = requests
            if (snapshot.size >= count) return snapshot
            if (waitedMs >= timeoutMs) {
                throw AssertionError(
                    "ScriptedLlm: expected at least $count requests within ${timeoutMs}ms, got ${snapshot.size}",
                )
            }
            delay(AWAIT_POLL_MS)
            waitedMs += AWAIT_POLL_MS
        }
    }

    /** Fails loudly when scripted rounds remain unconsumed (the scenario under-scripted its rounds). */
    fun verifyExhausted() {
        val remaining = remainingScripts
        if (remaining > 0) {
            throw AssertionError("ScriptedLlm: $remaining scripted round(s) were never consumed")
        }
    }

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        val record = recordRequest(request)
        val script = nextScript(record)
        play(script)
    }

    override fun stripOnCommit(message: LlmMessage.Assistant): LlmMessage.Assistant {
        val metadataRoute = message.metadata?.route ?: return message
        return if (stripPolicy.stripsOnCommit(metadataRoute)) message.copy(metadata = null) else message
    }

    private fun recordRequest(request: LlmRequest): RecordedRequest = synchronized(lock) {
        val record = RecordedRequest(index = recorded.size, route = route, request = request)
        recorded += record
        record
    }

    private fun nextScript(record: RecordedRequest): ScriptedResponse {
        val script = synchronized(lock) {
            if (scripts.isEmpty()) null else scripts.removeFirst().also { lastScript = it }
        }
        if (script != null) return script
        val fallback = onExhausted?.invoke(record)
        if (fallback != null) {
            synchronized(lock) { lastScript = fallback }
            return fallback
        }
        throw AssertionError(
            "ScriptedLlm: no scripted response for request #${record.index} " +
                "(route=${record.route.connectionId}/${record.route.model}); enqueue one round per model round",
        )
    }

    /** Throws the scripted [failure] when [due]; the single throw site of the playback error paths. */
    private fun throwScriptedErrorIfDue(failure: Throwable?, due: Boolean) {
        if (failure != null && due) throw failure
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<LlmEvent>.play(script: ScriptedResponse) {
        script.gateBeforeFirstEvent?.await()
        if (script.delayBeforeMs > 0L) delay(script.delayBeforeMs)
        val failure = script.error
        var emittedDeltas = 0
        for (delta in script.textDeltas) {
            throwScriptedErrorIfDue(failure, emittedDeltas == script.errorAfterDeltas)
            emit(LlmEvent.TextDelta(delta))
            emittedDeltas += 1
            throwScriptedErrorIfDue(failure, emittedDeltas == script.errorAfterDeltas)
            if (script.delayBetweenDeltasMs > 0L) delay(script.delayBetweenDeltasMs)
        }
        // "After every delta" (Int.MAX_VALUE) and "exactly at the end" both fail here, before tool calls.
        throwScriptedErrorIfDue(failure, script.errorAfterDeltas >= script.textDeltas.size)
        script.gateBeforeToolCalls?.await()
        if (script.toolCalls.isNotEmpty()) {
            emit(LlmEvent.ToolCallsComplete(script.toolCalls))
        }
        script.usage?.let { emit(LlmEvent.Usage(it)) }
        script.gateBeforeFinish?.await()
        if (script.delayBeforeFinishMs > 0L) delay(script.delayBeforeFinishMs)
        emit(LlmEvent.Finish(script.effectiveFinishReason(), script.metadata))
    }

    companion object {
        /** Default route recorded for rounds when the test does not configure one. */
        val DEFAULT_ROUTE: LlmRoute = LlmRoute(connectionId = "scripted", model = "scripted-model")

        private const val DEFAULT_AWAIT_TIMEOUT_MS: Long = 10_000L
        private const val AWAIT_POLL_MS: Long = 10L
    }
}
