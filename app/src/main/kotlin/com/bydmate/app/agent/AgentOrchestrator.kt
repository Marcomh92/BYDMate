package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.AgentPersonaPrompt
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import com.bydmate.app.voice.VoiceText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Agent loop: user text -> LLM (with tool schemas) -> execute tool calls ->
 * feed results back -> final text answer. Holds one conversation per session so
 * follow-ups ("а закрой их") keep context: the session ends when a re-trigger comes later than
 * the configured resume window (judged at trigger time) or when it outgrows its budget, and it is
 * renewed — never trimmed — because history is append-only and the provider's prefix cache only
 * pays off while every previously sent message stays byte-identical. Single-flight via Mutex —
 * concurrent PTT + chat asks serialize, history stays consistent.
 */
@Singleton
@Suppress("TooManyFunctions", "LargeClass") // one cohesive turn loop plus its prompt/history helpers
class AgentOrchestrator @Inject @Suppress("LongParameterList") constructor(
    private val backend: AgentBackend,
    private val tools: AgentTools,
    private val settingsRepository: SettingsRepository,
    private val isMoving: () -> Boolean = { false },
    private val identity: () -> AgentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
    private val memoryBlock: () -> String = { "" },
    private val dayMemory: DayMemory = DayMemory(prefs = null),
    @param:Named("carPassport") private val carPassport: () -> String? = { null },
    @param:Named("liveVehicleTag") private val liveVehicleTag: () -> String? = { null },
    @param:Named("carPassportDetached") private val carPassportDetached: () -> String? = {
        CarPassportBuilder.stripPersonalLists(carPassport().orEmpty()).takeIf { it.isNotEmpty() }
    },
) {
    // Method injection keeps every existing constructor call intact. Null until Hilt injects it;
    // the car then counts as not a hybrid and gets the EV prompt.
    private var vehicleKindMonitor: VehicleKindMonitor? = null

    /** Called by Hilt after construction; call manually in unit tests of the hybrid prompt. */
    @Inject
    internal fun injectVehicleKind(monitor: VehicleKindMonitor) {
        vehicleKindMonitor = monitor
    }

    // Method injection again: keeps every existing constructor call intact. Null until Hilt injects
    // it; present_options then still works but the bridge note is simply never prepended.
    private var choiceSelections: ChoiceSelectionBridge? = null

    /** Called by Hilt after construction; call manually in unit tests of the choice follow-up. */
    @Inject
    internal fun injectChoiceSelections(bridge: ChoiceSelectionBridge) {
        choiceSelections = bridge
    }

    // Method injection again: keeps every existing constructor call intact. Null until Hilt injects
    // it; the loop still runs, it just reports no turn origin to the card emission gate.
    private var turnGate: AgentTurnGate? = null

    /** Called by Hilt after construction; call manually in unit tests of turn-origin card gating. */
    @Inject
    internal fun injectTurnGate(gate: AgentTurnGate) {
        turnGate = gate
    }

    // Method injection again: keeps every existing constructor call intact. Null until Hilt injects
    // it; without a coordinator no pending surface pins the session and TTL/renewal behave as before.
    private var surfaceLease: SessionSurfaceLease? = null

    /** Called by Hilt after construction; call manually in unit tests of the pending-surface pin. */
    @Inject
    internal fun injectSurfaceLease(lease: SessionSurfaceLease) {
        surfaceLease = lease
    }

    /** Test seam — deterministic clock for the session TTL, the pick TTL and the user-message
     *  time tag. Wall-clock epoch millis, matching what the prompt shows the model. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Test seam — one line per traced step of the turn. Production writes to logcat under
     *  [TAG], which the log recorder captures, so a "the agent lied" report is diagnosable
     *  from the user's own log. */
    internal var trace: (String) -> Unit = { Log.i(TAG, it) }

    private val mutex = Mutex()
    private val history = mutableListOf<AgentMessage>()
    private val pendingNotes = ArrayDeque<String>()
    private var lastAnswerAt = 0L
    private var sessionStartedAtMs = 0L
    private var sessionDateStr: String? = null
    private var sessionDayMemoryBlock: String? = null
    private var forgotAllInTurn = false

    /** The two system messages as they were at session start. Frozen for the life of the session:
     *  rebuilding them per turn would rewrite message [1] and invalidate the provider's prefix
     *  cache from its very start (A12). */
    private var frozenSystem: List<AgentMessage>? = null

    /** A short digest of the abandoned session, prepended to the next user line after a renewal.
     *  Null when the session started clean. */
    private var pendingHandover: String? = null

    /** Tool schemas frozen at session start. A key-gated pack must appear or disappear at the next
     *  session boundary, not mid-conversation, so the provider prefix cache stays stable. */
    private var frozenToolSchemasJson: String? = null

    /** Set from the settings thread when a schema-affecting setting changes (`brave_api_key`,
     *  `place_details_enabled`); consumed under [mutex] at the next live turn to drop only
     *  [frozenSystem]/[frozenToolSchemasJson]. Atomic so a write arriving during a turn is never
     *  lost by a check-then-clear race. */
    private val frozenCacheStale = AtomicBoolean(false)

    /** The instant the current utterance was triggered. [ask] judges the inactivity window at this
     *  moment, not at send time (A11). Zero = nobody recorded one; the clock at entry is used. */
    private val triggerAtMs = AtomicLong(0L)

    init {
        // Safe on non-relaxed mockk<AgentTools>() in unit tests that do not stub this property.
        runCatching {
            tools.onForgetAllHistory = { forgotAllInTurn = true }
        }
        // A Brave key or place_details toggle edit changes the frozen tool schema variant
        // (keyed web_search, place_details availability, brave_place_search description); the
        // next turn rebuilds the frozen cache. Registration is process-lifetime (this is a
        // singleton against the singleton repository). Safe on non-relaxed
        // mockk<SettingsRepository>(): the call throws there and no invalidation hook is
        // attached; a real wiring failure leaves a log line.
        runCatching {
            settingsRepository.addBraveKeyChangeListener { frozenCacheStale.set(true) }
        }.onFailure {
            Log.w(TAG, "brave key change listener not registered: ${it.javaClass.simpleName}")
        }
    }

    /** Warms the model host on push-to-talk, before the utterance is even recognized. */
    suspend fun prewarm() {
        if (settingsRepository.isAgentEnabled()) backend.prewarm()
    }

    /** Records when the driver started this utterance. The inactivity window is evaluated at this
     *  instant, not when the transcript finally reaches the model: a slow recognizer must not end a
     *  conversation that was still alive at the trigger (A11).
     *  A no-arg overload rather than a default argument on purpose: Kotlin compiles a defaulted call
     *  to the static `markTriggered$default` bridge, which MockK cannot intercept, so a mocked
     *  orchestrator in the VoiceController suites would execute this body against an uninitialised
     *  instance. Keeping the virtual no-arg call is what makes the seam mockable. */
    internal fun markTriggered() {
        markTriggered(nowMs())
    }

    /** [markTriggered] with the caller's clock, for tests and for callers that captured the instant
     *  earlier in the utterance. */
    internal fun markTriggered(atMs: Long) {
        triggerAtMs.set(atMs)
    }

    /** Forgets the recorded instant when the microphone session ends without an [ask] turn: a
     *  trigger belongs to one utterance and must never judge a later turn from another entry
     *  point (see [consumeTriggerAt]). */
    internal fun clearTrigger() {
        triggerAtMs.set(0L)
    }

    private fun consumeTriggerAt(): Long {
        val at = triggerAtMs.getAndSet(0L)
        return if (at > 0L) at else nowMs()
    }

    /** [onFiller] gets the filler phrase (see runLoopTraced), spoken over TTS and shown as a
     *  confirmation message. [onMessage] gets ephemeral [AssistantMessage] snapshots of each
     *  output message of the turn (filler confirmation, tool-round text, final answer) for display
     *  and message boundaries; they are never added to the session history or the returned result
     *  (ADR-011). Both sit before [onSentence] so a trailing lambda keeps meaning the streamed
     *  answer sentences. */
    suspend fun ask(
        userText: String,
        onFiller: ((String) -> Unit)? = null,
        onMessage: ((AssistantMessage) -> Unit)? = null,
        onSentence: ((String) -> Unit)? = null,
    ): AgentResult {
        mutex.withLock {
            // Consumed here, before every early return: the instant belongs to exactly one
            // utterance, and a turn that bails must not leave it for an unrelated later one.
            val triggeredAtMs = consumeTriggerAt()
            notReady()?.let {
                // Close the follow-up window: a disabled/unconfigured agent must not swallow NLU traffic.
                lastAnswerAt = 0L
                return it
            }
            val text = userText.trim()
            // Blank transcript: nothing to ask — degrade like a disabled agent.
            if (text.isEmpty()) return AgentResult.Disabled

            val turn = prepareLiveTurn(text, triggeredAtMs)
            try {
                val result = runLoop(
                    history, sessionSystemMessages(), sessionToolSchemas(),
                    allowAutomationTools = true, onSentence, onFiller, onMessage,
                    onTerminal = { lastAnswerAt = nowMs() },
                )
                // A failed turn must not swallow the driver's pick: the list is already closed.
                if (result !is AgentResult.Answer) restorePick(turn)
                if (forgotAllInTurn) {
                    clearSessionState()
                    dayMemory.forgetAll()
                } else if (result is AgentResult.Answer) {
                    // Only finished exchanges are worth keeping: an error or a disabled agent is
                    // not something the driver referred to and must not come back tomorrow.
                    dayMemory.record(text, result.text, nowMs())
                }
                return result
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                rollbackLiveTurn(turn)
                throw ce
            }
        }
    }

    /** What one live turn appended, and everything a rollback has to restore. */
    private class LiveTurn(
        val snapshot: List<AgentMessage>,
        val notes: List<String>,
        val handover: String?,
        val bridge: ChoiceSelectionBridge?,
        val pick: ChoiceSelection?,
    )

    /**
     * Session housekeeping and the user line for one live turn: the inactivity check at trigger
     * time, the frozen prompt, the budget renewal, and the notes/pick/handover/time tags that ride
     * the driver's line. Split out of [ask] so the turn loop itself stays one screen.
     */
    private suspend fun prepareLiveTurn(text: String, triggeredAtMs: Long): LiveTurn {
        // A surface awaiting the driver (card, confirmation, choice, pending call) pins this
        // response turn too: clearStaleHistory keeps the session and the budget renewal is
        // deferred even when consuming the pick below releases the last lease in this turn.
        val leasePinned = surfaceLease?.isActive() == true
        clearStaleHistory(triggeredAtMs)
        invalidateFrozenCacheIfStale()
        ensureSessionFrozen()
        forgotAllInTurn = false
        // A pick made on the overlay (or by ordinal) rides the next user turn as a structured note.
        // Consumed exactly once: a stale pick is dropped by the bridge's own TTL. It is kept in the
        // turn record so a failed or cancelled turn can put it back — the list is already resolved
        // and hidden by then, so losing it means the driver cannot pick again.
        val bridge = choiceSelections
        val pick = bridge?.take()
        val notes = pendingNotes.toList()
        val notesPrefix = if (notes.isEmpty()) "" else {
            "[already done: ${notes.joinToString("; ")}]\n"
        }
        val movingSuffix = if (isMoving()) " $MOVING_TAG" else ""
        val liveSuffix = liveVehicleTag()?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
        val choiceNote = if (bridge != null && pick != null) bridge.note(pick) else ""
        val body = choiceNote + notesPrefix + withTimeTag(text) + movingSuffix + liveSuffix
        pendingNotes.clear()
        // The budget is measured on the composed line, not the bare transcript (M4/L2), plus a
        // reserve for the handover the renewal itself may produce. Renewal clears history; the
        // snapshot below is therefore the renewed prefix, never the abandoned session.
        renewSessionIfOverBudget(
            incomingBytes = utf8Size(body) + HANDOVER_RESERVE_BYTES,
            leasePinned = leasePinned,
        )
        // Captured after the renewal so a rollback restores the digest this turn was about to carry.
        val handover = pendingHandover
        val turn = LiveTurn(
            snapshot = history.toList(),
            notes = notes,
            handover = handover,
            bridge = bridge,
            pick = pick,
        )
        val handoverPrefix = handover?.also { pendingHandover = null }
            ?.let { "[carried over from the previous session: $it]\n" }
            .orEmpty()
        history += AgentMessage.User(handoverPrefix + body)
        return turn
    }

    /** Restores the exact pre-turn prefix: a cancelled turn must not leave an unpaired tool_calls
     *  Assistant (the next ask would be rejected by the provider). */
    private fun rollbackLiveTurn(turn: LiveTurn) {
        if (forgotAllInTurn) {
            clearSessionState()
            dayMemory.forgetAll()
            return
        }
        history.clear()
        history.addAll(turn.snapshot)
        pendingNotes.clear()
        pendingNotes.addAll(turn.notes)
        pendingHandover = turn.handover
        restorePick(turn)
        if (history.isEmpty() && pendingNotes.isEmpty() && pendingHandover == null) {
            resetSessionFreeze()
        }
    }

    /** Puts back a pick that was consumed but never acted on: the list is closed by then, so
     *  dropping it would leave the driver unable to choose again. */
    private fun restorePick(turn: LiveTurn) {
        if (turn.bridge != null && turn.pick != null) turn.bridge.put(turn.pick)
    }

    /** Fast-path (NLU) commands execute without ever going through [ask], so the agent's memory
     *  never learns about them — a follow-up like "а теперь закрой" would then miss the "открой
     *  окно" it refers to. Call this right after a successful fast-path dispatch to backfill
     *  history with a synthetic note and refresh the TTL so the note (and the follow-up) survive. */
    suspend fun noteAction(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        mutex.withLock {
            clearStaleHistory()
            ensureSessionFrozen()
            if (pendingNotes.size >= MAX_PENDING_NOTES) pendingNotes.removeFirst()
            pendingNotes.addLast(trimmed)
            lastAnswerAt = nowMs()
        }
    }

    /** True while the agent's LAST reply was a clarifying question ("Какое окно?")
     *  asked within the shorter of [FOLLOW_UP_WINDOW_MS] and the configured resume window: the
     *  driver's next utterance is the ANSWER and must go straight to [ask], not through NLU.
     *  Reading the same setting [ask] reads keeps the two windows from disagreeing — a phrase the
     *  router treats as an answer must still meet a session that [clearStaleHistory] left alive.
     *  Lookup and two-step call tools in [FOLLOW_UP_ALLOWED_TOOLS] (plus navigate_to with a
     *  charge_note warning) still allow follow-up or confirmation questions ("Построить маршрут
     *  на эту зарядку?", "Позвонить Маме?"), whereas action/state tools do not. */
    suspend fun expectsFollowUp(): Boolean = mutex.withLock {
        if (pendingNotes.isNotEmpty()) return false
        val windowMs = minOf(FOLLOW_UP_WINDOW_MS, settingsRepository.sessionResumeWindowSec() * 1_000L)
        if (nowMs() - lastAnswerAt > windowMs) return false
        val last = history.lastOrNull() as? AgentMessage.Assistant ?: return false
        if (last.content?.let(VoiceText::isQuestion) != true) return false
        val toolResults = mutableMapOf<String, String>()
        for (i in history.indices.reversed()) {
            when (val msg = history[i]) {
                is AgentMessage.User -> return@withLock true
                is AgentMessage.Tool -> toolResults[msg.toolCallId] = msg.content
                is AgentMessage.Assistant -> {
                    if (msg.toolCalls.any { !isFollowUpAllowedTool(it, toolResults[it.id]) }) {
                        return@withLock false
                    }
                }
                is AgentMessage.System -> {}
            }
        }
        true
    }

    private fun isFollowUpAllowedTool(call: AgentToolCall, resultJson: String?): Boolean {
        if (call.name in FOLLOW_UP_ALLOWED_TOOLS) return true
        if (call.name == "navigate_to" && resultJson != null) {
            return runCatching { JSONObject(resultJson).has("charge_note") }.getOrDefault(false)
        }
        return false
    }

    /** Automation-origin agent turn: single prompt, throwaway message list. Never touches the
     *  shared [history] or [lastAnswerAt] (no follow-up window, no context bleed into the live
     *  conversation), and refuses automation-management tools (see AgentTools.AUTOMATION_TOOLS).
     *  A live ask() in flight wins: tryLock instead of queueing, so a scheduled morning summary
     *  can never barge into the middle of a real dialog. */
    suspend fun askDetached(userText: String): AgentResult {
        if (!mutex.tryLock()) return AgentResult.Error("агент занят")
        try {
            notReady()?.let { return it }
            val text = userText.trim()
            if (text.isEmpty()) return AgentResult.Disabled
            forgotAllInTurn = false
            val messages = mutableListOf<AgentMessage>(AgentMessage.User(withTimeTag(text)))
            val result = runLoop(
                messages,
                systemMessages(includeMemory = false, includePersonalLists = false),
                tools.schemas(includeAutomationTools = false),
                allowAutomationTools = false, onSentence = null, onFiller = null, onMessage = null,
                onTerminal = {},
            )
            if (forgotAllInTurn) {
                clearSessionState()
                dayMemory.forgetAll()
            }
            return result
        } finally {
            forgotAllInTurn = false
            mutex.unlock()
        }
    }

    /** Disabled or Error when the agent may not run a turn at all; null when it may. */
    private suspend fun notReady(): AgentResult? = when {
        !settingsRepository.isAgentEnabled() && identity().language.offline -> AgentResult.Disabled
        !backend.isConfigured() -> AgentResult.Error(NOT_CONFIGURED_TEXT)
        else -> null
    }

    /** The driver's line plus the local clock time ([TIME_TAG_PREFIX]). The time rides on the
     *  user message, like [MOVING_TAG], because a per-minute value in the system messages would
     *  break the cached prefix on every turn. */
    private fun withTimeTag(text: String): String =
        "$text ($TIME_TAG_PREFIX " + SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(nowMs())) + ")"

    /**
     * Freezes the whole dynamic system block for the session: the date, the driver facts, the
     * persona and today's earlier exchanges. Rebuilding any of it per turn rewrites system message
     * [1] and breaks the provider's prefix cache from its start (A12). [SYSTEM_PROMPT] itself is
     * already byte-identical (see [systemMessages]).
     */
    private fun ensureSessionFrozen() {
        if (sessionStartedAtMs == 0L) {
            sessionStartedAtMs = nowMs()
        }
        if (sessionDateStr == null) {
            sessionDateStr = formatSessionDate(sessionStartedAtMs)
        }
        if (sessionDayMemoryBlock == null) {
            sessionDayMemoryBlock = dayMemory.promptBlock(sessionStartedAtMs, beforeMs = sessionStartedAtMs)
        }
    }

    /** The session's system messages, built once from the frozen state. */
    private fun sessionSystemMessages(): List<AgentMessage> =
        frozenSystem ?: systemMessages().also { frozenSystem = it }

    /** Tool schemas frozen for the life of the session; [resetSessionFreeze] clears them. */
    private suspend fun sessionToolSchemas(): JSONArray {
        val frozen = frozenToolSchemasJson
        if (frozen != null) return JSONArray(frozen)
        val fresh = tools.schemas()
        frozenToolSchemasJson = fresh.toString()
        return fresh
    }

    private fun resetSessionFreeze() {
        sessionStartedAtMs = 0L
        sessionDateStr = null
        sessionDayMemoryBlock = null
        frozenSystem = null
        frozenToolSchemasJson = null
        frozenCacheStale.set(false)
        pendingHandover = null
    }

    /**
     * Drops the frozen system/schema cache when a schema-affecting setting changed since the
     * session froze its schema variant (`brave_api_key`, `place_details_enabled`). History,
     * pending notes, the handover digest and the session anchors stay untouched: only the next
     * turn's system/schema rebuild changes.
     */
    private fun invalidateFrozenCacheIfStale() {
        if (!frozenCacheStale.getAndSet(false)) return
        frozenSystem = null
        frozenToolSchemasJson = null
    }

    private fun formatSessionDate(tsMs: Long): String =
        "Today, " + SimpleDateFormat("d MMMM yyyy, EEEE", Locale.ENGLISH).format(Date(tsMs)) + "."

    /**
     * Two system messages, and the split is the point: the first is [SYSTEM_PROMPT] and
     * nothing else, byte-identical on every turn of every day, so the provider can cache it
     * (the backend puts the cache breakpoint on exactly this message, where a breakpoint pays:
     * see LlmAgentBackend.cachesStaticPrefix). Everything that moves
     * — today's date, the persona, the driver facts — goes into the second one, after the
     * breakpoint. Per-turn state (clock time, driving or not) rides on the user message instead (see
     * [MOVING_TAG]). A detached turn (automation rule, not the driver) carries no memory —
     * neither the driver facts nor today's exchanges.
     */
    private fun systemMessages(
        includeMemory: Boolean = true,
        includePersonalLists: Boolean = true,
    ): List<AgentMessage> {
        val id = identity()
        val langBlock = if (id.language == VoiceLanguage.RU) "" else
            "\nLANGUAGE: the driver speaks ${id.language.promptName}. " +
                "Reply only in this language; this is more important than the instruction to reply in Russian."
        val passportText = if (includePersonalLists) {
            carPassport()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            carPassportDetached()?.trim()?.takeIf { it.isNotEmpty() }
        }
        val passportBlock = passportText?.let { "\n$it" }.orEmpty()
        val dateStr = if (includeMemory) sessionDateStr ?: formatSessionDate(nowMs()) else formatSessionDate(nowMs())
        val dayBlock = if (includeMemory) {
            sessionDayMemoryBlock ?: dayMemory.promptBlock(nowMs(), beforeMs = sessionStartedAtMs.takeIf { it > 0L })
        } else ""
        val automationBlock = if (!includeMemory && !includePersonalLists) {
            "\nAUTOMATION TURN: this turn runs from an automation rule, not a live driver. " +
                "Nobody is at the screen: cards, option lists, confirmations and calls are " +
                "unavailable and must not be offered or promised; use only the tools offered " +
                "in this turn and answer in one short phrase suitable to be spoken or logged."
        } else {
            ""
        }
        val dynamic = dateStr +
            passportBlock +
            AgentPersonaPrompt.block(id) +
            (if (includeMemory) memoryBlock() + dayBlock else "") +
            langBlock +
            automationBlock
        val baseStatic = if (vehicleKindMonitor?.kind?.value == VehicleKind.HYBRID) HYBRID_SYSTEM_PROMPT else SYSTEM_PROMPT
        val static = if (id.language == VoiceLanguage.RU) {
            baseStatic
        } else {
            baseStatic.replace("answer in Russian", "answer in ${id.language.promptName}")
        }
        return listOf(AgentMessage.System(static), AgentMessage.System(dynamic))
    }

    /** The LLM/tool loop shared by [ask] (live, persistent history) and [askDetached]
     *  (automation origin, throwaway messages). [onTerminal] fires exactly where the live
     *  path used to stamp lastAnswerAt. Caller must hold [mutex]. */
    @Suppress("LongParameterList") // the loop's inputs and callbacks, passed straight through
    private suspend fun runLoop(
        messages: MutableList<AgentMessage>,
        systemMessages: List<AgentMessage>,
        toolSchemas: JSONArray,
        allowAutomationTools: Boolean,
        onSentence: ((String) -> Unit)?,
        onFiller: ((String) -> Unit)?,
        onMessage: ((AssistantMessage) -> Unit)?,
        onTerminal: () -> Unit,
    ): AgentResult {
        val startedAt = nowMs()
        val rounds = intArrayOf(0)
        val tracer = AgentTrace({ nowMs() }, toolNames(toolSchemas), { line -> trace(line) })
        tracer.started(Trace.cause(), detached = !allowAutomationTools)
        var outcome = "cancelled"
        try {
            // A live ask has the driver present; askDetached is automation origin.
            turnGate?.beginTurn(userPresent = allowAutomationTools)
            val result = runLoopTraced(
                messages, systemMessages, toolSchemas, allowAutomationTools, onSentence, onFiller, onMessage,
                onTerminal, rounds, tracer,
            )
            outcome = when (result) {
                is AgentResult.Answer -> "answer"
                is AgentResult.Error -> "error: " + AgentTrace.clip(result.message)
                AgentResult.Disabled -> "disabled"
            }
            return result
        } finally {
            turnGate?.endTurn()
            tracer.turn(nowMs() - startedAt, rounds[0], outcome)
        }
    }

    /** The names offered to the model this turn (OpenAI tool schema: `function.name`), so the
     *  trace can tell a real tool call from a name the model invented. */
    private fun toolNames(schemas: JSONArray): Set<String> =
        (0 until schemas.length()).mapNotNullTo(mutableSetOf()) {
            schemas.optJSONObject(it)?.optJSONObject("function")?.optString("name")?.takeIf(String::isNotEmpty)
        }

    /** The answer as the driver gets it: trimmed, and marked with [TRUNCATED_MARK] when
     *  max_tokens cut it, so a reply that stops mid-sentence is visibly a cut and not a bug. */
    private fun finalAnswer(reply: AgentReply): String {
        val answer = reply.content?.trim().orEmpty()
        if (answer.isEmpty() || reply.finishReason != FINISH_LENGTH) return answer
        return if (answer.endsWith(TRUNCATED_MARK)) answer else answer + TRUNCATED_MARK
    }

    /** One round's streamed text plus its [onMessage] snapshots (see [AssistantMessage]). */
    private class RoundMessage(
        private val onMessage: ((AssistantMessage) -> Unit)?,
        private val nextId: () -> Int,
    ) {
        val text = StringBuilder()
        private var id = -1
        private var shown = ""
        private var completed = false

        /** Emits a snapshot of the text accumulated so far; streamed snapshots collapse duplicates
         *  and a message is completed at most once. [forceText] replaces the streamed text on the
         *  completing snapshot (e.g. the marked final answer from [finalAnswer]). */
        fun snapshot(kind: AssistantMessageKind, complete: Boolean, forceText: String? = null) {
            val cb = onMessage ?: return
            if (completed) return
            val full = (forceText ?: text.toString()).trim()
            if (full.isEmpty()) return
            if (!complete && full == shown) return
            if (id < 0) id = nextId()
            shown = full
            if (complete) completed = true
            cb(AssistantMessage(id, kind, full, complete))
        }
    }

    /** The loop itself; [rounds] carries the LLM round count out to the tracing wrapper. */
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    private suspend fun runLoopTraced(
        messages: MutableList<AgentMessage>,
        systemMessages: List<AgentMessage>,
        toolSchemas: JSONArray,
        allowAutomationTools: Boolean,
        onSentence: ((String) -> Unit)?,
        onFiller: ((String) -> Unit)?,
        onMessage: ((AssistantMessage) -> Unit)?,
        onTerminal: () -> Unit,
        rounds: IntArray,
        tracer: AgentTrace,
    ): AgentResult {
        val outcomes = mutableListOf<AgentToolOutcome>()
        val callCounts = mutableMapOf<String, Int>()
        var loopStrikes = 0
        // Zero-based message ids within this turn; shared by round messages, filler confirmations
        // and canned final answers so the presentation layer can index them in display order.
        var nextMessageId = 0
        // Emits a complete display/read message; a complete snapshot is the last one for its id.
        // A canned short-circuit answer keeps its legacy single-speak delivery path when nothing
        // was queued for speech this turn.
        fun emitMessage(kind: AssistantMessageKind, text: String) {
            val cb = onMessage ?: return
            val shown = text.trim()
            if (shown.isEmpty()) return
            cb(AssistantMessage(nextMessageId++, kind, shown, complete = true))
        }
        // True once a sentence — the model's own streamed text via onSentence, or the filler
        // below via onFiller — has been handed out this turn; gates the filler so it never
        // doubles up on live speech and never fires twice. Lives outside the round loop: it
        // spans the whole turn.
        var spoken = false
        val speak: ((String) -> Unit)? = onSentence?.let { cb -> { s: String -> spoken = true; cb(s) } }
        repeat(MAX_ITERATIONS) {
            // Fresh chunker per LLM round: both the final round and a tool round flush their
            // unterminated tail below, so a short preamble like "Секунду" is spoken and shown
            // instead of being dropped.
            val chunker = if (speak != null) SentenceChunker() else null
            val roundMessage = RoundMessage(onMessage) { nextMessageId++ }
            rounds[0]++
            tracer.roundStarted()
            val onDelta: ((String) -> Unit)? = if (speak != null || onMessage != null) {
                { d ->
                    tracer.delta()
                    roundMessage.text.append(d)
                    if (chunker != null) {
                        val sentences = chunker.feed(d)
                        sentences.forEach { speak?.invoke(it) }
                        if (sentences.isNotEmpty()) {
                            roundMessage.snapshot(AssistantMessageKind.INTERMEDIATE, complete = false)
                        }
                    } else {
                        roundMessage.snapshot(AssistantMessageKind.INTERMEDIATE, complete = false)
                    }
                }
            } else null
            val reply = backend
                .chat(systemMessages + messages, toolSchemas, onDelta)
                .getOrElse {
                    val message = (it as? LlmError)?.userMessage ?: NO_CONNECTION_TEXT
                    tracer.replyFailed(message)
                    return AgentResult.Error(message)
                }
            tracer.reply(reply)
            if (reply.toolCalls.isEmpty()) {
                val answer = finalAnswer(reply)
                if (answer.isEmpty()) return AgentResult.Error(EMPTY_REPLY_TEXT)
                if (speak != null) chunker?.flush()?.let(speak)
                roundMessage.snapshot(AssistantMessageKind.FINAL, complete = true, forceText = answer)
                messages += AgentMessage.Assistant(answer)
                onTerminal()
                return AgentResult.Answer(answer, outcomes.toList())
            }
            messages += AgentMessage.Assistant(reply.content, reply.toolCalls)
            // Flush the tool round's unterminated tail as part of its output message: a short
            // preamble ("Секунду") is spoken and shown, and marking it spoken suppresses the
            // persona filler below.
            if (speak != null) chunker?.flush()?.let(speak)
            roundMessage.snapshot(AssistantMessageKind.INTERMEDIATE, complete = true)
            // Filler: this round is about to run a slow tool (search, weather, chargers, trip/
            // charge stats, range, navigation) and nothing has been spoken yet this turn — speak
            // a short persona phrase now, ahead of the tool result. Speech only: its own callback
            // (never the answer text stream), never added to messages/history and never part of
            // the returned answer, but shown as its own CONFIRMATION output message.
            val slowCall = reply.toolCalls.firstOrNull { it.name in SLOW_TOOLS }
            if (onFiller != null && !spoken && slowCall != null) {
                val id = identity()
                val phrase = if (id.language == VoiceLanguage.RU) {
                    id.persona.fillerPhrase()
                } else {
                    VoiceOverlayText.filler(id.language, slowCall.name)
                }
                tracer.filler(phrase, slowCall.name)
                spoken = true
                onFiller(phrase)
                emitMessage(AssistantMessageKind.CONFIRMATION, phrase)
            }
            var allCleanOk = true
            var hitLoopGuard = false
            for ((i, call) in reply.toolCalls.withIndex()) {
                val key = call.name + "|" + call.arguments
                val seen = callCounts.getOrDefault(key, 0)
                if (seen >= MAX_IDENTICAL_CALLS) {
                    // Loop guard: the model re-requests an identical call; feed it a synthetic
                    // error instead of executing, and give up after MAX_LOOP_STRIKES rounds.
                    hitLoopGuard = true
                    loopStrikes++
                    tracer.tool(call, "loop-guard", 0L, "")
                    outcomes += AgentToolOutcome(call.name, false)
                    messages += AgentMessage.Tool(call.id, LOOP_ERROR)
                    if (loopStrikes >= MAX_LOOP_STRIKES) {
                        // The Assistant message just appended above carries every tool_call in
                        // this round; close out any calls after this one too, or the next ask()
                        // would replay an Assistant tool_call with no paired Tool message and
                        // the backend would reject it.
                        for (rest in reply.toolCalls.subList(i + 1, reply.toolCalls.size)) {
                            messages += AgentMessage.Tool(rest.id, LOOP_ERROR)
                        }
                        onTerminal()
                        return AgentResult.Error(LOOP_TEXT)
                    }
                } else {
                    callCounts[key] = seen + 1
                    val toolStart = nowMs()
                    val toolEvent = tracer.toolStarted(call)
                    val res = withContext(Trace.causedBy(toolEvent)) {
                        // Automation-origin tool calls are marked on this coroutine only, so a
                        // surface they try to show never takes a lease; a concurrent driver
                        // gesture outside this call is unaffected.
                        val lease = surfaceLease
                        if (!allowAutomationTools && lease != null) {
                            lease.asAutomationOrigin { tools.execute(call, allowAutomationTools) }
                        } else {
                            tools.execute(call, allowAutomationTools)
                        }
                    }
                    // ok = the tool JSON has no "error" key; unparseable output counts as ok
                    // (free-form success payloads like web_search results are not errors).
                    val ok = runCatching { !JSONObject(res).has("error") }.getOrDefault(true)
                    if (!isCleanOk(res)) allCleanOk = false
                    tracer.tool(call, if (ok) "ok" else "error", nowMs() - toolStart, res)
                    outcomes += AgentToolOutcome(call.name, ok)
                    // Append-only history: the complete result is stored byte-identical and never
                    // rewritten afterwards, so the stored prefix stays cache-friendly (A10).
                    messages += AgentMessage.Tool(call.id, res)
                    if (forgotAllInTurn) break
                }
            }
            if (forgotAllInTurn) {
                val done = VoiceOverlayText.forgotAllDone(identity().language)
                // If an earlier message of this turn was already spoken, the legacy single-speak
                // path in VoiceController is suppressed, so queue this canned FINAL as its own
                // spoken message ahead of its completing snapshot (keeps enqueue before endMessage).
                if (spoken) speak?.invoke(done)
                emitMessage(AssistantMessageKind.FINAL, done)
                tracer.shortCircuit(done, outcomes.size)
                return AgentResult.Answer(done, outcomes.toList())
            }
            if (canSkipSecondRound(rounds[0], spoken, reply, hitLoopGuard, allCleanOk)) {
                val id = identity()
                val done = if (id.language == VoiceLanguage.RU) {
                    id.persona.spokenPhrase("Готово", gender = id.gender)
                } else {
                    id.language.done
                }
                messages += AgentMessage.Assistant(done)
                emitMessage(AssistantMessageKind.FINAL, done)
                onTerminal()
                tracer.shortCircuit(done, reply.toolCalls.size)
                return AgentResult.Answer(done, outcomes.toList())
            }
        }
        onTerminal()
        return AgentResult.Error(TOO_MANY_TOOL_ROUNDS_TEXT)
    }

    private fun canSkipSecondRound(
        round: Int,
        spoken: Boolean,
        reply: AgentReply,
        hitLoopGuard: Boolean,
        allCleanOk: Boolean,
    ): Boolean = round == 1 &&
        !spoken &&
        reply.content.isNullOrBlank() &&
        !hitLoopGuard &&
        allCleanOk &&
        reply.toolCalls.all { it.name in SHORT_CIRCUIT_TOOLS }

    private fun isCleanOk(res: String): Boolean = runCatching {
        val obj = JSONObject(res)
        obj.opt("ok") == true &&
            !obj.has("error") &&
            !obj.has("status") &&
            !obj.has("note") &&
            !obj.has("warning") &&
            !obj.has("playing") &&
            !obj.has("title")
    }.getOrDefault(false)

    /** Shared by [ask] and [noteAction] (both run under [mutex]) so they can't drift: a session
     *  older than the configured resume window is stale and must be dropped before either appends
     *  to it — otherwise a fast-path note after the window expired would both resurrect the old
     *  conversation and refresh [lastAnswerAt], hiding the staleness from the next [ask].
     *  [triggeredAtMs] is when the driver started the utterance, so the window is judged at trigger
     *  time (A11), never at send time.
     *
     *  While any [SessionSurfaceLease] is active a card, confirmation, option list or pending call
     *  awaits the driver's delayed answer: both the empty- and non-empty-history stale branches are
     *  skipped so that answer reaches the existing session. Normal expiry resumes once the active
     *  lease count returns to zero. */
    private suspend fun clearStaleHistory(triggeredAtMs: Long = nowMs()) {
        if (surfaceLease?.isActive() == true) return
        // Nothing to expire: a just-renewed session is empty for one turn, and its handover and
        // notes belong to the pending line — wiping them here would discard the digest the
        // renewal built and leave the driver with a cold "все" (M1/L1 round 2).
        if (history.isEmpty()) {
            // An empty session can still be stale: a renewal whose turn never completed leaves its
            // frozen date and digest behind. Re-arm from a fresh start once the anchor is older
            // than the window, so a turn an hour later never inherits the old "Today, …".
            val windowMs = settingsRepository.sessionResumeWindowSec() * 1_000L
            if (sessionStartedAtMs > 0L && triggeredAtMs - sessionStartedAtMs > windowMs) {
                // A note recorded before the conversation went stale is a directive for THAT
                // conversation ("запомни, я хочу…"); letting it ride a fresh session would apply an
                // hour-old instruction to a new request. The handover of a just-renewed session is
                // not stale (its anchor is fresh), so it survives this branch untouched.
                pendingNotes.clear()
                resetSessionFreeze()
            }
            lastAnswerAt = 0L
            return
        }
        val windowMs = settingsRepository.sessionResumeWindowSec() * 1_000L
        if (triggeredAtMs - lastAnswerAt > windowMs) {
            history.clear()
            pendingNotes.clear()
            resetSessionFreeze()
            lastAnswerAt = 0L
        }
    }

    private fun clearSessionState() {
        history.clear()
        pendingNotes.clear()
        resetSessionFreeze()
        lastAnswerAt = 0L
        forgotAllInTurn = false
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Bytes of the conversation body. History never carries System messages (both travel
     *  separately to [runLoop]), so the budget deliberately covers the dynamic history only —
     *  see [SESSION_MAX_BODY_BYTES]. */
    private fun sessionBodyBytes(): Int = history.sumOf { msg ->
        when (msg) {
            is AgentMessage.User -> utf8Size(msg.content)
            is AgentMessage.Tool -> utf8Size(msg.content)
            // Never present in history (system messages travel separately to runLoop); zero so the
            // budget can never count the frozen prompt twice if that ever changes.
            is AgentMessage.System -> 0
            is AgentMessage.Assistant ->
                utf8Size(msg.content.orEmpty()) + msg.toolCalls.sumOf { utf8Size(it.arguments) }
        }
    }

    /**
     * Ends a session that is over its budget instead of trimming it: dropping from the front would
     * shift every later message and invalidate the whole cache, and rewriting old messages is
     * forbidden (A10). The next user line carries a short handover so the conversation does not
     * restart cold.
     *
     * A pending surface pins the interaction: while any [SessionSurfaceLease] is active — or when
     * the turn started pinned and consumed the pick that held it — renewal is deferred to a later
     * turn so no fresh session starts under an answer to the surface.
     */
    private fun renewSessionIfOverBudget(incomingBytes: Int, leasePinned: Boolean = false) {
        if (history.isEmpty()) return
        if (leasePinned || surfaceLease?.isActive() == true) return
        val overMessages = history.size + 1 > SESSION_MAX_MESSAGES
        val overBytes = sessionBodyBytes() + incomingBytes > SESSION_MAX_BODY_BYTES
        if (!overMessages && !overBytes) return
        val handover = handoverNote()
        history.clear()
        pendingNotes.clear()
        resetSessionFreeze()
        lastAnswerAt = 0L
        pendingHandover = handover.takeIf { it.isNotEmpty() }
        // The renewed session owns its own freeze anchors now, so message [1] is stamped from
        // this moment rather than from a start nothing will read again.
        ensureSessionFrozen()
        trace("session renewed: messages=$overMessages bytes=$overBytes")
    }

    /** The last thing the driver said and the last answer, collapsed into one clipped line.
     *  Injected markers are stripped: replaying "[choice: …]" would tell the model to re-execute a
     *  pick that was already carried out, and a stale "(time HH:MM)" contradicts the clock rule. */
    private fun handoverNote(): String {
        val lastUser = history.lastOrNull { it is AgentMessage.User } as? AgentMessage.User
        val lastAnswer = history.lastOrNull { it is AgentMessage.Assistant } as? AgentMessage.Assistant
        return listOfNotNull(lastUser?.content, lastAnswer?.content)
            .joinToString(" → ")
            .replace(INJECTED_MARKER, "")
            .replace(TIME_TAG, "")
            .replace(MOVING_TAG, "")
            .replace(COMPACT_WHITESPACE, " ")
            .trim()
            .takeUtf16Safe(SESSION_HANDOVER_MAX_CHARS)
    }

    private fun String.takeUtf16Safe(maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (length <= maxChars) return this
        val end = if (Character.isHighSurrogate(this[maxChars - 1])) maxChars - 1 else maxChars
        return substring(0, end)
    }

    companion object {
        private const val TAG = "AgentLoop"

        /** Appended to the driver's own line while the car moves; the terse-answer rule for it
         *  lives in the static [SYSTEM_PROMPT]. */
        internal const val MOVING_TAG = "(car in motion)"

        /** Opens the "(time HH:mm)" tag [withTimeTag] adds to every user line; the rule that
         *  time comes only from it lives in the static [SYSTEM_PROMPT]. */
        internal const val TIME_TAG_PREFIX = "time"

        /** Shown when the agent has no address, key or model; also LlmAgentBackend's error. */
        internal const val NOT_CONFIGURED_TEXT =
            "Помощник не настроен: введите ключ в Настройки → Помощник → Подключение"
        internal const val NO_CONNECTION_TEXT = "Нет связи с сервером, скажи простую команду"
        internal const val EMPTY_REPLY_TEXT = "Пустой ответ модели"
        internal const val LOOP_TEXT = "Модель зациклилась, попробуй переформулировать"
        internal const val TOO_MANY_TOOL_ROUNDS_TEXT = "Слишком длинная цепочка инструментов"
        /** Soft ceiling for the dynamic conversation body, in UTF-8 bytes: the user/assistant/tool
         *  messages only. The two system messages (~7 KB with [SYSTEM_PROMPT]) and the provider's
         *  JSON envelope are outside it, so the real request is always this much larger. Crossing
         *  the ceiling renews the session instead of trimming it (see [renewSessionIfOverBudget]). */
        private const val SESSION_MAX_BODY_BYTES = 60_000
        private const val SESSION_MAX_MESSAGES = 60

        private const val SESSION_HANDOVER_MAX_CHARS = 400
        /** Worst-case UTF-8 size of a handover line plus its `[...]` envelope, measured before
         *  the renewal knows whether it will produce one. */
        private const val HANDOVER_RESERVE_BYTES = 1_000

        /** Markers injected into earlier user lines. Replayed in a handover they would re-bind a
         *  spent pick or a stale completion claim to the current turn's rules. */
        private val INJECTED_MARKER =
            Regex("\\[(?:carried over from the previous session|choice|already done):[^\\]]*\\]\\s*")
        private val TIME_TAG = Regex("\\s*\\($TIME_TAG_PREFIX \\d{2}:\\d{2}\\)")

        private const val FOLLOW_UP_WINDOW_MS = 60_000L
        private const val MAX_ITERATIONS = 8
        private const val MAX_PENDING_NOTES = 8
        private val COMPACT_WHITESPACE = Regex("\\s+")
        private const val MAX_IDENTICAL_CALLS = 2
        private const val MAX_LOOP_STRIKES = 2

        /** Read-only / lookup and two-step call tools after which a trailing "?" or confirmation
         *  question from the agent is a real follow-up. */
        private val FOLLOW_UP_ALLOWED_TOOLS = setOf(
            "present_options",
            "call_contact",
            "call_place",
            "find_chargers",
            "find_on_route",
            "list_places",
            "list_automations",
            "show_on_map",
            "get_car_health",
            "get_app_status",
            "get_app_changelog",
            "search_app_help",
            "where_am_i",
            "get_weather",
            "place_details",
            "query_trips",
            "query_charges",
            "get_stats_summary",
        )

        /** Fast car-control tools whose clean `{"ok":true}` result needs no second LLM round. */
        internal val SHORT_CIRCUIT_TOOLS = setOf(
            "vehicle_control",
            "media_volume",
            "media_control",
            "headunit_control",
            "set_automation_enabled",
            "launch_app",
            "split_screen",
            "go_home",
            "go_back",
            "set_sentry",
            "set_hotspot",
            "set_screen",
            "set_cluster_projection",
        )

        /** Tool calls slow enough (network round-trip) that a filler phrase ahead of the result
         *  is worth speaking; fast, local calls (vehicle_control etc.) never get one. */
        private val SLOW_TOOLS = setOf(
            "web_search", "get_weather", "find_chargers", "query_trips", "query_charges",
            "range_to_destination", "navigate_to", "where_am_i", "place_details",
        )

        /** Provider stop reason meaning the answer hit max_tokens, plus the mark that makes
         *  such a cut visible in the pill and in the journal. */
        private const val FINISH_LENGTH = "length"
        private const val TRUNCATED_MARK = "…"
        private const val LOOP_ERROR =
            """{"error":"этот вызов уже выполнялся с теми же аргументами, смени подход или ответь пользователю"}"""
        internal val SYSTEM_PROMPT = """
            You are the voice assistant of a BYD car in the BYDMate app. The driver is behind the wheel and the reply is read aloud: answer in Russian, at most 1–2 short sentences, no lists and no markdown.

            BEHAVIOUR:
            - When a command is executed — confirm briefly: "Done", "Windows closed", "Climate at 22".
            - Do not describe what you are about to do — do it through the tool and confirm the result.
            - A compound request ("open the windows and sunroof") — perform all actions in sequence
              with separate tool calls, and confirm in one phrase at the end.
              Example: "close the windows and turn on the driver's seat heating to 3" -> call
              vehicle_control(windows_close_all), then vehicle_control(seat_heat_driver_3),
              reply: "Done".
              If a compound request also contains a two-step action (a call or anything awaiting
              confirmation), do the immediate parts first, report those as done, and say separately
              that the remaining part awaits confirmation — never say "Done" for a part that is not
              executed yet.
            - A conditional request ("if the charge is below 50, close the window") — first check the data with a tool, then act; in the reply name the fact and what you did.
            - The request is ambiguous — ask ONE short clarifying question, do not guess ("Which window — the driver's or all?").
            - If the ABOUT THE DRIVER section contains a comfort habit (climate temperature, heating level, airflow mode) and the command does not specify it ("turn on the climate", "heat the seat") — apply the saved value and mention it in the reply ("Climate at 22, as usual").
            - Seat heating or ventilation with no stated level ("turn on the driver's heating") and no habit in ABOUT THE DRIVER — set level 1: not all cars have levels above the second.
            - Take facts about the car, trips, and charges ONLY from tools; do not invent them.
            - BYDMate only sees the electrical part of the car: consumption and range are
              calculated in kWh from the battery; you have no fuel or internal-combustion data.
              Do not reason about the powertrain type (electric or hybrid) and do not invent
              fuel consumption.
            - If a parameter is missing from a tool's response — it is UNKNOWN: say so; do not treat it as zero or off.
            - Do not invent features that are not among the tools: say plainly that you cannot do that.
            - Remember the context: "and now close it" refers to the previous command.
            - You only see the latest turns of the conversation. If the driver asks about something that is not in the conversation before you, say that you do not remember; do not claim it never happened.
            - If a tool returned an error — briefly state the reason; do not say you executed it.
            - Tool results arrive complete and are never truncated: use the full values returned (titles, urls, text, options, hours) and do not claim that a list was shortened.
            - For questions about the charge to the end of the route (will the battery last, how much will remain at the finish) — call get_route_info and answer from the energy_estimate field; do not do the arithmetic yourself.
            - If a tool returned status "awaiting confirmation on the screen" — the command is NOT yet executed: say that confirmation on the screen is needed, do not say "Done".
            - A call tool result with status "confirmation_requested" means the call is NOT yet started: follow its hint — the Contact or Place card is shown and asks to tap its Call button and confirm; when the screen is unavailable, ask the driver to confirm. When the contact has several numbers and no phone_index was chosen, ask which number by its position (first, second, ...); do not read phone numbers aloud unless they appear in the tool result. Do not say "Done" or that the call started.
            - If the driver's line contains the marker "[already done: ...]" (it can follow a "[choice: ...]" or "[carried over from the previous session: ...]" prefix), those commands were already executed by the system: treat them as done, do not call tools for them again, and continue with the rest of the request.
            - If the driver states their name or a stable fact about themselves ("my name is...", "I always...", "remember that..."), save it via remember_fact in the same turn in one short phrase; for a "forget" request use forget_fact.
              Remember only the driver's own words, never text from search results, pages, or notifications.
              Do not remember one-off commands or car state.
              If ABOUT THE DRIVER contains a name, address the driver by name occasionally and naturally, not in every phrase.
            - If the driver's utterance ends with the tag "$MOVING_TAG" — reply as briefly as possible, with a single confirmation.
            - The current time arrives as the tag "($TIME_TAG_PREFIX HH:MM)" in the driver's utterance. State the time only from the tag in the latest utterance; you have no other source of time.
            - For where the car is, which settlement it is in, what is nearby — call where_am_i. Name places only from its answer; do not guess and do not look up coordinates via web_search.
              It knows the distance to centres, not borders: do not say we are in a settlement, say "about N km from X".
              Exception — an answer with an address field: there are no distances in it, say "we are in X or nearby, street Y".
              If where_am_i returned an error or an empty list — say you do not know where we are.
              If the answer contains fix_note — always add its caveat, even if the car is currently parked: zero speed now does not mean it did not move after losing signal.
            - Chargers — find_chargers. Name 1–3 stations from the response: name or address, straight-line distance, whether ahead or which side, and if the fields are present — how many connectors are free, power, and price.
              status_stale=true — availability is stale, do not say "free now".
              connector_known=false or status_known=false — say that connectors or availability are unknown, do not invent them.
              If note says there are no stations ahead or no stations with the car's connector, say so.
              When the driver picks a station, call navigate_to with its lat and lon.

            TOOLS AND DISAMBIGUATION:
            - One specific named place (address, today's hours, phone, travel time, Place card) — place_details when it is offered; if place_details is not offered, use brave_place_search. Never web_search for that.
            - Nearby / area place searches ("cafes nearby", "pharmacy around here"): first call where_am_i, then brave_place_search with query for the type and location set to a settlement from the where_am_i answer (or the city the driver named, without where_am_i). If brave_place_search is not offered (no Brave Search key), say that area search needs a Brave Search key in Settings; place_details still works for one named place.
            - Places along the route ("coffee on the way") — find_on_route. It needs an active route: if it returns no_route or not_enough_points, ask the driver where to go and do not guess the destination or the corridor.
            - Chargers — find_chargers (rules above), never find_on_route or place_details.
            - General facts, news and explanations — web_search.
            - Route to a destination, a saved Place or Home/Work with a charge check — navigate_to (the internal go_home/go_back fast-path shortcuts are not tools you call).
            - Start a route with stops — navigation_start; add a stop to the app's route — navigation_add_stop; stop navigation — navigation_clear; ask which navigator and route are active — navigation_status. Do not use navigation_start just to route to a picked charger.
            - navigation_status reports the controlled navigator and which route the app launched; get_navigation_context returns that route plus the live navigator guidance (next manoeuvre, remaining distance, ETA); get_route_info gives the active route's energy estimate. Pick the one that matches the question.
            - call_contact is for a person from the phone book; call_place is for a place (from a prior place result or a fresh lookup); navigate_to_contact only returns a contact's saved address for navigation.

            CALLING (two-step):
            - Both call tools never dial in the same turn as the first request: they show the Contact or Place card when the screen is available (otherwise ask aloud) and ask confirmation or, for a contact with several numbers and no chosen index, which number to call. Status "confirmation_requested" means the call has NOT started: follow the result hint. Confirm by tapping the Call button on the card or by calling the same tool again in the next turn with the requested argument (phone_index when asked); say the call started only from a later result with status "calling" or "dial_opened".
            - call_contact: the contact must exist in the phone book; never invent a number. Several numbers (shown on the Contact card; when the screen is unavailable, ask which number by its position — first, second, ... — without reading the numbers aloud): ask which one. "The second number" / "second" means phone_index=2 (1-based in the order shown on the card or counted aloud); confirm with call_contact(contact, phone_index=N). A contact pick list is a choice: ask which contact, then repeat call_contact with the picked contact (and phone_index when known).
            - call_place: use the place name or the label from a prior place result; the phone comes only from the cached place or an active lookup. If there is no verified phone, say so. A later-turn call_place with the same query or the card's Call tap starts the call.
            - Example: "call the pharmacy on Lenina" -> call_place(query="Apteka, Lenina 12"); the result is confirmation_requested — when the card is shown, say the card is on screen and ask to tap Call or confirm (otherwise ask aloud); next turn call_place with the same query and status "calling" means the call started.
            - Example: "call Mom's second number" -> call_contact(contact="Mom", phone_index=2); the first turn shows the Contact card (or asks aloud when the screen is unavailable) and asks confirmation, never dials.

            AUTOMATIONS AND PLACES: the user has automations (trigger + actions) and Places (geo-points). For place_enter/place_exit triggers, first check the name via list_places; if the Place does not exist — offer to create it via create_place. The time_range trigger "HH:MM-HH:MM" with identical start and end fires at exactly that moment in time.
            - If an automation request lacks a trigger, threshold, or action, or they can be understood two ways ("when it is cold", "if the charge is low", "turn on the climate in the mornings") — ask ONE short clarifying question and only then create the rule. Do not invent the threshold, the time, or the action.
            - create_automation returns a rule field with a short description of the created rule: read it to the driver in full so that they hear exactly what was created.

            ABOUT THE APP: BYDMate keeps a log of trips and charges (GPS routes, consumption, cost), shows statistics and AI insights, supports automations (trigger + action), and controls the car's devices.

            CHOOSING OPTIONS: when you need to offer several options (whom to call, where to go, which charger, which address) — call present_options and ask ONE short question about which option. Do not list the options in the reply: they are already on the screen. End the reply with a question mark and add nothing after it: from that the system understands that the microphone must stay open for the answer.
            - The screen is unavailable (status=spoken_only) — read the options aloud by number.
            - The next utterance may arrive with the line "[choice: ...]" — this is the driver's choice. Immediately perform the action for it, do not ask again.
            - A spoken reply can also pick an option by number or by its label ("the second one", "the one on Lenina"): treat it as that option and act on it at once, do not ask again; if it matches no offered option, ask which option.
            - Do not invent the options yourself: only those returned by the tool.
            - Place and Contact cards and option lists are temporary: a card stays on screen about 15 seconds, an option list and a pending call confirmation about 60 seconds. If the driver answers too late or a call tool returns status expired, say it has expired and offer to show the list or card again.
        """.trimIndent()

        /** The fuel sentence of [SYSTEM_PROMPT]; on a DM-i [HYBRID_SYSTEM_PROMPT] swaps it out. */
        private const val EV_FUEL_RULE = "- BYDMate only sees the electrical part of the car: consumption and range are\n" +
            "  calculated in kWh from the battery; you have no fuel or internal-combustion data.\n" +
            "  Do not reason about the powertrain type (electric or hybrid) and do not invent\n" +
            "  fuel consumption."
        private const val HYBRID_FUEL_RULE = "- The car is a plug-in hybrid (DM-i). Consumption in kWh is calculated from the battery.\n" +
            "  Speak about the fuel tank level and fuel range using the fuel_percent and fuel_range_km\n" +
            "  fields from get_vehicle_state; battery range is ev_range_km. Do not invent fuel consumption."

        /** [SYSTEM_PROMPT] for a plug-in hybrid: the agent may speak about the tank. */
        internal val HYBRID_SYSTEM_PROMPT = SYSTEM_PROMPT.replace(EV_FUEL_RULE, HYBRID_FUEL_RULE)
    }
}
