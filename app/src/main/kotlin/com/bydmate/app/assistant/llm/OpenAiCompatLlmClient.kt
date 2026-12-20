package com.bydmate.app.assistant.llm

import android.util.Log
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.LlmRequestHeaders
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.remote.LlmStreamTimeoutException
import com.bydmate.app.data.remote.LlmStreamTimeoutStage
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.RawChatRequest
import com.bydmate.app.data.remote.RawChatStreamResult
import com.bydmate.app.data.remote.chatStreamRaw
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [LlmClient] over the OpenAI-compatible connections configured in settings, reusing
 * [OpenRouterClient] for the raw SSE transport and [LlmConnectionResolver] for the four
 * slots (OpenRouter, Google, OpenCode Go, custom).
 *
 * Recovery (Section 4.4): a retryable failure on the starting connection is retried once
 * while no non-blank text delta reached the caller and less than [LlmBudgets.retryWindowMs]
 * elapsed; an HTTP 400 gets two rungs inside that window — first a plain retry (no provider
 * extras, no cache breakpoint), then a retry that also omits replayed provider metadata and
 * `tool_choice`; a remaining failure hands over to the other configured connection while
 * less than [LlmBudgets.fallbackWindowMs] elapsed. Once text reached the caller neither retry
 * nor fallback happens and the round fails with [LlmError.Interrupted]. A round whose
 * [LlmRequest.preferredRoute] names the previous round's route starts on that route so a
 * mid-turn fallback stays sticky for the rest of the turn. The budgets bound each attempt and
 * each recovery window; the caller (TurnRunner) enforces the round's own deadline.
 *
 * Construct through [create] (production wiring) or the internal constructor with an
 * explicit [LlmSettingsProvider] and [LlmStripPolicy]; there is deliberately no `@Inject`
 * constructor, so DI cannot bind the placeholder [LlmSettingsProvider.Default] by accident.
 * The strip policy defaults to [LlmStripPolicy.Default]: OpenRouter and OpenCode Go routes
 * strip committed metadata, Google direct and custom keep it.
 */
