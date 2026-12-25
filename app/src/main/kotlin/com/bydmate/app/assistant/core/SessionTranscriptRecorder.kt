package com.bydmate.app.assistant.core

import android.util.Log
import com.bydmate.app.assistant.llm.LlmRoute
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolResult
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sink for finished assistant turns, the hook the core turn pipeline calls once a [TurnOutput]
 * exists.
 *
 * U1-B wiring: add `sessionId: String = ""` and `chainId: String = ""` to [TurnOutput] and a
 * `chainId: String` to [Conversation] (inherited by a compaction successor, fresh when idle
 * expiry or a model-facing settings change starts a new conversation), then call
 * `onTurn(input, output, output.sessionId, output.chainId)` from [TurnRunner] and
 * `onSessionBound(conversation.id, conversation.chainId)` when a conversation is created; when no
 * chain id is available yet pass the conversation ids (`sessionId = conversation.id`,
 * `chainId = conversation.chainId`, or leave `chainId` empty and the session id is used).
 * Recording failures never reach the caller.
 */
interface TurnTranscriptSink {
    /**
     * Records one finished turn for [sessionId] in the chain [chainId].
     *
     * @param sessionId Conversation id whose LLM rounds belong to the turn; empty when unknown.
     * @param chainId Transcript chain identity; empty means "same chain as the session id".
     */
    fun onTurn(input: TurnInput, output: TurnOutput, sessionId: String = "", chainId: String = "")

    companion object {
        /** Sink that records nothing. */
        val None: TurnTranscriptSink = object : TurnTranscriptSink {
            override fun onTurn(input: TurnInput, output: TurnOutput, sessionId: String, chainId: String) = Unit
        }
    }
}

/**
 * One streamed LLM round as captured by [com.bydmate.app.assistant.llm.RecordingLlmClient],
 * keyed by the request's session id (the conversation id).
 *
 * @property atWallMs Wall-clock time (epoch ms) the round finished or failed.
 * @property ttftMs Time from the round start to the first text delta, or null when no text arrived.
 * @property failure Typed failure that ended the round, or null on a successful round.
 * @property errorKind Simple class name of the thrown transport error, or null.
 * @property errorMessage Sanitized transport error message, or null.
 * @property errorMessageRedacted True when the transport error message had personal data masked.
 * @property httpBody Redacted provider response body of an HTTP failure, or null.
 * @property text Reply text the round streamed (unbounded; the recorder caps it when storing).
 * @property reasoning Sanitized reasoning text extracted from Finish metadata (`reasoning_details`
 *   and the native OpenCode Go `_responses_reasoning`/`_messages_thinking`/`_gemini_parts` shapes);
 *   empty when absent (an absent reasoning is not distinguished from reasoning filtered to blank).
 * @property reasoningRedacted True when masking changed the reasoning text.
 * @property route Route that answered the round, or null when unreported.
 * @property upstream Upstream provider that answered the round, or null when unreported.
 */
data class LlmRoundCapture(
    val sessionId: String,
    val atWallMs: Long,
    val ttftMs: Long? = null,
    val durationMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val metadataBytes: Int = 0,
    val finishReason: String? = null,
    val failure: AssistantFailure? = null,
    val errorKind: String? = null,
    val errorMessage: String? = null,
    val errorMessageRedacted: Boolean = false,
    val httpBody: String? = null,
    val text: String = "",
    val reasoning: List<String> = emptyList(),
    val reasoningRedacted: Boolean = false,
    val route: LlmRoute? = null,
    val upstream: String? = null,
)

/** Sink the LLM decorator reports each finished or failed round to. */
fun interface LlmRoundSink {
    /**
     * Reports one round [capture]. The call must never throw, alter the streamed round or wait
     * for disk IO; persistence is scheduled on the store's background thread.
     */
    fun onRoundCaptured(capture: LlmRoundCapture)

    companion object {
        /** Sink that drops every round. */
        val None: LlmRoundSink = LlmRoundSink { }
    }
}

/**
 * App-scoped, thread-safe recorder that builds the session transcript chain by chain and persists
 * it through [SessionTranscriptStore].
 *
 * Chain rules: a chain is one LLM conversation context. Rounds are keyed by the request session
 * id and the chain's conversation ids accumulate in `sessionIds`; a compaction keeps the same
 * chain (its successor conversation id joins the chain), while a new chain id starts a new chain
 * and finalizes the previous one. When no explicit chain id is supplied the bound chain id of the
 * session, else the session id, is used. Rounds of a session that is neither bound nor stored as a
 * real chain go to a provisional chain keyed by the session id (a stored chain whose chain id is
 * the session id and that has no turns yet stays provisional on every later round) and never
 * finalize or take over the active chain; the next [onTurn] or [onSessionBound] of that session
 * merges the provisional chain into its real chain, so a cancelled or crashed successor turn does
 * not finalize the chain.
 *
 * A detached automation turn ([TurnInput.Automation]) is recorded in its own isolated chain and
 * leaves the live active chain untouched (neither finalized nor replaced); its chain is marked
 * finished after its turn, while reply lines and empty-session lookups keep resolving only to the
 * live active chain. The detached reply is spoken outside the Stage, so its TTS hook reports the
 * spoken line through [onDetachedSpokenLine] with that chain's id.
 *
 * All per-session hooks ([onRoundCaptured], [onToolFailure], [onError], [onStageTrace], [onTurn])
 * must pass the same conversation id for the same conversation. Pending rounds/tools/errors keep
 * at most [MAX_PENDING_SESSIONS] sessions (least recently used evicted) and
 * [SessionTranscriptLimits.MAX_ROUNDS] / [MAX_TOOLS] / [MAX_ERRORS] entries per session.
 *
 * Sanitization: every stored text goes through [SessionTranscriptSanitizer]; `contact_details`
 * and `call` arguments are `<N chars, redacted>`, phone numbers, coordinates/addresses, contact
 * identifiers and secrets are masked, provider metadata is dropped except the extracted
 * reasoning text. `redacted` flags mark records where something was masked.
 *
 * U1-B wiring contract (all hooks are additive; this file compiles before U1-B exists):
 * - Turn completion: call [onTurn] (through [TurnTranscriptSink]) with the conversation id and
 *   the chain id: pass the additive `TurnOutput.sessionId` / `TurnOutput.chainId` (see
 *   [TurnTranscriptSink]).
 * - Session binding: call [onSessionBound] with the conversation id and its chain id when a
 *   conversation is created or replaced by a compaction successor, so that its first LLM rounds
 *   attach to the inherited chain before any turn exists. Without the binding the first rounds of
 *   a successor land in a provisional chain (keyed by its session id) that [onTurn] merges into
 *   the inherited chain.
 * - LLM rounds: wrap the production `LlmClient` in `RecordingLlmClient(delegate, sink = recorder)`
 *   in DI; the decorator reports through [onRoundCaptured] and the rounds are attached to the
 *   next [onTurn] of that session.
 * - Compaction: when `ConversationStore` compacts a conversation, call
 *   `onCompaction(chainId, digest)` with the inherited chain id and the compaction digest; the
 *   successor's session id then joins the chain through its turns and rounds.
 * - Stage / TTS: forward the Stage's `TranscriptSink.onUserLine` to [onUserLine] (alongside the
 *   overlay sink); wire the Stage's turn-bound hooks: `onReplyDisplayed` -> [onDisplayedLine] and
 *   `onReplySpoken` -> [onSpokenLine] (not `TranscriptSink.onReplyLine`, which also carries wait
 *   cues and app phrases). Once the Stage's speech drains, it calls [onStageTrace] with the
 *   turn's `TurnTrace` (it shares the `TurnOutput.trace` instance) so the recorded turn receives
 *   its Stage events and audio timings. A detached automation reply spoken outside the Stage is
 *   reported with [onDetachedSpokenLine]. [onUserLine] has no session parameter: it fills the
 *   next turn of any session that carries no driver text, so a second utterance before that turn
 *   replaces the first.
 * - Tool failures and errors: [onToolFailure] (from an executor outcome callback) and [onError]
 *   add pending tool/error entries consumed by the next turn of that session; [onTurn] already
 *   records every `TurnOutput.toolOutcomes` entry and the turn/round failures.
 * - Conversation end: call [onChainClosed] when the conversation ends (idle expiry, model-facing
 *   settings change); recording a new chain id or binding a new chain id finalizes the previous
 *   chain automatically.
 */
