package com.bydmate.app.assistant.core

import android.util.Log
import com.bydmate.app.assistant.cards.CardAttachments
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.cards.DefaultCardInput
import com.bydmate.app.assistant.cards.DefaultCardPolicy
import com.bydmate.app.assistant.cards.TurnToolEvent
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.llm.LlmClient
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmEvent
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.assistant.llm.LlmRequest
import com.bydmate.app.assistant.llm.LlmTool
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.llm.LlmUsage
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.safety.ConfirmationStatus
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolCallOutcome
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolJson
import com.bydmate.app.assistant.tools.ToolOffer
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.voice.AgentPersonaPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Pull seam for the live car context of a turn (`<context>`; Section 4.5). Implemented by the
 * services in P3; [Empty] until they are wired.
 */
fun interface LiveContextProvider {
    /** Returns the current live context; must not block. */
    fun current(): LiveContext

    companion object {
        /** Empty live context. */
        val Empty: LiveContextProvider = LiveContextProvider { LiveContext() }
    }
}

/**
 * Runs one assistant turn (Section 4.3) and one detached automation turn (Section 4.17).
 *
 * A live turn acquires the conversation from [ConversationStore], builds the per-turn user
 * message with [ContextAssembler], streams up to [AssistantBudgets.MAX_ROUNDS] model rounds
 * through [LlmClient], executes tool calls through [ToolExecutor] and commits the turn buffer to
 * the conversation history.
 *
 * Speech (AV-14): the reply of a response without tool calls, or of a response whose calls are all
 * `finalWhenOk` and all succeeded, is the spoken final reply. Text in any other response that
 * calls tools is not spoken; it stays in history as produced and is recorded as unspoken in
 * [TurnTrace]. A turn ends without another round when a response is the final reply or a
 * successful result says `endsTurn` (a started call).
 *
 * History (AV-07): what happened is never removed. Executed calls, executor results and synthetic
 * `cancelled` results for calls that did not run are committed together; a cancelled or failed
 * turn keeps the partial reply (marked unspoken) when one was streamed. Provider metadata of
 * finished assistant messages is stripped at commit through [LlmClient.stripOnCommit].
 *
 * Deadlines: the round that starts after [AssistantBudgets.SOFT_DEADLINE_MS] runs with
 * [LlmToolChoice.None] and the [ContextAssembler.TIME_UP_NOTE] user note; reaching
 * [AssistantBudgets.HARD_DEADLINE_MS], the round limit or two loop-guard strikes ends the turn
 * with a typed [AssistantFailure].
 *
 * The runner is stateless across turns except for the per-conversation [CardStager] (card ids
 * keep advancing while the conversation's entity store lives, including across compaction), the
 * [ToolRegistry] offer cache reset, and the last conversation id it tracks to move the
 * [MemoryPort] conversation changes into that conversation (compaction digest) and to drop
 * changes left over from an ended conversation.
 *
 * [memory] is optional only so tests of the turn loop need no memory port; the engine always
 * wires the real port (null skips the memory-delta sync).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class TurnRunner(
    private val store: ConversationStore,
    private val assembler: ContextAssembler,
    private val llm: LlmClient,
    private val registry: ToolRegistry,
    private val executor: ToolExecutor,
    private val settings: AssistantSettings,
    private val defaultCardPolicy: DefaultCardPolicy = DefaultCardPolicy(),
    private val liveContext: LiveContextProvider = LiveContextProvider.Empty,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val memory: MemoryPort? = null,
) {
    private val stagerLock = Any()
    private var stagerEntityStore: EntityStore? = null
    private var conversationStager: CardStager = CardStager()
    private var cacheConversationId: String? = null
    private var lastConversationId: String? = null

    /**
     * Runs one live turn for [input] and returns its [TurnOutput].
     *
     * [pendingEvents] are engine-queued events (surface transitions, local commands) recorded into
     * the conversation before this turn's `<events>` block is drained. Cancelling the calling
     * coroutine stops the stream or tool batch cooperatively, commits what happened per AV-07 and
     * returns an output with [TurnOutcome.CANCELLED].
     *
     * @throws IllegalArgumentException when [input] is an automation prompt.
     */
    suspend fun run(input: TurnInput, pendingEvents: List<ConversationEvent> = emptyList()): TurnOutput {
        require(input.origin != TurnOrigin.AUTOMATION) { "Automation prompts run through runDetached." }
        val startedAt = clock()
        val conversation = store.acquire(startedAt)
        // Reset the guard's current-turn taint before the turn's ToolContext observer is wired.
        conversation.memoryGuard.onTurnStart()
        dropStaleMemoryChanges(conversation)
        val stager = stagerFor(conversation)
        stager.startTurn()
        val turnId = conversation.allocateTurnId()
        val origin = input.origin
        val cardsEnabled = settings.cardsEnabled()
        val trace = TurnTrace(origin = origin.toActionOrigin(), turnId = turnId, clock = clock)
        trace.turnStarted(startedAt)
        val scope = CapabilityScope(
            turnId = turnId,
            entities = conversation.entityStore,
            gate = conversation.gate,
            memoryGuard = conversation.memoryGuard,
            driverSource = input.driverSource(),
            confirmAllCalls = settings.confirmAllCalls(),
            tappedCard = input.tappedCard(),
        )
        val state = TurnState(
            turnId = turnId,
            origin = origin,
            trace = trace,
            startedAt = startedAt,
            toolContext = liveToolContext(input, turnId, stager, cardsEnabled, scope),
            stager = stager,
            cardsEnabled = cardsEnabled,
            automation = false,
            memoryGuard = conversation.memoryGuard,
            gate = conversation.gate,
            capabilityScope = scope,
        )
        if (pendingEvents.isNotEmpty()) conversation.recordEvents(pendingEvents)
        // Stable sort: engine-queued events are recorded after the store drained the screen's ones.
        val events = conversation.drainEvents().sortedBy { it.atMs }
        state.events = events
        state.turnBuffer += LlmMessage.User(
            assembler.turnMessage(
                input = input.driverInput(),
                live = liveContext.current(),
                events = events,
                nowMs = wallClock(),
            ),
        )
        runRounds(state, conversation.systemMessages, conversation.history, conversation.id)
        return commitLive(conversation, state)
    }

    /**
     * Runs one detached automation turn for [prompt] (Section 4.17) and returns its [TurnOutput].
     *
     * The turn is isolated from the live conversation: no history, no driver memory block, no
     * earlier-today digests, no car passport, no compaction digest and no surfaces. Its system
     * messages are the System[0] variant with cards and proactive memory off plus the persona
     * block; its per-turn message is a fresh `<context>` (time and the live car facts of
     * [liveContext]; the assembler's visible-card fallback may still name the card on screen),
     * no `<events>`, and [prompt] inside `<driver>`. Only tools whose policy is
     * [com.bydmate.app.assistant.tools.ToolAutomation.ALLOWED] are offered; the gate and the
     * memory guard deny sensitive actions and memory writes; the live conversation, its guard
     * state, its card stager and its history are untouched.
     */
    suspend fun runDetached(prompt: String): TurnOutput {
        val startedAt = clock()
        val origin = TurnOrigin.AUTOMATION
        val trace = TurnTrace(origin = origin.toActionOrigin(), turnId = null, clock = clock)
        trace.turnStarted(startedAt)
        val stager = CardStager()
        val entities = EntityStore()
        val gate = SensitiveActionGate(PresentationLog(clock), clock)
        val guard = MemoryWriteGuard()
        val toolContext = ToolContext(
            origin = ToolOrigin.AUTOMATION,
            cardsEnabled = false,
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = 0L,
                    entities = entities,
                    gate = gate,
                    memoryGuard = guard,
                    driverSource = prompt,
                    confirmAllCalls = false,
                    tappedCard = null,
                ),
                CardAttachments.ENTITIES to entities,
                CardAttachments.CARDS to stager,
            ),
        )
        val state = TurnState(
            turnId = null,
            origin = origin,
            trace = trace,
            startedAt = startedAt,
            toolContext = toolContext,
            stager = stager,
            cardsEnabled = false,
            automation = true,
            memoryGuard = null,
            gate = gate,
            capabilityScope = null,
        )
        val profile = assembler.sessionProfile().copy(
            cardsEnabled = false,
            proactiveMemory = false,
            earlierTodayEnabled = false,
        )
        state.turnBuffer += LlmMessage.User(
            assembler.turnMessage(
                input = TurnDriverInput.Utterance(prompt),
                live = liveContext.current(),
                events = emptyList(),
                nowMs = wallClock(),
            ),
        )
        runRounds(state, detachedSystemMessages(profile), emptyList(), sessionId = null)
        return withContext(NonCancellable) {
            trace.turnEnded(outcomeLabel(state.outcome), clock())
            buildOutput(state, emptyList())
        }
    }

    /**
     * The conversation's [CardStager], keyed on its [EntityStore]: the store survives compaction
     * and model-facing settings changes (Section 4.14), so card ids keep advancing while a
     * successor session still carries events or a visible card naming them. The [ToolRegistry]
     * offer cache resets whenever the conversation id changes (a new session, AV-08).
     */
    private fun stagerFor(conversation: Conversation): CardStager = synchronized(stagerLock) {
        if (stagerEntityStore !== conversation.entityStore) {
            stagerEntityStore = conversation.entityStore
            conversationStager = CardStager()
        }
        if (cacheConversationId != conversation.id) {
            cacheConversationId = conversation.id
            // Availability is evaluated per session so schema bytes stay stable within one (AV-08).
            registry.clearCache()
        }
        conversationStager
    }

    /**
     * Builds the live turn's [ToolContext] and wires its taint observer to the conversation's
     * [MemoryWriteGuard], so an untrusted tool batch taints the guard before execution (and an
     * untrusted result immediately on return), letting earlier and later calls in the same batch
     * see the taint (AV-09).
     */
    private fun liveToolContext(
        input: TurnInput,
        turnId: Long,
        stager: CardStager,
        cardsEnabled: Boolean,
        scope: CapabilityScope,
    ): ToolContext = ToolContext(
        origin = input.origin.toToolOrigin(),
        turnId = turnId.toString(),
        cardsEnabled = cardsEnabled,
        attachments = mapOf(
            CapabilityScope.ATTACHMENT_KEY to scope,
            CardAttachments.ENTITIES to scope.entities,
            CardAttachments.CARDS to stager,
        ),
        onTainted = { scope.memoryGuard.markTainted() },
    )

    /**
     * System messages of a detached automation turn: System[0] with cards and proactive memory
     * off, plus the persona block. No driver memory, earlier-today digests, car passport or
     * history are included (Section 4.17).
     */
    private fun detachedSystemMessages(profile: SessionProfile): List<LlmMessage.System> {
        val messages = ArrayList<LlmMessage.System>(2)
        messages += LlmMessage.System(ContextAssembler.system0(profile))
        val persona = AgentPersonaPrompt.block(profile.identity).trim()
        if (persona.isNotEmpty()) messages += LlmMessage.System(persona)
        return messages
    }

    /**
     * Runs the round loop and turns cancellation or an unexpected failure into a committed
     * [TurnOutcome.CANCELLED] or [AssistantFailure.INTERNAL_ERROR] result (AV-07).
     */
    @Suppress("TooGenericExceptionCaught") // any failure must leave history consistent (AV-07)
    private suspend fun runRounds(
        state: TurnState,
        systemMessages: List<LlmMessage.System>,
        history: List<LlmMessage>,
        sessionId: String?,
    ) {
        try {
            runLoop(state, systemMessages, history, sessionId)
        } catch (ignored: CancellationException) {
            abortInFlight(state, AssistantFailure.INTERRUPTED, UNSPOKEN_CANCELLED)
            state.outcome = TurnOutcome.CANCELLED
            state.failure = null
            state.finalReply = null
        } catch (error: Exception) {
            Log.w(TAG, "Assistant turn failed unexpectedly", error)
            abortInFlight(state, AssistantFailure.INTERNAL_ERROR, UNSPOKEN_FAILED)
            state.outcome = TurnOutcome.FAILED
            state.failure = AssistantFailure.INTERNAL_ERROR
            state.finalReply = null
        }
    }

    private suspend fun runLoop(
        state: TurnState,
        systemMessages: List<LlmMessage.System>,
        history: List<LlmMessage>,
        sessionId: String?,
    ) {
        val tools = llmTools(registry.offer(state.toolContext.selection))
        var forcedFinal = false
        while (state.roundIndex < AssistantBudgets.MAX_ROUNDS) {
            val elapsed = clock() - state.startedAt
            if (elapsed >= AssistantBudgets.HARD_DEADLINE_MS) {
                fail(state, AssistantFailure.HARD_DEADLINE, partialText = null)
                return
            }
            if (!forcedFinal && elapsed >= AssistantBudgets.SOFT_DEADLINE_MS) {
                forcedFinal = true
                state.turnBuffer += LlmMessage.User(ContextAssembler.TIME_UP_NOTE)
            }
            state.roundIndex += 1
            val request = LlmRequest(
                messages = systemMessages + history + state.turnBuffer,
                tools = tools,
                toolChoice = if (forcedFinal) LlmToolChoice.None else LlmToolChoice.Auto,
                sessionId = sessionId,
            )
            when (val response = streamRound(state, request)) {
                is RoundResponse.Failed -> {
                    fail(state, response.failure, response.partialText)
                    return
                }
                is RoundResponse.Completed -> {
                    if (advanceRound(state, response)) return
                }
            }
        }
        fail(state, AssistantFailure.TOO_MANY_TOOL_ROUNDS, partialText = null)
    }

    /** Applies one completed response to the turn state; returns true when the turn is finished. */
    private suspend fun advanceRound(state: TurnState, response: RoundResponse.Completed): Boolean {
        val content = response.text
        val providerCalls = response.calls
        if (providerCalls.isEmpty()) {
            if (content == null) {
                state.failure = AssistantFailure.EMPTY_REPLY
                state.outcome = TurnOutcome.FAILED
                return true
            }
            state.turnBuffer += LlmMessage.Assistant(content = content, metadata = response.metadata)
            state.finalReply = content
            state.finalReplyRound = state.roundIndex
            state.outcome = TurnOutcome.COMPLETED
            return true
        }
        state.turnBuffer += LlmMessage.Assistant(
            content = content,
            toolCalls = providerCalls,
            metadata = response.metadata,
        )
        return runToolRound(state, content, providerCalls)
    }

    /** Executes the calls of one response and decides whether the turn ends here (Section 4.3 steps c and d). */
    private suspend fun runToolRound(
        state: TurnState,
        content: String?,
        providerCalls: List<LlmToolCall>,
    ): Boolean {
        val calls = providerCalls.map { ToolCall(id = it.id, name = it.name, argumentsJson = it.arguments) }
        val allFinalWhenOk = calls.all { call -> registry.find(call.name)?.policy?.finalWhenOk == true }
        val unspokenReason = if (allFinalWhenOk) UNSPOKEN_FINAL_TOOL_FAILED else UNSPOKEN_NON_FINAL_TOOL
        state.batchContent = content
        state.batchAllFinalWhenOk = allFinalWhenOk
        val batch = runToolBatch(state, calls)
        state.batchContent = null
        if (batch == null) {
            if (content != null) state.trace.unspoken(content, unspokenReason)
            state.failure = AssistantFailure.HARD_DEADLINE
            state.outcome = TurnOutcome.FAILED
            return true
        }
        applyBatchEffects(state, batch)
        if (state.toolContext.isLoopLimitReached) {
            if (content != null) state.trace.unspoken(content, UNSPOKEN_LOOP_LIMIT)
            state.failure = AssistantFailure.LOOP_DETECTED
            state.outcome = TurnOutcome.FAILED
            return true
        }
        val allSucceeded = batch.all { it.ok }
        if (allFinalWhenOk && allSucceeded && content != null) {
            state.finalReply = content
            state.finalReplyRound = state.roundIndex
            state.outcome = TurnOutcome.COMPLETED
            return true
        }
        if (content != null) state.trace.unspoken(content, unspokenReason)
        if (state.endsTurn) {
            state.outcome = TurnOutcome.COMPLETED
            return true
        }
        return false
    }

    private fun applyBatchEffects(state: TurnState, batch: List<TurnToolOutcome>) {
        batch.forEach { outcome -> if (outcome.ok && outcome.endsTurn) state.endsTurn = true }
        val callOutcome = batch.lastOrNull { it.ok && it.endsTurn && it.name == TOOL_CALL }
        if (callOutcome != null) {
            state.startedCall = true
            parseCallAnnouncement(callOutcome.resultJson)?.let { state.callAnnouncement = it }
        }
        if (batch.any { it.ok && it.name == TOOL_END_CONVERSATION }) state.endConversation = true
    }

    /** Streams one round, collecting text, tool calls, usage, finish reason and provider metadata. */
    private suspend fun streamRound(state: TurnState, request: LlmRequest): RoundResponse {
        val trace = state.trace
        val started = clock()
        trace.roundStarted(started)
        val collector = RoundCollector(trace)
        state.streamingText = collector.text
        val remaining = AssistantBudgets.HARD_DEADLINE_MS - (started - state.startedAt)
        if (remaining <= 0) {
            state.streamingText = null
            val partial = collector.text.toString()
            trace.roundFailed(AssistantFailure.HARD_DEADLINE, textBytes = textBytes(partial))
            return RoundResponse.Failed(AssistantFailure.HARD_DEADLINE, partial)
        }
        val completed = try {
            withTimeoutOrNull(remaining) {
                llm.stream(request).collect { event -> collector.onEvent(event) }
                true
            }
        } catch (error: LlmError) {
            state.streamingText = null
            val failure = AssistantFailure.fromLlmError(error)
            val partial = collector.text.toString()
            trace.roundFailed(failure, textBytes = textBytes(partial))
            return RoundResponse.Failed(failure, partial)
        }
        state.streamingText = null
        if (completed == null) {
            val partial = collector.text.toString()
            trace.roundFailed(AssistantFailure.HARD_DEADLINE, textBytes = textBytes(partial))
            return RoundResponse.Failed(AssistantFailure.HARD_DEADLINE, partial)
        }
        return collector.finish()
    }

    /**
     * Executes [calls] within the hard deadline and returns the committed batch outcomes, or null
     * when the hard deadline was hit (the batch is still committed, with synthetic `cancelled`
     * results for calls that did not run).
     */
    private suspend fun runToolBatch(state: TurnState, calls: List<ToolCall>): List<TurnToolOutcome>? {
        val proposalIdsBefore = state.gate?.proposals()?.mapTo(HashSet()) { it.id }.orEmpty()
        state.batchCalls = calls
        state.batchOutcomes.clear()
        state.batchActive = true
        state.batchRound = state.roundIndex
        state.batchStagedBefore = state.stager.stagedCards().size
        state.batchCloseBefore = state.stager.isCloseRequested()
        val trace = state.trace
        val remaining = AssistantBudgets.HARD_DEADLINE_MS - (clock() - state.startedAt)
        val finished = if (remaining <= 0) {
            null
        } else {
            withTimeoutOrNull(remaining) {
                executor.execute(calls, state.toolContext) { outcome ->
                    state.batchOutcomes[outcome.call.id] = toTurnOutcome(outcome)
                    val now = clock()
                    trace.toolFinished(
                        name = outcome.call.name,
                        arguments = outcome.call.argumentsJson,
                        status = outcome.result.status,
                        ok = outcome.result.ok,
                        startedAtMs = now - outcome.durationMs,
                        atMs = now,
                    )
                }
                true
            }
        }
        val batch = completeBatch(state, calls)
        val newProposals = state.gate?.proposals()?.filter { it.id !in proposalIdsBefore }.orEmpty()
        state.stagedProposals += newProposals
        traceSafetyDecisions(state, batch, newProposals)
        return if (finished == null) null else batch
    }

    /**
     * Commits the assistant calls and their tool results to the turn buffer: reported outcomes in
     * call order, matched by call id (the executor reports parallel calls in completion order and
     * omits the ones that did not finish), synthetic `cancelled` results for calls without one,
     * one `tool` message per call id (AV-07). Also records the surfaces requested in this batch
     * and the guard taint.
     */
    private fun completeBatch(state: TurnState, calls: List<ToolCall>): List<TurnToolOutcome> {
        val trace = state.trace
        val now = clock()
        val batch = ArrayList<TurnToolOutcome>(calls.size)
        calls.forEach { call ->
            val reported = state.batchOutcomes[call.id]
            val outcome = reported ?: cancelledOutcome(call)
            if (reported == null) {
                trace.toolFinished(call.name, call.argumentsJson, outcome.status, outcome.ok, startedAtMs = now, atMs = now)
            }
            batch += outcome
            state.outcomes += outcome
            state.turnBuffer += LlmMessage.Tool(toolCallId = call.id, content = outcome.resultJson)
        }
        recordBatchSurfaces(state)
        // The live context's taint observer already marks the guard when an untrusted batch is
        // about to run or returns; this idempotent sync covers contexts built without an observer.
        if (!state.automation && state.toolContext.isTainted && !state.guardTainted) {
            state.guardTainted = true
            state.memoryGuard?.markTainted()
        }
        state.batchActive = false
        state.batchCalls = emptyList()
        state.batchOutcomes.clear()
        return batch
    }

    /** Records the cards and the close request a batch added to the per-turn stager, with its round. */
    private fun recordBatchSurfaces(state: TurnState) {
        val staged = state.stager.stagedCards()
        if (staged.size > state.batchStagedBefore) {
            staged.subList(state.batchStagedBefore, staged.size).forEach { card ->
                state.requested += RequestedSurface(card = card, roundIndex = state.batchRound)
            }
        }
        if (state.stager.isCloseRequested() && !state.batchCloseBefore) {
            state.requested += RequestedSurface(isClose = true, roundIndex = state.batchRound)
        }
    }

    private fun cancelledOutcome(call: ToolCall): TurnToolOutcome = TurnToolOutcome(
        callId = call.id,
        name = call.name,
        argumentsJson = call.argumentsJson,
        status = STATUS_CANCELLED,
        ok = false,
        endsTurn = false,
        resultJson = ToolJson.encode(
            ToolJson.obj(
                "ok" to false,
                "status" to STATUS_CANCELLED,
                "hint" to CANCELLED_HINT,
            ),
        ),
        durationMs = 0L,
    )

    /** Records the gate proposals a batch staged and the memory guard verdicts of memory writes. */
    private fun traceSafetyDecisions(state: TurnState, batch: List<TurnToolOutcome>, newProposals: List<Proposal>) {
        val trace = state.trace
        if (newProposals.isNotEmpty()) {
            val choseNumber = batch.any { it.status == STATUS_CHOOSE_NUMBER }
            newProposals.forEach { proposal ->
                val status = if (choseNumber) ConfirmationStatus.CHOOSE_NUMBER else ConfirmationStatus.NEEDS_CONFIRMATION
                trace.gateDecision(proposal.action, proposal.target, GateDecision.ConfirmationRequired(proposal, status))
            }
        }
        batch.forEach { outcome ->
            if (outcome.name !in MEMORY_WRITE_TOOLS) return@forEach
            val decision = guardDecision(outcome) ?: return@forEach
            trace.guardDecision(outcome.name, decision)
        }
    }

    private fun guardDecision(outcome: TurnToolOutcome): MemoryWriteDecision? = when {
        outcome.ok -> MemoryWriteDecision.ALLOWED
        outcome.status == STATUS_BLOCKED_UNTRUSTED -> MemoryWriteDecision.BLOCKED_UNTRUSTED
        outcome.status == STATUS_NOT_IN_AUTOMATION -> MemoryWriteDecision.DENIED_AUTOMATION
        else -> null
    }

    /**
     * Makes the in-flight stream or tool batch consistent before a failed or cancelled turn is
     * committed: a streamed partial reply is kept as produced and marked unspoken, the remaining
     * calls of an interrupted batch get synthetic `cancelled` results, and the response text of
     * that batch is marked unspoken.
     */
    private fun abortInFlight(state: TurnState, failure: AssistantFailure, reason: String) {
        val streaming = state.streamingText
        state.streamingText = null
        if (streaming != null) {
            val partial = streaming.toString()
            state.trace.roundFailed(failure, textBytes = textBytes(partial))
            if (partial.isNotBlank()) {
                state.turnBuffer += LlmMessage.Assistant(content = partial)
                state.trace.unspoken(partial, reason)
            }
        }
        val batchContent = state.batchContent
        val batchFinalWhenOk = state.batchAllFinalWhenOk
        state.batchContent = null
        if (state.batchActive) completeBatch(state, state.batchCalls)
        if (batchContent != null) {
            val batchReason = if (batchFinalWhenOk) UNSPOKEN_FINAL_TOOL_FAILED else UNSPOKEN_NON_FINAL_TOOL
            state.trace.unspoken(batchContent, batchReason)
        }
    }

    private fun fail(state: TurnState, failure: AssistantFailure, partialText: String?) {
        if (!partialText.isNullOrBlank()) {
            state.turnBuffer += LlmMessage.Assistant(content = partialText)
            state.trace.unspoken(partialText, UNSPOKEN_FAILED)
        }
        state.failure = failure
        state.outcome = TurnOutcome.FAILED
    }

    /**
     * Commits the live turn (AV-07): strips provider metadata of finished assistant messages,
     * appends the buffer to the conversation, advances the memory guard, queues the `turn failed`
     * event on failure, applies [DefaultCardPolicy] to a completed turn, copies the turn's memory
     * changes into the conversation, schedules compaction and builds the [TurnOutput]. Runs in
     * [NonCancellable] so a cancellation arriving at commit time cannot leave the history
     * half-applied.
     */
    private suspend fun commitLive(conversation: Conversation, state: TurnState): TurnOutput =
        withContext(NonCancellable) {
            val committed = state.turnBuffer.map { message ->
                if (message is LlmMessage.Assistant) llm.stripOnCommit(message) else message
            }
            conversation.append(committed)
            conversation.memoryGuard.onTurnComplete()
            if (state.outcome == TurnOutcome.FAILED) {
                state.failure?.let { failure ->
                    val event = ConversationEvent.of(ConversationEvents.turnFailed(failure.key), wallClock())
                    conversation.recordEvent(event)
                    state.suggestedEvents += event
                }
            }
            val defaultCard = if (state.outcome == TurnOutcome.COMPLETED) defaultCardFor(conversation, state) else null
            val surfaces = buildSurfaces(state, defaultCard)
            state.trace.turnEnded(outcomeLabel(state.outcome), clock())
            recordMemoryChanges(conversation)
            store.compactIfNeeded(clock())
            lastConversationId = store.current()?.id ?: conversation.id
            buildOutput(state, surfaces)
        }

    /**
     * Drops the [MemoryPort]'s leftover conversation changes when [conversation] replaced the
     * previous one (idle expiry or a model-facing settings change). A continuing conversation
     * keeps the edits made between turns (Settings) so they land in its compaction digest.
     */
    private suspend fun dropStaleMemoryChanges(conversation: Conversation) {
        val port = memory ?: return
        if (lastConversationId == conversation.id) return
        port.clearConversationChanges()
        lastConversationId = conversation.id
    }

    /**
     * Moves the memory changes recorded since the previous turn into [conversation] so the
     * compaction digest carries this conversation's changes (Section 4.14). Uses
     * [MemoryPort.takeConversationChanges] so a concurrent Settings edit is either included
     * now or stays for the next take, never lost between a read and a clear. Runs before
     * [ConversationStore.compactIfNeeded] in [commitLive].
     */
    private suspend fun recordMemoryChanges(conversation: Conversation) {
        val port = memory ?: return
        port.takeConversationChanges().forEach { change -> conversation.recordMemoryChange(change.summary) }
    }

    /** Asks [DefaultCardPolicy] for the automatic card of a completed live turn (Section 4.11). */
    private suspend fun defaultCardFor(conversation: Conversation, state: TurnState): CardSpec? {
        val input = DefaultCardInput(
            origin = state.origin.toToolOrigin(),
            cardsEnabled = state.cardsEnabled,
            failed = false,
            defaultCardSuppressed = state.stager.isDefaultCardSuppressed(),
            events = state.outcomes.map { outcome ->
                TurnToolEvent(
                    toolName = outcome.name,
                    ok = outcome.ok,
                    status = outcome.status,
                    endsTurn = outcome.endsTurn,
                    resultJson = outcome.resultJson,
                )
            },
        )
        return defaultCardPolicy.cardFor(input, conversation.entityStore, state.stager)
    }

    /**
     * Assigns each requested surface its anchor (Section 4.10) and appends the default card.
     * Returns nothing unless the turn completed: a cancelled or failed turn drops the surfaces it
     * staged, so the Stage keeps only what was already visible.
     */
    private fun buildSurfaces(state: TurnState, defaultCard: CardSpec?): List<SurfaceRequest> {
        if (state.outcome != TurnOutcome.COMPLETED) return emptyList()
        val requests = ArrayList<SurfaceRequest>()
        state.requested.forEach { request ->
            val anchor = anchorFor(request.roundIndex, state)
            request.card?.let { card -> requests += SurfaceRequest.Show(card = card, anchor = anchor) }
            if (request.isClose) requests += SurfaceRequest.Close(anchor)
        }
        if (defaultCard != null) {
            val anchor = if (state.finalReply != null) SurfaceAnchor.FINAL_REPLY else SurfaceAnchor.TURN_END
            requests += SurfaceRequest.Show(card = defaultCard, anchor = anchor, isDefault = true)
        }
        return requests
    }

    private fun anchorFor(requestRound: Int, state: TurnState): SurfaceAnchor = when {
        state.finalReplyRound != null && requestRound == state.finalReplyRound -> SurfaceAnchor.FINAL_REPLY
        state.finalReply != null -> SurfaceAnchor.NEXT_MESSAGE
        else -> SurfaceAnchor.TURN_END
    }

    private fun buildOutput(state: TurnState, surfaces: List<SurfaceRequest>): TurnOutput {
        val finalReply = state.finalReply
        val completed = state.outcome == TurnOutcome.COMPLETED
        val listening = when {
            state.startedCall || state.endConversation -> ListeningHint.CLOSE_AFTER_SPEECH
            finalReply != null && finalReply.trimEnd().endsWith("?") -> ListeningHint.QUESTION
            else -> ListeningHint.STATEMENT
        }
        return TurnOutput(
            origin = state.origin,
            turnId = state.turnId,
            outcome = state.outcome,
            finalReply = finalReply,
            failure = state.failure,
            surfaces = surfaces,
            cardStager = if (state.automation) null else state.stager,
            confirmationProposals = if (completed && !state.automation) state.stagedProposals.toList() else emptyList(),
            toolOutcomes = state.outcomes.toList(),
            events = state.events,
            suggestedEvents = state.suggestedEvents.toList(),
            endsTurn = state.endsTurn,
            startedCall = state.startedCall,
            callAnnouncement = state.callAnnouncement,
            pendingDial = if (completed) state.capabilityScope?.pendingDial() else null,
            endConversation = state.endConversation,
            listening = listening,
            capabilityScope = state.capabilityScope,
            trace = state.trace,
        )
    }

    /** Reads the callee name and number label from a `calling`/`dial_opened` result (Section 4.9). */
    private fun parseCallAnnouncement(resultJson: String): CallAnnouncement? {
        val payload = runCatching { JSONObject(resultJson) }.getOrNull() ?: return null
        val name = payload.optString(KEY_NAME).takeIf { it.isNotBlank() } ?: return null
        val numberLabel = payload.optString(KEY_NUMBER).takeIf { it.isNotBlank() }
        return CallAnnouncement(name = name, numberLabel = numberLabel)
    }

    private fun outcomeLabel(outcome: TurnOutcome): String = when (outcome) {
        TurnOutcome.COMPLETED -> LABEL_DONE
        TurnOutcome.FAILED -> LABEL_FAILED
        TurnOutcome.CANCELLED -> LABEL_CANCELLED
    }

    /** UTF-8 size of text produced by a round; the unit [TurnTrace.roundFailed] reports. */
    private fun textBytes(text: CharSequence): Int = text.toString().toByteArray(Charsets.UTF_8).size

    private fun llmTools(offer: ToolOffer): List<LlmTool> = offer.tools.map { tool ->
        LlmTool(name = tool.name, description = tool.description, parameters = JSONObject(tool.schema.json))
    }

    private fun toTurnOutcome(outcome: ToolCallOutcome): TurnToolOutcome = TurnToolOutcome(
        callId = outcome.call.id,
        name = outcome.call.name,
        argumentsJson = outcome.call.argumentsJson,
        status = outcome.result.status,
        ok = outcome.result.ok,
        endsTurn = outcome.result.endsTurn,
        resultJson = outcome.result.json,
        durationMs = outcome.durationMs,
    )
}