class OpenAiCompatLlmClient internal constructor(
    private val client: OpenRouterClient,
    private val connections: LlmConnectionResolver,
    private val settings: LlmSettingsProvider,
    private val stripPolicy: LlmStripPolicy = LlmStripPolicy.Default,
    private val budgets: LlmBudgets = LlmBudgets(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : LlmClient {
    override fun stream(request: LlmRequest): Flow<LlmEvent> = channelFlow {
        val primary = connections.primary()
        if (primary == null) {
            close(LlmError.Refused())
            return@channelFlow
        }
        val startedAt = nowMs()
        val failure = runRound(primary, request, startedAt) { event -> send(event) }
        if (failure != null) close(failure)
    }

    override fun stripOnCommit(message: LlmMessage.Assistant): LlmMessage.Assistant {
        val route = message.metadata?.route ?: return message
        return if (stripPolicy.stripsOnCommit(route)) message.copy(metadata = null) else message
    }

    /**
     * Runs the attempt sequence for [request] and returns the terminal error, or null when
     * an attempt succeeded and emitted its events. The first attempt starts on the route in
     * [LlmRequest.preferredRoute] when configured (sticky fallback for the rest of the turn),
     * otherwise on [primary]. A starting-connection failure without forwarded text gets one
     * recovery attempt through [recoverPrimary], then the other connection when configured
     * and still inside [LlmBudgets.fallbackWindowMs].
     */
    private suspend fun runRound(
        primary: LlmConnection,
        request: LlmRequest,
        startedAt: Long,
        emit: suspend (LlmEvent) -> Unit,
    ): LlmError? {
        val (start, alternate) = startingConnections(primary, request)
        val first = runAttempt(start, request, emit)
        if (first !is AttemptResult.Failure) return null
        if (first.textForwarded) return first.error

        val recovery = recoverPrimary(start, request, first, startedAt, emit)
        if (recovery is AttemptResult.Success) return null
        val failure = recovery as? AttemptResult.Failure ?: first
        if (failure.textForwarded) return failure.error
        if (alternate == null || alternate === start) return failure.error
        if (nowMs() - startedAt >= budgets.fallbackWindowMs) return failure.error
        val fallbackResult = runAttempt(alternate, request, emit)
        if (fallbackResult is AttemptResult.Failure) return fallbackResult.error
        return null
    }

    /**
     * Picks the connection this round starts on and the other configured connection to fall
     * back to. The preferred route wins when configured (sticky fallback for the rest of the
     * turn); matching the primary first keeps a duplicate fallback from being preferred later.
     * Suspends while [LlmConnectionResolver.fallback] resolves the fallback connection.
     */
    private suspend fun startingConnections(
        primary: LlmConnection,
        request: LlmRequest,
    ): Pair<LlmConnection, LlmConnection?> {
        val fallback = connections.fallback()
        val start = preferredConnection(primary, fallback, request.preferredRoute) ?: primary
        val alternate = when {
            start === primary -> fallback
            start === fallback -> primary
            else -> fallback
        }
        return start to alternate
    }

    private fun preferredConnection(
        primary: LlmConnection,
        fallback: LlmConnection?,
        wanted: LlmRoute?,
    ): LlmConnection? {
        if (wanted == null) return null
        if (routeOf(primary) == wanted) return primary
        if (fallback != null && fallback !== primary && routeOf(fallback) == wanted) return fallback
        return null
    }

    /**
     * Applies the recovery rules for [failure] on [conn] inside [LlmBudgets.retryWindowMs]: a
     * retryable failure retries the same request; an HTTP 400 gets a plain retry (no extras,
     * no cache breakpoint) when the request carried provider extras, then a second rung that
     * also drops replayed provider metadata and `tool_choice`. Returns [AttemptResult.Success]
     * when a retry succeeded, the last retry's [AttemptResult.Failure], or null when no rule
     * applies and the original failure stands.
     */
    private suspend fun recoverPrimary(
        conn: LlmConnection,
        request: LlmRequest,
        failure: AttemptResult.Failure,
        startedAt: Long,
        emit: suspend (LlmEvent) -> Unit,
    ): AttemptResult? {
        if (nowMs() - startedAt >= budgets.retryWindowMs) return null
        if (failure.error.isRetryable()) return runAttempt(conn, request, emit)

        if ((failure.error as? LlmError.Http)?.code != 400) return null
        val effort = settings.reasoningEffort().ifBlank { LlmSettingsProvider.DEFAULT_REASONING_EFFORT }
        val extras = LlmWire.providerExtras(conn, effort, withTools = request.tools.isNotEmpty())
        var current = failure
        if (extras != null) {
            Log.w(TAG, "provider ${conn.id} rejected request extras (HTTP 400), retrying plain")
            val plain = runAttempt(conn, request, emit, AttemptShape(withExtras = false))
            if (plain !is AttemptResult.Failure) return plain
            if (plain.textForwarded) return plain
            current = plain
            if ((plain.error as? LlmError.Http)?.code != 400) return plain
        }
        if (nowMs() - startedAt >= budgets.retryWindowMs) return current
        Log.w(TAG, "provider ${conn.id} rejected request (HTTP 400), retrying without replayed metadata and tool_choice")
        return runAttempt(
            conn,
            request,
            emit,
            AttemptShape(withExtras = false, dropReplayMetadata = true, dropToolChoice = true),
        )
    }

    /**
     * Runs one attempt against [conn], forwarding events to [emit], with the request shaped by
     * [shape]. A failure after a non-blank text delta reached [emit] becomes
     * [LlmError.Interrupted] and is never retried; a whitespace-only delta does not count, so a
     * blank completion still fails [LlmError.Empty] and stays retryable.
     */
    private suspend fun runAttempt(
        conn: LlmConnection,
        request: LlmRequest,
        emit: suspend (LlmEvent) -> Unit,
        shape: AttemptShape = AttemptShape(),
    ): AttemptResult {
        val textForwarded = AtomicBoolean(false)
        return try {
            performAttempt(conn, request, shape) { event ->
                if (event is LlmEvent.TextDelta && event.text.isNotBlank()) textForwarded.set(true)
                emit(event)
            }
            AttemptResult.Success
        } catch (e: LlmError) {
            val forwarded = textForwarded.get()
            AttemptResult.Failure(if (forwarded) LlmError.Interrupted(e) else e, forwarded)
        }
    }

    /**
     * Streams one round over [conn] and emits its events, shaped by [shape]. With
     * [AttemptShape.withExtras] false the request carries no provider extras and no cache
     * breakpoint (plain retry after HTTP 400); replayed metadata is matched to
     * [LlmRequest.preferredUpstream] unless [AttemptShape.dropReplayMetadata]; `tool_choice` is
     * omitted when [AttemptShape.dropToolChoice]. Text deltas arrive as received;
     * [LlmEvent.ToolCallsComplete], [LlmEvent.Usage] and [LlmEvent.Finish] follow once the
     * stream completed with any text or tool calls.
     */
    private suspend fun performAttempt(
        conn: LlmConnection,
        request: LlmRequest,
        shape: AttemptShape,
        emit: suspend (LlmEvent) -> Unit,
    ) {
        val route = routeOf(conn)
        val hasTools = request.tools.isNotEmpty()
        val extras = if (shape.withExtras) {
            val effort = settings.reasoningEffort().ifBlank { LlmSettingsProvider.DEFAULT_REASONING_EFFORT }
            LlmWire.providerExtras(conn, effort, withTools = hasTools)
        } else {
            null
        }
        val rawRequest = RawChatRequest(
            modelId = conn.model,
            messages = LlmWire.wireMessages(
                request.messages,
                route,
                cacheStaticPrefix = shape.withExtras && cachesStaticPrefix(conn),
                upstream = request.preferredUpstream,
                replayMetadata = !shape.dropReplayMetadata,
            ),
            tools = LlmWire.wireTools(request.tools).takeIf { hasTools },
            extras = extras,
            toolChoice = if (shape.dropToolChoice) null else request.toolChoice.wire.takeIf { hasTools },
            sessionId = request.sessionId
                ?.takeIf { conn.id == LlmConnectionResolver.ID_OPENROUTER }
                ?.take(SESSION_ID_MAX_LENGTH),
            firstByteTimeoutMs = budgets.firstByteTimeoutMs,
            idleTimeoutMs = budgets.idleTimeoutMs,
            totalTimeoutMs = budgets.totalTimeoutMs,
            headers = LlmRequestHeaders.forConnection(conn, request.sessionId),
        )
        val raw = try {
            client.chatStreamRaw(conn.baseUrl, conn.apiKey, rawRequest) { piece ->
                emit(LlmEvent.TextDelta(piece))
            }
        } catch (e: IOException) {
            throw mapTransportFailure(e)
        } catch (e: JSONException) {
            throw LlmError.Network(e)
        }
        emitResponse(raw, route, emit)
    }

    /** Emits the completed-round events; a missing or blank completion fails with [LlmError.Empty]. */
    private suspend fun emitResponse(
        raw: RawChatStreamResult,
        route: LlmRoute,
        emit: suspend (LlmEvent) -> Unit,
    ) {
        val parsed = LlmWire.parseRawResponse(raw.message, route, raw.provider)
        if (parsed.content.isNullOrBlank() && parsed.toolCalls.isEmpty()) throw LlmError.Empty()
        if (parsed.toolCalls.isNotEmpty()) emit(LlmEvent.ToolCallsComplete(parsed.toolCalls))
        raw.usage?.let { usage -> emit(LlmEvent.Usage(LlmWire.parseUsage(usage))) }
        emit(LlmEvent.Finish(raw.finishReason, parsed.metadata, route, parsed.upstream))
    }

    private fun cachesStaticPrefix(conn: LlmConnection): Boolean =
        conn.id == LlmConnectionResolver.ID_OPENROUTER && !conn.model.startsWith(GEMINI_MODEL_PREFIX)

    /** Request-shaping flags of one attempt: the extra/plain rung and what a 400 retry drops. */
    private data class AttemptShape(
        val withExtras: Boolean = true,
        val dropReplayMetadata: Boolean = false,
        val dropToolChoice: Boolean = false,
    )

    private sealed interface AttemptResult {
        data object Success : AttemptResult
        data class Failure(val error: LlmError, val textForwarded: Boolean) : AttemptResult
    }

    companion object {
        private const val SESSION_ID_MAX_LENGTH = 256
        private const val GEMINI_MODEL_PREFIX = "google/gemini"
        private const val TAG = "LlmClient"

        /**
         * Creates the adapter for production wiring. [settings] is required; [stripPolicy]
         * defaults to [LlmStripPolicy.Default] (OpenRouter and OpenCode Go strip, Google direct
         * and custom keep).
         */
        fun create(
            client: OpenRouterClient,
            connections: LlmConnectionResolver,
            settings: LlmSettingsProvider,
            stripPolicy: LlmStripPolicy = LlmStripPolicy.Default,
            budgets: LlmBudgets = LlmBudgets(),
        ): OpenAiCompatLlmClient = OpenAiCompatLlmClient(client, connections, settings, stripPolicy, budgets)
    }
}

private fun routeOf(connection: LlmConnection): LlmRoute = LlmRoute(connection.id, connection.model)

private fun mapTransportFailure(error: IOException): LlmError = when (error) {
    is LlmStreamTimeoutException -> LlmError.Timeout(
        when (error.stage) {
            LlmStreamTimeoutStage.FIRST_BYTE -> LlmTimeoutStage.FirstByte
            LlmStreamTimeoutStage.IDLE -> LlmTimeoutStage.Idle
            LlmStreamTimeoutStage.TOTAL -> LlmTimeoutStage.Total
        },
    )
    is LlmHttpException -> LlmError.Http(error.code, error, error.body)
    else -> LlmError.Network(error)
}

private fun LlmError.isRetryable(): Boolean = when (this) {
    is LlmError.Network, is LlmError.Timeout, is LlmError.Empty -> true
    is LlmError.Http -> code == 429 || code >= 500
    is LlmError.Interrupted, is LlmError.Refused -> false
}
