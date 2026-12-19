package com.bydmate.app.assistant.llm

import android.util.Log
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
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
 * [OpenRouterClient] for the raw SSE transport and [LlmConnectionResolver] for the three
 * slots (primary, fallback, custom extras).
 *
 * Recovery (Section 4.4): a retryable failure on the primary is retried once while no
 * non-blank text delta reached the caller and less than [LlmBudgets.retryWindowMs] elapsed;
 * an HTTP 400 on a request that carried provider extras gets one plain retry (no extras, no
 * cache breakpoint) inside the same window; a remaining failure hands over to the configured
 * fallback while less than [LlmBudgets.fallbackWindowMs] elapsed. Once text reached the
 * caller neither retry nor fallback happens and the round fails with [LlmError.Interrupted].
 * The budgets bound each attempt and each recovery window; the caller (TurnRunner) enforces
 * the round's own deadline.
 *
 * Construct through [create] (production wiring) or the internal constructor with an
 * explicit [LlmSettingsProvider] and [LlmStripPolicy]; there is deliberately no `@Inject`
 * constructor, so DI cannot bind the placeholder [LlmSettingsProvider.Default] or
 * [LlmStripPolicy.Never] by accident.
 */
class OpenAiCompatLlmClient internal constructor(
    private val client: OpenRouterClient,
    private val connections: LlmConnectionResolver,
    private val settings: LlmSettingsProvider,
    private val stripPolicy: LlmStripPolicy,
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
     * an attempt succeeded and emitted its events. A primary failure without forwarded text
     * gets one recovery attempt through [recoverPrimary], then the fallback connection when
     * configured and still inside [LlmBudgets.fallbackWindowMs].
     */
    private suspend fun runRound(
        primary: LlmConnection,
        request: LlmRequest,
        startedAt: Long,
        emit: suspend (LlmEvent) -> Unit,
    ): LlmError? {
        val first = runAttempt(primary, request, emit)
        if (first !is AttemptResult.Failure) return null
        if (first.textForwarded) return first.error

        val recovery = recoverPrimary(primary, request, first, startedAt, emit)
        if (recovery is AttemptResult.Success) return null
        val failure = recovery as? AttemptResult.Failure ?: first
        if (failure.textForwarded) return failure.error

        val fallback = connections.fallback()
        if (fallback != null && nowMs() - startedAt < budgets.fallbackWindowMs) {
            val fallbackResult = runAttempt(fallback, request, emit)
            if (fallbackResult !is AttemptResult.Failure) return null
            return fallbackResult.error
        }
        return failure.error
    }

    /**
     * Applies one primary recovery rule for [failure] inside [LlmBudgets.retryWindowMs]: a
     * retryable failure retries the same request; an HTTP 400 on a request that carried
     * provider extras retries plain (no extras, no cache breakpoint), like the legacy
     * backend, so an unknown extra field cannot silence the agent. Returns
     * [AttemptResult.Success] when the retry succeeded, the retry's [AttemptResult.Failure],
     * or null when no rule applies and the original failure stands.
     */
    private suspend fun recoverPrimary(
        primary: LlmConnection,
        request: LlmRequest,
        failure: AttemptResult.Failure,
        startedAt: Long,
        emit: suspend (LlmEvent) -> Unit,
    ): AttemptResult? {
        if (nowMs() - startedAt >= budgets.retryWindowMs) return null
        if (failure.error.isRetryable()) return runAttempt(primary, request, emit)

        val httpError = failure.error as? LlmError.Http
        if (httpError?.code != 400) return null
        val effort = settings.reasoningEffort().ifBlank { LlmSettingsProvider.DEFAULT_REASONING_EFFORT }
        val extras = LlmWire.providerExtras(primary, effort, withTools = request.tools.isNotEmpty())
        if (extras == null) return null
        Log.w(TAG, "provider ${primary.id} rejected request extras (HTTP 400), retrying plain")
        return runAttempt(primary, request, emit, withExtras = false)
    }

    /**
     * Runs one attempt against [conn], forwarding events to [emit]. A failure after a
     * non-blank text delta reached [emit] becomes [LlmError.Interrupted] and is never
     * retried; a whitespace-only delta does not count, so a blank completion still fails
     * [LlmError.Empty] and stays retryable.
     */
    private suspend fun runAttempt(
        conn: LlmConnection,
        request: LlmRequest,
        emit: suspend (LlmEvent) -> Unit,
        withExtras: Boolean = true,
    ): AttemptResult {
        val textForwarded = AtomicBoolean(false)
        return try {
            performAttempt(conn, request, withExtras) { event ->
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
     * Streams one round over [conn] and emits its events. With [withExtras] false the request
     * carries no provider extras and no cache breakpoint (plain retry after HTTP 400). Text
     * deltas arrive as received; [LlmEvent.ToolCallsComplete], [LlmEvent.Usage] and
     * [LlmEvent.Finish] follow once the stream completed with any text or tool calls.
     */
    private suspend fun performAttempt(
        conn: LlmConnection,
        request: LlmRequest,
        withExtras: Boolean,
        emit: suspend (LlmEvent) -> Unit,
    ) {
        val route = LlmRoute(conn.id, conn.model)
        val hasTools = request.tools.isNotEmpty()
        val extras = if (withExtras) {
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
                cacheStaticPrefix = withExtras && cachesStaticPrefix(conn),
            ),
            tools = LlmWire.wireTools(request.tools).takeIf { hasTools },
            extras = extras,
            toolChoice = request.toolChoice.wire.takeIf { hasTools },
            sessionId = request.sessionId
                ?.takeIf { conn.id == LlmConnectionResolver.ID_OPENROUTER }
                ?.take(SESSION_ID_MAX_LENGTH),
            firstByteTimeoutMs = budgets.firstByteTimeoutMs,
            idleTimeoutMs = budgets.idleTimeoutMs,
            totalTimeoutMs = budgets.totalTimeoutMs,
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
        val parsed = LlmWire.parseRawResponse(raw.message, route)
        if (parsed.content.isNullOrBlank() && parsed.toolCalls.isEmpty()) throw LlmError.Empty()
        if (parsed.toolCalls.isNotEmpty()) emit(LlmEvent.ToolCallsComplete(parsed.toolCalls))
        raw.usage?.let { usage -> emit(LlmEvent.Usage(LlmWire.parseUsage(usage))) }
        emit(LlmEvent.Finish(raw.finishReason, parsed.metadata))
    }

    private fun mapTransportFailure(error: IOException): LlmError = when (error) {
        is LlmStreamTimeoutException -> LlmError.Timeout(
            when (error.stage) {
                LlmStreamTimeoutStage.FIRST_BYTE -> LlmTimeoutStage.FirstByte
                LlmStreamTimeoutStage.IDLE -> LlmTimeoutStage.Idle
                LlmStreamTimeoutStage.TOTAL -> LlmTimeoutStage.Total
            },
        )
        is LlmHttpException -> LlmError.Http(error.code, error)
        else -> LlmError.Network(error)
    }

    private fun LlmError.isRetryable(): Boolean = when (this) {
        is LlmError.Network, is LlmError.Timeout, is LlmError.Empty -> true
        is LlmError.Http -> code == 429 || code >= 500
        is LlmError.Interrupted, is LlmError.Refused -> false
    }

    private fun cachesStaticPrefix(conn: LlmConnection): Boolean =
        conn.id == LlmConnectionResolver.ID_OPENROUTER && !conn.model.startsWith(GEMINI_MODEL_PREFIX)

    private sealed interface AttemptResult {
        data object Success : AttemptResult
        data class Failure(val error: LlmError, val textForwarded: Boolean) : AttemptResult
    }

    companion object {
        private const val SESSION_ID_MAX_LENGTH = 256
        private const val GEMINI_MODEL_PREFIX = "google/gemini"
        private const val TAG = "LlmClient"

        /**
         * Creates the adapter for production wiring: [settings] and [stripPolicy] are
         * required so DI passes the settings-backed reasoning effort and the G1-verified
         * strip policy instead of the placeholders.
         */
        fun create(
            client: OpenRouterClient,
            connections: LlmConnectionResolver,
            settings: LlmSettingsProvider,
            stripPolicy: LlmStripPolicy,
            budgets: LlmBudgets = LlmBudgets(),
        ): OpenAiCompatLlmClient = OpenAiCompatLlmClient(client, connections, settings, stripPolicy, budgets)
    }
}