/** Mutable state of one turn; shared by the live and the detached paths. */
@Suppress("LongParameterList")
private class TurnState(
    val turnId: Long?,
    val origin: TurnOrigin,
    val trace: TurnTrace,
    val startedAt: Long,
    val toolContext: ToolContext,
    val stager: CardStager,
    val cardsEnabled: Boolean,
    val automation: Boolean,
    val memoryGuard: MemoryWriteGuard?,
    val gate: SensitiveActionGate?,
    val capabilityScope: CapabilityScope?,
) {
    val turnBuffer = ArrayList<LlmMessage>()
    val outcomes = ArrayList<TurnToolOutcome>()
    val requested = ArrayList<RequestedSurface>()
    val stagedProposals = ArrayList<Proposal>()
    val suggestedEvents = ArrayList<ConversationEvent>()
    var events: List<ConversationEvent> = emptyList()
    var outcome: TurnOutcome = TurnOutcome.COMPLETED
    var finalReply: String? = null
    var finalReplyRound: Int? = null
    var failure: AssistantFailure? = null
    var endsTurn = false
    var startedCall = false
    var callAnnouncement: CallAnnouncement? = null
    var endConversation = false
    var roundIndex = 0
    var streamingText: StringBuilder? = null
    var batchCalls: List<ToolCall> = emptyList()
    val batchOutcomes = HashMap<String, TurnToolOutcome>()
    var batchActive = false
    var batchRound = 0
    var batchStagedBefore = 0
    var batchCloseBefore = false
    var batchContent: String? = null
    var batchAllFinalWhenOk = false
    var guardTainted = false
}