@Singleton
@Suppress("TooManyFunctions", "LargeClass") // one recording method per transcript event kind; one cohesive event sink
class SessionTranscriptRecorder internal constructor(
    private val store: SessionTranscriptStore,
    private val clock: () -> Long,
) : TurnTranscriptSink, LlmRoundSink {
    @Inject
    constructor(store: SessionTranscriptStore) : this(store, { System.currentTimeMillis() })

    private val lock = Any()

    // Access-ordered maps: the least recently used session is evicted first when the cap is hit.
    private val pendingRounds = LinkedHashMap<String, MutableList<LlmRoundCapture>>(16, 0.75f, true)
    private val pendingTools = LinkedHashMap<String, MutableList<TranscriptTool>>(16, 0.75f, true)
    private val pendingErrors = LinkedHashMap<String, MutableList<TranscriptError>>(16, 0.75f, true)
    private val sessionChains = LinkedHashMap<String, String>(16, 0.75f, true)
    private val detachedChains = LinkedHashMap<String, Unit>(16, 0.75f, true)
    private var activeChainId: String = ""
    private var pendingUserLine: String = ""
    private var pendingUserLineRedacted: Boolean = false

    // --- Turn transcript sink ---

    override fun onTurn(input: TurnInput, output: TurnOutput, sessionId: String, chainId: String) = guarded {
        val sessionKey = sessionId.trim()
        val detached = input.origin == TurnOrigin.AUTOMATION
        val now = clock()
        synchronized(lock) {
            val targetId = resolveTurnChainIdLocked(sessionKey, chainId, now, detached)
            val chain = prepareChainLocked(targetId, input.origin, output, now, detached)
            val pending = PendingForTurn(
                rounds = pendingRounds.remove(sessionKey).orEmpty(),
                tools = pendingTools.remove(sessionKey).orEmpty(),
                errors = pendingErrors.remove(sessionKey).orEmpty(),
                userLine = pendingUserLine,
                userLineRedacted = pendingUserLineRedacted,
            )
            pendingUserLine = ""
            pendingUserLineRedacted = false
            val turn = buildTurn(input, output, pending, now)
            val updated = chain.copy(
                turns = (chain.turns + turn).takeLast(SessionTranscriptLimits.MAX_TURNS),
                endedWallMs = maxOf(chain.endedWallMs, now),
                finalized = if (detached) targetId != activeChainId else false,
                origin = chain.origin ?: turn.origin,
                sessionIds = appendSessionId(chain.sessionIds, sessionKey),
                transport = transportAfter(chain.transport, pending.rounds),
            )
            store.upsert(updated)
            if (!detached) activeChainId = targetId
        }
    }

    // --- LLM round sink ---

    override fun onRoundCaptured(capture: LlmRoundCapture) = guarded {
        val sessionId = capture.sessionId.trim()
        if (sessionId.isEmpty()) return@guarded
        synchronized(lock) {
            rememberPending(pendingRounds, sessionId, capture, SessionTranscriptLimits.MAX_ROUNDS)
            val chain = chainForSessionLocked(sessionId, capture.atWallMs)
            store.publish(
                chain.copy(
                    startedWallMs = if (chain.startedWallMs == 0L) capture.atWallMs else chain.startedWallMs,
                    endedWallMs = maxOf(chain.endedWallMs, capture.atWallMs),
                    transport = transportAfter(chain.transport, listOf(capture)),
                    sessionIds = appendSessionId(chain.sessionIds, sessionId),
                ),
            )
        }
    }

    /**
     * Binds conversation [sessionId] to the transcript chain [chainId], so the session's LLM
     * rounds attach to that chain before its first [onTurn] arrives (a compaction successor's
     * rounds start before its turn output exists).
     *
     * Binding a chain id different from the active chain finalizes the active chain (a new
     * conversation is a new chain); binding the active chain id again (compaction successor) only
     * adds the session id to the chain. A provisional chain keyed by [sessionId] (rounds that
     * arrived before the binding) is merged into [chainId]. A [chainId] that is not stored yet is
     * not published as an empty chain here: it is created by its first round or [onTurn]. Optional
     * when [onTurn] carries the chain id: without the binding the session's rounds stay on the
     * provisional chain (later rounds included) until [onTurn] merges them into [chainId].
     */
    fun onSessionBound(sessionId: String, chainId: String) = guarded {
        val sessionKey = sessionId.trim()
        val chainKey = chainId.trim()
        if (sessionKey.isEmpty() || chainKey.isEmpty()) return@guarded
        synchronized(lock) {
            val now = clock()
            if (activeChainId.isNotEmpty() && activeChainId != chainKey) finalizeChainLocked(activeChainId, now)
            rememberSessionChainLocked(sessionKey, chainKey)
            attachProvisionalLocked(sessionKey, chainKey)
            val existing = store.getChain(chainKey)
            if (existing != null) {
                val updated = existing.copy(sessionIds = appendSessionId(existing.sessionIds, sessionKey))
                if (updated != existing) store.publish(updated)
            }
            activeChainId = chainKey
        }
    }

    // --- Stage, TTS and error hooks ---

    /**
     * Records the driver's transcript line; it fills the next turn's input text when the turn
     * carries none (the next [onTurn] of any session consumes it).
     */
    fun onUserLine(text: String) = guarded {
        val sanitized = SessionTranscriptSanitizer.sanitizeText(text)
        synchronized(lock) {
            pendingUserLine = sanitized.text
            pendingUserLineRedacted = sanitized.redacted
        }
    }

    /** Records a reply line TTS spoke (audio started) on the latest turn of the active chain. */
    fun onSpokenLine(text: String) = guarded { appendReplyLine(text, spoken = true) }

    /** Records a reply line shown on screen on the latest turn of the active chain. */
    fun onDisplayedLine(text: String) = guarded { appendReplyLine(text, spoken = false) }

    /**
     * Records a reply line the voice action spoke for the detached automation chain [chainId]
     * (a chain recorded by a detached turn); an unknown or non-detached chain id is ignored.
     */
    fun onDetachedSpokenLine(chainId: String, text: String) = guarded {
        val key = chainId.trim()
        val sanitized = SessionTranscriptSanitizer.sanitizeText(text)
        if (sanitized.text.isBlank()) return@guarded
        synchronized(lock) {
            if (key.isEmpty() || key !in detachedChains) return@guarded
            val chain = store.getChain(key) ?: return@guarded
            appendReplyLineLocked(chain, sanitized, spoken = true)
        }
    }

    /**
     * Records a failed tool call of [sessionId] ahead of its turn output (consumed by the next
     * [onTurn] of that session); a successful result is ignored. The same call arriving again in
     * `TurnOutput.toolOutcomes` replaces the pending entry, so nothing is stored twice.
     */
    fun onToolFailure(sessionId: String, call: ToolCall, result: ToolResult, durationMs: Long = 0L) = guarded {
        if (result.ok) return@guarded
        val name = SessionTranscriptSanitizer.sanitizeText(call.name, SessionTranscriptLimits.MAX_ID_CHARS)
        val callId = SessionTranscriptSanitizer.sanitizeText(call.id, SessionTranscriptLimits.MAX_ID_CHARS)
        val linkContent = result.origin.isPhoneContent ||
            PhoneContentPolicy.toolContentOrigin(call.name, call.argumentsJson, result.json).isPhoneContent
        val args = transcriptArguments(call.name, call.argumentsJson, linkContent)
        val status = SessionTranscriptSanitizer.sanitizeText(result.status, SessionTranscriptLimits.MAX_ID_CHARS)
        val resultText = transcriptResult(result.json, linkContent)
        val idRedacted = callId.redacted || name.redacted
        val contentRedacted = args.redacted || resultText.redacted || status.redacted
        val tool = TranscriptTool(
            callId = callId.text,
            name = name.text,
            argumentsJson = args.text,
            status = status.text,
            ok = false,
            endsTurn = result.endsTurn,
            resultJson = resultText.text,
            durationMs = durationMs.coerceAtLeast(0L),
            errorKind = status.text.takeIf { it.isNotBlank() },
            redacted = contentRedacted || idRedacted,
        )
        val error = TranscriptError(
            atMs = clock(),
            kind = ERROR_KIND_TOOL,
            message = "${name.text}: ${status.text}".trim(),
            redacted = name.redacted || status.redacted,
        )
        synchronized(lock) {
            val key = sessionId.trim()
            rememberPending(pendingTools, key, tool, SessionTranscriptLimits.MAX_TOOLS)
            rememberPending(pendingErrors, key, error, SessionTranscriptLimits.MAX_ERRORS)
        }
    }

    /**
     * Updates the latest recorded turn of [sessionId] with the Stage events and audio timings of
     * [trace] (the turn's `TurnOutput.trace` after speech drained). Without a recorded turn for
     * the chain the call is a no-op.
     */
    fun onStageTrace(sessionId: String, trace: TurnTrace) = guarded {
        val events = trace.stageEvents.mapNotNull(::toStageEvent).takeLast(SessionTranscriptLimits.MAX_STAGE_EVENTS)
        val key = sessionId.trim()
        val now = clock()
        synchronized(lock) {
            val chainId = resolveChainIdForSessionLocked(key) ?: return@guarded
            val chain = store.getChain(chainId) ?: return@guarded
            val index = turnIndexFor(chain, trace.turnId)
            if (index < 0) return@guarded
            val existing = chain.turns[index]
            val updated = existing.copy(
                stageEvents = events,
                durations = existing.durations.copy(
                    inputToFirstTextMs = trace.firstTextDeltaLatencyMs ?: existing.durations.inputToFirstTextMs,
                    firstAudioMs = firstAudioDelta(trace) ?: existing.durations.firstAudioMs,
                    firstAudioLatencyMs = trace.firstAudioLatencyMs ?: existing.durations.firstAudioLatencyMs,
                    totalMs = trace.totalMs ?: existing.durations.totalMs,
                ),
            )
            val turns = chain.turns.toMutableList().also { it[index] = updated }
            store.publish(chain.copy(turns = turns, endedWallMs = maxOf(chain.endedWallMs, now)))
        }
    }

    /**
     * Records a compaction marker [digest] at [atWallMs] on the chain [chainId] (empty = active
     * chain); the chain is not finalized, because compaction successors stay in the same chain.
     */
    fun onCompaction(chainId: String, digest: String, atWallMs: Long = clock()) = guarded {
        val sanitized = SessionTranscriptSanitizer.sanitizeText(digest)
        synchronized(lock) {
            val targetId = chainId.trim().ifEmpty { activeChainId }.ifEmpty { return@guarded }
            val existing = store.getChain(targetId) ?: SessionTranscript(chainId = targetId, startedWallMs = atWallMs)
            val marker = TranscriptCompaction(atMs = atWallMs, digest = sanitized.text)
            val updated = existing.copy(
                compactions = (existing.compactions + marker).sortedBy { it.atMs }
                    .takeLast(SessionTranscriptLimits.MAX_COMPACTIONS),
                endedWallMs = maxOf(existing.endedWallMs, atWallMs),
            )
            store.publish(updated)
            if (activeChainId.isEmpty()) activeChainId = targetId
        }
    }

    /**
     * Records one sanitized error entry for [sessionId], consumed by the next [onTurn] of that
     * session. [kind] is a short caller label (`llm`, `tool`, `tts`, `stage`, ...); [failure] is
     * the typed failure when the error maps to one.
     */
    fun onError(sessionId: String, kind: String, message: String, failure: AssistantFailure? = null) = guarded {
        val cleanKind = SessionTranscriptSanitizer.sanitizeText(kind, SessionTranscriptLimits.MAX_ID_CHARS)
        val sanitized = SessionTranscriptSanitizer.sanitizeText(message)
        val error = TranscriptError(
            atMs = clock(),
            kind = cleanKind.text,
            message = sanitized.text,
            failure = failure,
            redacted = cleanKind.redacted || sanitized.redacted,
        )
        synchronized(lock) {
            rememberPending(pendingErrors, sessionId.trim(), error, SessionTranscriptLimits.MAX_ERRORS)
        }
    }

    /** Finalizes the chain [chainId] (empty = active chain): marks it finalized and releases the active slot. */
    fun onChainClosed(chainId: String = "", atWallMs: Long = clock()) = guarded {
        synchronized(lock) {
            val targetId = chainId.trim().ifEmpty { activeChainId }
            if (targetId.isEmpty()) return@guarded
            finalizeChainLocked(targetId, atWallMs)
            if (activeChainId == targetId) activeChainId = ""
        }
    }

    // --- Chain resolution ---

    private fun resolveTurnChainIdLocked(
        sessionKey: String,
        explicitChainId: String,
        now: Long,
        detached: Boolean,
    ): String {
        val bound = if (sessionKey.isEmpty()) "" else sessionChains[sessionKey].orEmpty()
        val explicit = explicitChainId.trim().ifEmpty { bound }
        val targetId = if (detached) {
            explicit.ifEmpty { sessionKey }.ifEmpty { "detached-$now" }
        } else {
            explicit.ifEmpty { sessionKey }.ifEmpty { activeChainId }.ifEmpty { "local-$now" }
        }
        if (detached) rememberDetachedChainLocked(targetId)
        attachProvisionalLocked(sessionKey, targetId, detached)
        if (sessionKey.isNotEmpty()) rememberSessionChainLocked(sessionKey, targetId)
        return targetId
    }

    /**
     * Merges a provisional chain keyed by [sessionKey] (rounds recorded before the session's
     * chain id was known) into the chain [targetId] and removes the provisional entry. A
     * [detached] turn never takes over the live active chain slot.
     */
    private fun attachProvisionalLocked(sessionKey: String, targetId: String, detached: Boolean = false) {
        if (sessionKey.isEmpty() || sessionKey == targetId) return
        val provisional = store.getChain(sessionKey) ?: return
        val target = store.getChain(targetId)
        if (target == null) {
            store.upsert(provisional.copy(chainId = targetId))
        } else {
            store.upsert(mergeChains(target, provisional))
        }
        store.remove(sessionKey)
        if (!detached && activeChainId == sessionKey) activeChainId = targetId
        if (sessionChains[sessionKey] == sessionKey) sessionChains[sessionKey] = targetId
    }

    private fun rememberSessionChainLocked(sessionKey: String, chainId: String) {
        sessionChains[sessionKey] = chainId
        while (sessionChains.size > MAX_BOUND_SESSIONS) {
            val oldest = sessionChains.keys.firstOrNull() ?: break
            sessionChains.remove(oldest)
        }
    }

    private fun prepareChainLocked(
        targetId: String,
        origin: TurnOrigin,
        output: TurnOutput,
        now: Long,
        detached: Boolean,
    ): SessionTranscript {
        if (detached) {
            rememberDetachedChainLocked(targetId)
            return store.getChain(targetId) ?: SessionTranscript(
                chainId = targetId,
                startedWallMs = turnStartWallMs(output, now),
                origin = origin,
            )
        }
        if (activeChainId.isNotEmpty() && activeChainId != targetId) finalizeChainLocked(activeChainId, now)
        val existing = store.getChain(targetId)
        activeChainId = targetId
        return existing ?: SessionTranscript(
            chainId = targetId,
            startedWallMs = turnStartWallMs(output, now),
            origin = origin,
        )
    }

    /** Remembers a detached automation chain so it never becomes the live active chain. */
    private fun rememberDetachedChainLocked(chainId: String) {
        val clean = chainId.trim()
        if (clean.isEmpty()) return
        detachedChains[clean] = Unit
        while (detachedChains.size > MAX_DETACHED_CHAINS) {
            val oldest = detachedChains.keys.firstOrNull() ?: break
            detachedChains.remove(oldest)
        }
    }

    /**
     * Chain a round of [sessionId] belongs to: its bound chain (see [onSessionBound]), the active
     * chain when it lists the session, a stored chain listing it, or a provisional chain keyed by
     * [sessionId]. A provisional chain (see [isProvisional]) is returned as is on every round
     * without finalizing or taking over the active chain; only [onTurn] and [onSessionBound], which
     * know the real chain id, finalize the previous chain and merge the provisional one into it. A
     * detached turn merges its chain without finalizing or taking over the live active chain.
     */
    private fun chainForSessionLocked(sessionId: String, atWallMs: Long): SessionTranscript {
        sessionChains[sessionId]?.let { bound ->
            return store.getChain(bound) ?: SessionTranscript(chainId = bound, startedWallMs = atWallMs)
        }
        if (sessionId in detachedChains) {
            return store.getChain(sessionId) ?: SessionTranscript(chainId = sessionId, startedWallMs = atWallMs)
        }
        val active = store.getChain(activeChainId)
        if (active != null && sessionId in active.sessionIds) return active
        store.chainBySession(sessionId)?.let { existing ->
            if (isProvisional(existing, sessionId) || existing.chainId in detachedChains) return existing
            if (activeChainId.isNotEmpty() && activeChainId != existing.chainId) {
                finalizeChainLocked(activeChainId, atWallMs)
            }
            activeChainId = existing.chainId
            return existing
        }
        return SessionTranscript(chainId = sessionId, startedWallMs = atWallMs)
    }

    /**
     * True for a provisional chain: a stored chain keyed by the session id itself that has no turn
     * yet (its rounds wait in the pending buffer). A real chain gets its first turn in [onTurn],
     * which also binds the session to the chain.
     */
    private fun isProvisional(chain: SessionTranscript, sessionId: String): Boolean =
        chain.chainId == sessionId && chain.turns.isEmpty()

    private fun resolveChainIdForSessionLocked(sessionKey: String): String? {
        val active = store.getChain(activeChainId)
        if (active != null && (sessionKey.isEmpty() || sessionKey in active.sessionIds)) return active.chainId
        if (sessionKey.isNotEmpty()) store.chainBySession(sessionKey)?.let { return it.chainId }
        return activeChainId.takeIf { it.isNotEmpty() }
    }

    private fun finalizeChainLocked(chainId: String, atWallMs: Long) {
        val chain = store.getChain(chainId) ?: return
        if (chain.finalized) return
        val ended = if (chain.endedWallMs > 0L) chain.endedWallMs else atWallMs
        store.publish(chain.copy(finalized = true, endedWallMs = ended))
    }

    private fun mergeChains(target: SessionTranscript, other: SessionTranscript): SessionTranscript = target.copy(
        sessionIds = (target.sessionIds + other.sessionIds).distinct().takeLast(SessionTranscriptLimits.MAX_SESSIONS),
        startedWallMs = minStart(target.startedWallMs, other.startedWallMs),
        endedWallMs = maxOf(target.endedWallMs, other.endedWallMs),
        origin = target.origin ?: other.origin,
        transport = TranscriptTransport(
            route = target.transport.route ?: other.transport.route,
            model = target.transport.model ?: other.transport.model,
            upstream = target.transport.upstream ?: other.transport.upstream,
        ),
        compactions = (target.compactions + other.compactions).sortedBy { it.atMs }
            .takeLast(SessionTranscriptLimits.MAX_COMPACTIONS),
        turns = target.turns + other.turns,
    )

    private fun appendSessionId(ids: List<String>, sessionId: String): List<String> {
        val clean = sessionId.trim()
        if (clean.isEmpty() || clean in ids) return ids
        return (ids + clean).takeLast(SessionTranscriptLimits.MAX_SESSIONS)
    }

    private fun transportAfter(current: TranscriptTransport, rounds: List<LlmRoundCapture>): TranscriptTransport {
        var transport = current
        rounds.forEach { capture ->
            capture.route?.let { route ->
                transport = transport.copy(
                    route = SessionTranscriptSanitizer.sanitizeText(route.connectionId, SessionTranscriptLimits.MAX_ID_CHARS).text,
                    model = SessionTranscriptSanitizer.sanitizeText(route.model, SessionTranscriptLimits.MAX_ID_CHARS).text,
                )
            }
            capture.upstream?.let { upstream ->
                transport = transport.copy(
                    upstream = SessionTranscriptSanitizer.sanitizeText(upstream, SessionTranscriptLimits.MAX_ID_CHARS).text,
                )
            }
        }
        return transport
    }

    private fun <T> rememberPending(
        map: LinkedHashMap<String, MutableList<T>>,
        sessionId: String,
        item: T,
        maxEntries: Int,
    ) {
        evictPendingSessions(map, sessionId)
        val entries = map.getOrPut(sessionId) { ArrayList() }
        entries += item
        if (entries.size > maxEntries) entries.removeAt(0)
    }

    private fun <T> evictPendingSessions(map: LinkedHashMap<String, MutableList<T>>, sessionId: String) {
        while (map.size >= MAX_PENDING_SESSIONS && sessionId !in map) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
    }

    // --- Turn building ---

    private fun buildTurn(input: TurnInput, output: TurnOutput, pending: PendingForTurn, now: Long): TranscriptTurn {
        val trace = output.trace
        val merged = mergeTools(output, pending.tools)
        val linkContent = PhoneContentPolicy.turnTouchedLinkContent(input, output) || merged.any(::isLinkContentToolRecord)
        val tools = if (linkContent) merged.map(::withoutCardText) else merged
        val inputBlock = redactIfLinkContent(buildInput(input, pending.userLine, pending.userLineRedacted), linkContent)
        val llmOutput = redactIfLinkContent(buildLlmOutput(output, pending.rounds), linkContent)
        val errors = buildErrors(output, pending.rounds, pending.errors, now)
        val safety = trace.safetyDecisions.map(::toSafetyDecision).takeLast(SessionTranscriptLimits.MAX_SAFETY_DECISIONS)
        val bodyRedacted = llmOutput.redacted || tools.any { it.redacted } || errors.any { it.redacted }
        val redacted = inputBlock.redacted || bodyRedacted
        return TranscriptTurn(
            turnId = output.turnId?.toString() ?: "detached-$now",
            origin = output.origin,
            startedWallMs = turnStartWallMs(output, now),
            endedWallMs = now,
            outcome = output.outcome.name.lowercase(Locale.ROOT),
            failure = output.failure,
            input = inputBlock,
            llmOutput = llmOutput,
            tts = TranscriptTts(),
            rounds = buildRounds(pending.rounds, trace),
            tools = tools,
            stageEvents = trace.stageEvents.mapNotNull(::toStageEvent).takeLast(SessionTranscriptLimits.MAX_STAGE_EVENTS),
            safetyDecisions = safety,
            errors = errors,
            durations = buildDurations(trace, tools),
            redacted = redacted,
        )
    }

    private fun buildInput(input: TurnInput, userLine: String, userLineRedacted: Boolean): TranscriptInput {
        val rawText = input.driverSource().ifBlank { userLine }
        val text = SessionTranscriptSanitizer.sanitizeText(rawText)
        val source = SessionTranscriptSanitizer.sanitizeText(input.origin.name.lowercase(Locale.ROOT), SessionTranscriptLimits.MAX_ID_CHARS)
        val fallbackRedacted = rawText == userLine && userLineRedacted && rawText.isNotBlank()
        return TranscriptInput(
            text = text.text,
            source = source.text,
            kind = inputKind(input),
            redacted = text.redacted || fallbackRedacted,
        )
    }

    private fun buildLlmOutput(output: TurnOutput, rounds: List<LlmRoundCapture>): TranscriptLlmOutput {
        val rawText = output.finalReply ?: rounds.lastOrNull { it.text.isNotBlank() }?.text.orEmpty()
        val text = SessionTranscriptSanitizer.sanitizeText(rawText)
        val unspoken = output.trace.unspokenTexts.map { SessionTranscriptSanitizer.sanitizeText(it.text) }
            .filter { it.text.isNotBlank() }.takeLast(SessionTranscriptLimits.MAX_LINES)
        val reasoning = rounds.flatMap { round -> round.reasoning }.map { SessionTranscriptSanitizer.sanitizeText(it) }
            .filter { it.text.isNotBlank() }.takeLast(SessionTranscriptLimits.MAX_LINES)
        val linesRedacted = unspoken.any { it.redacted } || reasoning.any { it.redacted }
        // Reasoning text was already masked by the LLM decorator; its flag carries that first pass.
        val redacted = text.redacted || linesRedacted || rounds.any { it.reasoningRedacted }
        return TranscriptLlmOutput(
            text = text.text,
            unspoken = unspoken.map { it.text },
            reasoning = reasoning.map { it.text },
            redacted = redacted,
        )
    }

    /**
     * Merges captured rounds and the turn trace by one-based round index over
     * `max(captures, trace rounds)`: a round that never produced a capture (for example the hard
     * deadline cancelled it) is still recorded from [TurnTrace] with its failure and timings.
     */
    private fun buildRounds(rounds: List<LlmRoundCapture>, trace: TurnTrace): List<TranscriptRound> {
        val traceRounds = trace.rounds.associateBy { it.index }
        val total = maxOf(rounds.size, trace.rounds.maxOfOrNull { it.index } ?: 0)
        if (total == 0) return emptyList()
        val merged = ArrayList<TranscriptRound>(total)
        for (index in 1..total) {
            val capture = rounds.getOrNull(index - 1)
            val traceRound = traceRounds[index]
            when {
                capture != null -> merged += captureRound(index, capture, traceRound)
                traceRound != null -> merged += toTranscriptRound(traceRound)
            }
        }
        return merged.takeLast(SessionTranscriptLimits.MAX_ROUNDS)
    }

    private fun captureRound(index: Int, capture: LlmRoundCapture, traceRound: RoundTrace?): TranscriptRound = TranscriptRound(
        index = index,
        ttftMs = capture.ttftMs ?: traceRound?.ttftMs,
        durationMs = capture.durationMs.coerceAtLeast(0L),
        promptTokens = capture.promptTokens,
        completionTokens = capture.completionTokens,
        cachedTokens = capture.cachedTokens,
        metadataBytes = capture.metadataBytes,
        finishReason = (capture.finishReason ?: traceRound?.finishReason)?.let(::sanitizeId),
        failure = capture.failure ?: traceRound?.failure,
        httpBody = (capture.httpBody ?: traceRound?.httpBody)?.let { sanitizeText(it).text },
    )

    private fun toTranscriptRound(round: RoundTrace): TranscriptRound = TranscriptRound(
        index = round.index,
        ttftMs = round.ttftMs,
        durationMs = round.durationMs.coerceAtLeast(0L),
        promptTokens = round.promptTokens,
        completionTokens = round.completionTokens,
        cachedTokens = round.cachedTokens,
        metadataBytes = round.metadataBytes,
        finishReason = round.finishReason?.let(::sanitizeId),
        failure = round.failure,
        httpBody = round.httpBody?.let { sanitizeText(it).text },
    )

    private fun mergeTools(output: TurnOutput, pending: List<TranscriptTool>): List<TranscriptTool> {
        val merged = LinkedHashMap<String, TranscriptTool>()
        pending.forEachIndexed { index, tool -> merged[tool.callId.ifEmpty { "pending-$index" }] = tool }
        output.toolOutcomes.forEach { outcome ->
            merged[outcome.callId.ifEmpty { "outcome-${merged.size}" }] = toTranscriptTool(outcome)
        }
        if (merged.isEmpty()) {
            output.trace.toolCalls.forEachIndexed { index, call -> merged["trace-$index"] = toTraceTool(call) }
        }
        return merged.values.toList().takeLast(SessionTranscriptLimits.MAX_TOOLS)
    }

    private fun toTranscriptTool(outcome: TurnToolOutcome): TranscriptTool {
        val name = SessionTranscriptSanitizer.sanitizeText(outcome.name, SessionTranscriptLimits.MAX_ID_CHARS)
        val callId = SessionTranscriptSanitizer.sanitizeText(outcome.callId, SessionTranscriptLimits.MAX_ID_CHARS)
        val linkContent = outcome.contentOrigin.isPhoneContent ||
            PhoneContentPolicy.toolContentOrigin(outcome.name, outcome.argumentsJson, outcome.resultJson).isPhoneContent
        val args = transcriptArguments(outcome.name, outcome.argumentsJson, linkContent)
        val status = SessionTranscriptSanitizer.sanitizeText(outcome.status, SessionTranscriptLimits.MAX_ID_CHARS)
        val result = transcriptResult(outcome.resultJson, linkContent)
        val idRedacted = callId.redacted || name.redacted
        val contentRedacted = args.redacted || result.redacted || status.redacted
        return TranscriptTool(
            callId = callId.text,
            name = name.text,
            argumentsJson = args.text,
            status = status.text,
            ok = outcome.ok,
            endsTurn = outcome.endsTurn,
            resultJson = result.text,
            durationMs = outcome.durationMs.coerceAtLeast(0L),
            errorKind = if (outcome.ok) null else status.text.takeIf { it.isNotBlank() },
            redacted = contentRedacted || idRedacted,
        )
    }

    /** Fallback for a turn without `toolOutcomes`: [TurnTrace] already redacted the arguments. */
    private fun toTraceTool(call: ToolCallTrace): TranscriptTool {
        val name = SessionTranscriptSanitizer.sanitizeText(call.name, SessionTranscriptLimits.MAX_ID_CHARS)
        val status = SessionTranscriptSanitizer.sanitizeText(call.status, SessionTranscriptLimits.MAX_ID_CHARS)
        val linkContent = PhoneContentPolicy.toolContentOrigin(call.name, call.args, null).isPhoneContent
        val args = transcriptArguments(call.name, call.args, linkContent)
        val redactedArgs = call.name.lowercase(Locale.ROOT) in SessionTranscriptSanitizer.REDACTED_ARG_TOOLS || linkContent
        val redactedText = args.redacted || name.redacted || status.redacted
        return TranscriptTool(
            name = name.text,
            argumentsJson = args.text,
            status = status.text,
            ok = call.ok,
            resultJson = "",
            durationMs = call.durationMs.coerceAtLeast(0L),
            errorKind = if (call.ok) null else status.text.takeIf { it.isNotBlank() },
            redacted = redactedText || redactedArgs,
        )
    }

    /**
     * Error rows of the turn: pending tool/caller errors, one `llm` row per failed round (merged
     * by round index over captures and [TurnTrace] rounds, so a round cancelled before its capture
     * still contributes its failure), and the turn failure.
     */
    private fun buildErrors(
        output: TurnOutput,
        rounds: List<LlmRoundCapture>,
        pending: List<TranscriptError>,
        now: Long,
    ): List<TranscriptError> {
        val errors = ArrayList<TranscriptError>(pending)
        val traceRounds = output.trace.rounds.associateBy { it.index }
        val total = maxOf(rounds.size, output.trace.rounds.maxOfOrNull { it.index } ?: 0)
        for (index in 1..total) {
            val capture = rounds.getOrNull(index - 1)
            val traceRound = traceRounds[index]
            val failure = capture?.failure ?: traceRound?.failure ?: continue
            val sanitized = SessionTranscriptSanitizer.sanitizeText(capture?.errorMessage ?: failure.key)
            errors += TranscriptError(
                atMs = capture?.atWallMs?.takeIf { it > 0L } ?: now,
                kind = ERROR_KIND_LLM,
                message = sanitized.text,
                failure = failure,
                errorKind = capture?.errorKind?.let(::sanitizeId),
                redacted = sanitized.redacted || (capture?.errorMessageRedacted ?: false),
            )
        }
        output.failure?.let { failure ->
            errors += TranscriptError(atMs = now, kind = ERROR_KIND_TURN, message = failure.key, failure = failure)
        }
        return errors.takeLast(SessionTranscriptLimits.MAX_ERRORS)
    }

    private fun buildDurations(trace: TurnTrace, tools: List<TranscriptTool>): TranscriptDurations = TranscriptDurations(
        inputToFirstTextMs = trace.firstTextDeltaLatencyMs,
        firstAudioMs = firstAudioDelta(trace),
        toolMs = tools.sumOf { it.durationMs },
        totalMs = trace.totalMs,
        firstAudioLatencyMs = trace.firstAudioLatencyMs,
    )

    private fun firstAudioDelta(trace: TurnTrace): Long? {
        val firstText = trace.firstTextDeltaLatencyMs ?: return null
        val firstAudio = trace.firstAudioLatencyMs ?: return null
        return (firstAudio - firstText).coerceAtLeast(0L)
    }

    private fun toSafetyDecision(decision: SafetyDecisionTrace): TranscriptSafetyDecision = TranscriptSafetyDecision(
        kind = sanitizeId(decision.kind.wire),
        subject = sanitizeText(decision.subject).text,
        decision = sanitizeText(decision.decision).text,
    )

    private fun toStageEvent(event: StageTraceEvent): TranscriptStageEvent? = when (event) {
        is StageTraceEvent.MessageEnqueued -> TranscriptStageEvent(
            type = TranscriptStageEventType.MESSAGE_ENQUEUED,
            atMs = event.atMs,
        )
        is StageTraceEvent.MessageAudioStarted -> TranscriptStageEvent(
            type = TranscriptStageEventType.MESSAGE_AUDIO_STARTED,
            atMs = event.atMs,
            enqueueToAudioMs = event.enqueueToAudioMs,
        )
        is StageTraceEvent.MessageAudioEnded -> TranscriptStageEvent(
            type = TranscriptStageEventType.MESSAGE_AUDIO_ENDED,
            atMs = event.atMs,
        )
        is StageTraceEvent.CardShown -> TranscriptStageEvent(
            type = TranscriptStageEventType.CARD_SHOWN,
            atMs = event.atMs,
            cardId = sanitizeId(event.cardId),
            kind = sanitizeId(event.kind.wire),
        )
        is StageTraceEvent.CardHidden -> TranscriptStageEvent(
            type = TranscriptStageEventType.CARD_HIDDEN,
            atMs = event.atMs,
            cardId = sanitizeId(event.cardId),
            kind = sanitizeId(event.reason),
        )
    }

    private fun appendReplyLine(text: String, spoken: Boolean) {
        val sanitized = SessionTranscriptSanitizer.sanitizeText(text)
        if (sanitized.text.isBlank()) return
        synchronized(lock) {
            val chain = store.getChain(activeChainId) ?: return
            appendReplyLineLocked(chain, sanitized, spoken)
        }
    }

    /**
     * Appends [sanitized] to the latest turn's TTS lines (audio or displayed) of [chain]. A line
     * spoken for a turn that touched link content (a read-out) is stored as the content-free
     * [PhoneContentPolicy.OMITTED] marker instead (Section 4.10, item 18).
     */
    private fun appendReplyLineLocked(chain: SessionTranscript, sanitized: SanitizedText, spoken: Boolean) {
        val index = chain.turns.lastIndex
        if (index < 0) return
        val turn = chain.turns[index]
        val line = if (isLinkContentTurn(turn)) SanitizedText(PhoneContentPolicy.OMITTED, redacted = true) else sanitized
        val tts = if (spoken) {
            turn.tts.copy(
                spoken = (turn.tts.spoken + line.text).takeLast(SessionTranscriptLimits.MAX_LINES),
                redacted = turn.tts.redacted || line.redacted,
            )
        } else {
            turn.tts.copy(
                displayed = (turn.tts.displayed + line.text).takeLast(SessionTranscriptLimits.MAX_LINES),
                redacted = turn.tts.redacted || line.redacted,
            )
        }
        val updatedTurn = turn.copy(tts = tts, redacted = turn.redacted || line.redacted)
        val turns = chain.turns.toMutableList().also { it[index] = updatedTurn }
        store.publish(chain.copy(turns = turns))
    }

    /** Tool arguments for the transcript: a link-content call stores only the marker with its length. */
    private fun transcriptArguments(name: String, argumentsJson: String, linkContent: Boolean): SanitizedText =
        if (linkContent) {
            SanitizedText(PhoneContentPolicy.omittedWithLength(argumentsJson), redacted = true)
        } else {
            SessionTranscriptSanitizer.redactArguments(name, argumentsJson)
        }

    /** Tool result for the transcript: a link-content call stores only the marker with its length. */
    private fun transcriptResult(resultJson: String, linkContent: Boolean): SanitizedText =
        if (linkContent) {
            SanitizedText(PhoneContentPolicy.omittedWithLength(resultJson), redacted = true)
        } else {
            SessionTranscriptSanitizer.sanitizeText(resultJson)
        }

    /** True when a stored tool record was a link-content call (its arguments or result hold the marker). */
    private fun isLinkContentToolRecord(tool: TranscriptTool): Boolean =
        tool.argumentsJson.startsWith(PhoneContentPolicy.OMITTED) || tool.resultJson.startsWith(PhoneContentPolicy.OMITTED)

    /** [tool] of a link-content turn: a card's own text may quote phone data, so only the marker is stored. */
    private fun withoutCardText(tool: TranscriptTool): TranscriptTool =
        if (!PhoneContentPolicy.isCardTool(tool.name) || isLinkContentToolRecord(tool)) {
            tool
        } else {
            tool.copy(
                argumentsJson = PhoneContentPolicy.omittedWithLength(tool.argumentsJson),
                resultJson = PhoneContentPolicy.omittedWithLength(tool.resultJson),
                redacted = true,
            )
        }

    /** True when the turn touched link content and its text fields were replaced by the marker. */
    private fun isLinkContentTurn(turn: TranscriptTurn): Boolean =
        turn.input.text == PhoneContentPolicy.OMITTED || turn.tools.any(::isLinkContentToolRecord)

    /** For a link-content turn the input text is stored as the content-free marker (Section 4.10, item 18). */
    private fun redactIfLinkContent(block: TranscriptInput, linkContent: Boolean): TranscriptInput =
        if (linkContent) block.copy(text = PhoneContentPolicy.OMITTED, redacted = true) else block

    /** For a link-content turn the reply, unspoken texts and reasoning are stored as the marker. */
    private fun redactIfLinkContent(block: TranscriptLlmOutput, linkContent: Boolean): TranscriptLlmOutput =
        if (linkContent) {
            block.copy(
                text = PhoneContentPolicy.OMITTED,
                unspoken = block.unspoken.map { PhoneContentPolicy.OMITTED },
                reasoning = block.reasoning.map { PhoneContentPolicy.OMITTED },
                redacted = true,
            )
        } else {
            block
        }

    /** Index of the turn with [turnId]; the newest turn when detached (null), -1 when unknown. */
    private fun turnIndexFor(chain: SessionTranscript, turnId: Long?): Int {
        if (chain.turns.isEmpty()) return -1
        if (turnId == null) return chain.turns.lastIndex
        return chain.turns.indexOfLast { it.turnId == turnId.toString() }
    }

    private fun turnStartWallMs(output: TurnOutput, now: Long): Long {
        val total = output.trace.totalMs ?: 0L
        return (now - total).coerceAtLeast(0L)
    }

    private fun inputKind(input: TurnInput): String = when (input) {
        is TurnInput.Utterance -> KIND_UTTERANCE
        is TurnInput.Pick -> KIND_PICK
        is TurnInput.Button -> KIND_BUTTON
        is TurnInput.Action -> KIND_ACTION
        is TurnInput.Automation -> KIND_AUTOMATION
        is TurnInput.SystemTrigger -> KIND_SYSTEM_TRIGGER
    }

    private fun sanitizeText(text: String): SanitizedText = SessionTranscriptSanitizer.sanitizeText(text)

    private fun sanitizeId(text: String): String =
        SessionTranscriptSanitizer.sanitizeText(text, SessionTranscriptLimits.MAX_ID_CHARS).text

    private fun minStart(first: Long, second: Long): Long = when {
        first == 0L -> second
        second == 0L -> first
        else -> minOf(first, second)
    }

    private fun guarded(block: () -> Unit) {
        runCatching(block).onFailure { error -> Log.w(TAG, "transcript recording failed: ${error.javaClass.simpleName}") }
    }

    /** Pending per-session entries consumed by the next [onTurn] of that session. */
    private data class PendingForTurn(
        val rounds: List<LlmRoundCapture> = emptyList(),
        val tools: List<TranscriptTool> = emptyList(),
        val errors: List<TranscriptError> = emptyList(),
        val userLine: String = "",
        val userLineRedacted: Boolean = false,
    )

    private companion object {
        const val TAG = "SessionTranscript"
        const val MAX_PENDING_SESSIONS = 8
        const val MAX_BOUND_SESSIONS = 64
        const val MAX_DETACHED_CHAINS = 64
        const val ERROR_KIND_LLM = "llm"
        const val ERROR_KIND_TOOL = "tool"
        const val ERROR_KIND_TURN = "turn"
        const val KIND_UTTERANCE = "utterance"
        const val KIND_PICK = "pick"
        const val KIND_BUTTON = "button"
        const val KIND_ACTION = "action"
        const val KIND_AUTOMATION = "automation"
        const val KIND_SYSTEM_TRIGGER = "system_trigger"
    }
}