/** A card or close request staged in [roundIndex] before its anchor is known (Section 4.10). */
private data class RequestedSurface(
    val card: CardSpec? = null,
    val isClose: Boolean = false,
    val roundIndex: Int = 0,
)

/** Collects the text, tool calls, usage, finish reason and metadata of one streamed round. */
private class RoundCollector(private val trace: TurnTrace) {
    val text = StringBuilder()
    private var calls: List<LlmToolCall> = emptyList()
    private var usage = LlmUsage()
    private var finishReason: String? = null
    private var metadata: LlmProviderMetadata? = null

    fun onEvent(event: LlmEvent) {
        when (event) {
            is LlmEvent.TextDelta -> {
                text.append(event.text)
                trace.roundTextDelta()
            }
            is LlmEvent.ToolCallsComplete -> calls = event.toolCalls
            is LlmEvent.Usage -> usage = event.usage
            is LlmEvent.Finish -> {
                finishReason = event.finishReason
                metadata = event.metadata
            }
        }
    }

    /** Finishes the round trace and returns the completed response. */
    fun finish(): RoundResponse.Completed {
        val produced = text.toString()
        trace.roundFinished(
            usage = usage,
            finishReason = finishReason,
            metadata = metadata,
            textBytes = produced.toByteArray(Charsets.UTF_8).size,
            toolCallCount = calls.size,
        )
        return RoundResponse.Completed(
            text = produced.takeIf { it.isNotBlank() },
            calls = calls,
            metadata = metadata,
        )
    }
}

/** Outcome of streaming one round. */
private sealed interface RoundResponse {
    /** A finished response; [text] is null when the response carried no text. */
    data class Completed(
        val text: String?,
        val calls: List<LlmToolCall>,
        val metadata: LlmProviderMetadata?,
    ) : RoundResponse

    /** A failed round; [partialText] is the text streamed before the failure. */
    data class Failed(val failure: AssistantFailure, val partialText: String) : RoundResponse
}

private const val TAG = "TurnRunner"
private const val TOOL_CALL = "call"
private const val TOOL_END_CONVERSATION = "end_conversation"
private const val KEY_NAME = "name"
private const val KEY_NUMBER = "number"
private const val STATUS_CANCELLED = "cancelled"
private const val STATUS_CHOOSE_NUMBER = "choose_number"
private const val STATUS_BLOCKED_UNTRUSTED = "blocked_untrusted"
private const val STATUS_NOT_IN_AUTOMATION = "not_in_automation"
private const val CANCELLED_HINT = "Not run because the turn was cancelled."
private const val UNSPOKEN_NON_FINAL_TOOL = "called a non-final tool"
private const val UNSPOKEN_FINAL_TOOL_FAILED = "a final tool call failed"
private const val UNSPOKEN_LOOP_LIMIT = "loop guard ended the turn"
private const val UNSPOKEN_FAILED = "turn failed before the reply was spoken"
private const val UNSPOKEN_CANCELLED = "turn cancelled before the reply was spoken"
private const val LABEL_DONE = "done"
private const val LABEL_FAILED = "failed"
private const val LABEL_CANCELLED = "cancelled"
private val MEMORY_WRITE_TOOLS = setOf("remember", "forget", "set_place")
