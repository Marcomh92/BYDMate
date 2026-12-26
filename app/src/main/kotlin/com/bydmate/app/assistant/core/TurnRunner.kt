@file:Suppress("TooManyFunctions") // one turn loop file: the live/detached paths share the runner and its result builders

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
import com.bydmate.app.assistant.llm.LlmRoute
import com.bydmate.app.assistant.llm.LlmTool
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.llm.LlmUsage
import com.bydmate.app.assistant.llm.contentOrigin
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.AnswerEvidence
import com.bydmate.app.assistant.safety.AnswerOrigin
import com.bydmate.app.assistant.safety.ConfirmationStatus
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolCallOutcome
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolJson
import com.bydmate.app.assistant.tools.ToolOffer
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.voice.AgentPersonaPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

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
 * `finalWhenOk`, all succeeded, have terminal results (`needs_confirmation`, `choose_number`,
 * `multiple`, `contacts_loading`, `needs_final_destination` and `blocked_*` never end the turn)
 * and whose response has text,
 * is the spoken final reply. Text in any other response that calls tools is not spoken; it stays in history as
 * produced and is recorded as unspoken in [TurnTrace]. A turn ends without another round when a
 * response is the final reply or a successful result says `endsTurn` (a started call).
 * A response cut off with `finish_reason=length` while requesting tool calls executes none of
 * them: history gets paired `truncated` results and the next round runs with the cutoff note.
 *
 * History (AV-07): what happened is never removed. Executed calls, executor results and synthetic
 * `cancelled` results for calls that did not run are committed together; a cancelled or failed
 * turn keeps the partial reply (marked unspoken, including [LlmMessage.Assistant.spoken] false)
 * when one was streamed. Provider metadata of finished assistant messages is stripped at commit
 * through [LlmClient.stripOnCommit].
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
 *
 * [transcript] is the optional session transcript recorder (item 1, U1-A): every finished live
 * turn (in [run]) and detached turn (in [runDetached]) is recorded once through
 * `TurnTranscriptSink.onTurn` with its conversation id and chain id, and failed tool calls are
 * forwarded through [SessionTranscriptRecorder.onToolFailure] for the turn's session id.
 * [recordFallbackTurn] records a fallback output produced outside this runner (the engine's
 * disabled switch or crash fallback).
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // one turn loop: the live and detached paths share the turn buffer, loop guard and transcript recording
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
    /**
     * The car's wall clock, only for stamps taken on the car (call start times, voice journal
     * entries). Everything compared with phone times uses the assembler's phone-aligned clock.
     */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val memory: MemoryPort? = null,
    private val transcript: SessionTranscriptRecorder? = null,
    private val visibleCardCloser: VisibleCardCloser = VisibleCardCloser.None,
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
     * returns an output with [TurnOutcome.CANCELLED]. When [transcript] is set the finished turn
     * is recorded once under the conversation's id and chain id.
     *
     * @throws IllegalArgumentException when [input] is an automation prompt.
     */
    suspend fun run(input: TurnInput, pendingEvents: List<ConversationEvent> = emptyList()): TurnOutput {
        require(input.origin != TurnOrigin.AUTOMATION) { "Automation prompts run through runDetached." }
        val startedAt = clock()
        val startedCarMs = wallClock()
        val trigger = input as? TurnInput.SystemTrigger
        val system = trigger != null
        val conversation = store.acquire(startedAt, markActivity = !system)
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
            answer = answerEvidence(input, startedAt),
            screenCards = turnCardCloser(stager),
            speaker = input.speaker,
        )
        val state = TurnState(
            turnId = turnId,
            origin = origin,
            trace = trace,
            startedAt = startedAt,
            toolContext = liveToolContext(input, turnId, stager, cardsEnabled, scope, startedAt),
            stager = stager,
            cardsEnabled = cardsEnabled,
            automation = false,
            memoryGuard = conversation.memoryGuard,
            gate = conversation.gate,
            capabilityScope = scope,
            sessionId = conversation.id,
            chainId = conversation.chainId,
        )
        if (pendingEvents.isNotEmpty()) conversation.recordEvents(pendingEvents)
        if (system) state.systemQuestion = (input as? TurnInput.SystemTrigger)?.asksQuestion == true
        // Stable sort: engine-queued events are recorded after the store drained the screen's ones.
        val events = conversation.drainEvents().sortedBy { it.atMs }
        state.events = events
        beginTurnContent(state, conversation, input, events)
        if (trigger != null) {
            runSystemTurn(state, conversation, trigger)
        } else {
            runRounds(state, conversation.systemMessages, conversation.history, conversation.id)
        }
        return commitLive(conversation, state, input, startedCarMs)
    }

    /**
     * The closer of one live turn: an action that closes the card also keeps the turn's automatic
     * card from putting the acted-on place or contact back.
     */
    private fun turnCardCloser(stager: CardStager): VisibleCardCloser =
        object : VisibleCardCloser by visibleCardCloser {
            override fun closeForAction() {
                stager.suppressDefaultCard()
                visibleCardCloser.closeForAction()
            }
        }

    /**
     * Marks the turn's content origin from the input and drained [events], taints the tool context
     * when untrusted content is present and appends the driver turn message to the turn buffer.
     */
    private fun beginTurnContent(
        state: TurnState,
        conversation: Conversation,
        input: TurnInput,
        events: List<ConversationEvent>,
    ) {
        val trigger = input as? TurnInput.SystemTrigger
        val system = trigger != null
        // D-9: the turn's content mark is the input mark merged with every event mark. A
        // SYSTEM turn never moves the driver-turn taint window (HAR-09, PRO-08); untrusted
        // trigger blocks or third-party event marks taint the following driver turn instead.
        var turnOrigin = PhoneContentPolicy.originOf(input)
        events.forEach { event -> turnOrigin = turnOrigin.merge(event.origin) }
        val message = assembler.turnMessage(
            input = input.driverInput(),
            live = liveContext.current().copy(speaker = input.speaker),
            events = events,
            entities = conversation.entityStore,
            callNowMs = wallClock(),
        )
        // A reply can quote phone data from <context> or from earlier in the history without any
        // tool call, so such a turn is phone content too. This never taints it.
        val historyHoldsPhoneContent = conversation.history.any { it.contentOrigin.isPhoneContent }
        // A message or calendar draft outlives a compaction that removed its turn from history.
        val phoneDraftOpen = conversation.gate.proposals().any { proposal ->
            proposal.isOpen &&
                (proposal.target is ActionTarget.MessageWrite || proposal.target is ActionTarget.CalendarWrite)
        }
        if (historyHoldsPhoneContent || phoneDraftOpen || PhoneContentPolicy.contextCarriesPhoneData(message)) {
            turnOrigin = turnOrigin.merge(ContentOrigin.PHONE)
        }
        state.contentOrigin = turnOrigin
        val untrustedContent = trigger?.untrustedBlocks?.isNotEmpty() == true ||
            trigger?.contentOrigin == ContentOrigin.THIRD_PARTY ||
            events.any { it.origin == ContentOrigin.THIRD_PARTY }
        if (!system) conversation.memoryGuard.onTurnStart()
        if (untrustedContent) {
            if (system) conversation.memoryGuard.onUntrustedTrigger() else state.toolContext.markTainted()
        }
        state.turnBuffer += LlmMessage.User(content = message, contentOrigin = turnOrigin)
    }

    /**
     * The answer evidence of a live turn for D-5: a voice turn reports when its utterance
     * started on the voice layer's clock (falling back to the turn start when unknown), and a
     * typed turn reports its start. Other origins cannot confirm and report null.
     */
    private fun answerEvidence(input: TurnInput, turnStartedAt: Long): AnswerEvidence? = when (input) {
        is TurnInput.Utterance -> when (input.origin) {
            TurnOrigin.VOICE -> AnswerEvidence(AnswerOrigin.VOICE, input.startedAtElapsedMs ?: turnStartedAt)
            TurnOrigin.TYPED -> AnswerEvidence(AnswerOrigin.TYPED, turnStartedAt)
            else -> null
        }
        else -> null
    }

    /**
     * Runs one SYSTEM turn (Section 4.8.5):
     * - a template turn appends the trigger and appends `LlmMessage.Assistant(spokenTemplate)`
     *   to the turn buffer, so history records trigger + spoken text without a model call;
     * - a composed turn runs one LLM round with no tools and `tool_choice = none`; when no reply
     *   arrives within [AssistantBudgets.COMPOSED_SYSTEM_TIMEOUT_MS] the template is appended
     *   and used.
     * No tool call is ever executed and no proposal or default card is created.
     */
    private suspend fun runSystemTurn(state: TurnState, conversation: Conversation, trigger: TurnInput.SystemTrigger) {
        val fallback = trigger.spokenTemplate?.takeIf { it.isNotBlank() }
        if (!trigger.composed) {
            if (fallback == null) {
                fail(state, AssistantFailure.EMPTY_REPLY, partialText = null)
            } else {
                state.turnBuffer += LlmMessage.Assistant(content = fallback, spoken = true)
                completeSystemReply(state, fallback)
            }
            return
        }
        state.roundIndex = 1
        val request = LlmRequest(
            messages = conversation.systemMessages + conversation.history + state.turnBuffer,
            tools = emptyList(),
            toolChoice = LlmToolChoice.None,
            sessionId = conversation.id,
        )
        val response = withTimeoutOrNull(AssistantBudgets.COMPOSED_SYSTEM_TIMEOUT_MS) {
            streamRound(state, request)
        }
        if (response == null) {
            state.streamingText = null
            state.trace.roundFailed(AssistantFailure.TIMEOUT, textBytes = 0)
            completeSystemFallback(state, fallback)
            return
        }
        when (response) {
            is RoundResponse.Failed -> if (fallback != null) {
                completeSystemFallback(state, fallback)
            } else {
                fail(state, response.failure, response.partialText)
            }
            is RoundResponse.Completed -> {
                val text = response.text?.takeIf { it.isNotBlank() }
                if (text != null) {
                    state.turnBuffer += LlmMessage.Assistant(content = text, metadata = response.metadata)
                    completeSystemReply(state, text)
                } else {
                    completeSystemFallback(state, fallback)
                }
            }
        }
    }

    /** Uses [fallback] as the composed turn's reply when the round produced none, or fails without one. */
    private fun completeSystemFallback(state: TurnState, fallback: String?) {
        if (fallback != null) {
            state.turnBuffer += LlmMessage.Assistant(content = fallback, spoken = true)
            completeSystemReply(state, fallback)
        } else {
            fail(state, AssistantFailure.EMPTY_REPLY, partialText = null)
        }
    }

    /** Commits the SYSTEM reply [text] as the completed final reply; the caller appended its message. */
    private fun completeSystemReply(state: TurnState, text: String) {
        state.finalReply = text
        state.finalReplyRound = state.roundIndex
        state.outcome = TurnOutcome.COMPLETED
    }

    /**
     * Runs one detached automation turn for [prompt] (Section 4.17) and returns its [TurnOutput].
     *
     * The turn is isolated from the live conversation: no history, no driver memory block, no
     * earlier-today digests, no car passport, no compaction digest and no surfaces. Its system
     * messages are the System[0] variant with cards and proactive memory off plus the persona
     * block; System[0]'s capability lines use the tool registry's frozen session snapshot
     * ([ToolRegistry.availability]), so they match the offered automation tools (Section 4.10
     * items 7 and 8, AV-08/AV-22). Its per-turn message is a fresh `<context>` (time and the
     * live car facts of [liveContext]; the assembler's visible-card fallback may still name the
     * card on screen), no `<events>`, and [prompt] inside `<driver>`. Only tools whose policy is
     * [com.bydmate.app.assistant.tools.ToolAutomation.ALLOWED] are offered; the gate and the
     * memory guard deny sensitive actions and memory writes; the live conversation, its guard
     * state, its card stager and its history are untouched. When [transcript] is set the finished
     * detached turn is recorded once under its own fresh session and chain id, isolated from the
     * live conversation's chain (which stays active and is never finalized by this turn).
     */
    suspend fun runDetached(prompt: String): TurnOutput {
        val startedAt = clock()
        val origin = TurnOrigin.AUTOMATION
        val detachedSessionId = UUID.randomUUID().toString()
        val trace = TurnTrace(origin = origin.toActionOrigin(), turnId = null, clock = clock)
        trace.turnStarted(startedAt)
        val stager = CardStager()
        val entities = EntityStore()
        val gate = SensitiveActionGate(PresentationLog(clock), clock)
        val guard = MemoryWriteGuard()
        val toolContext = detachedToolContext(prompt, entities, stager, gate, guard)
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
            sessionId = detachedSessionId,
            chainId = detachedSessionId,
        )
        val profile = assembler.sessionProfile(capabilities = registry.availability).copy(
            cardsEnabled = false,
            proactiveMemory = false,
            earlierTodayEnabled = false,
        )
        val message = assembler.turnMessage(
            input = TurnDriverInput.Utterance(prompt),
            live = liveContext.current(),
            events = emptyList(),
            entities = entities,
            callNowMs = wallClock(),
        )
        if (PhoneContentPolicy.contextCarriesPhoneData(message)) state.contentOrigin = ContentOrigin.PHONE
        state.turnBuffer += LlmMessage.User(content = message, contentOrigin = state.contentOrigin)
        // One fresh session id per detached run, stable across its rounds: OpenRouter sticky
        // routing and the OpenCode Go session header follow the run without touching the live
        // conversation's id (the live session is isolated and its prefix cache stays intact).
        runRounds(state, detachedSystemMessages(profile), emptyList(), sessionId = detachedSessionId)
        return withContext(NonCancellable) { finishDetached(prompt, state) }
    }

    /** Builds the isolated [ToolContext] of a detached automation run driven by [prompt]. */
    private fun detachedToolContext(
        prompt: String,
        entities: EntityStore,
        stager: CardStager,
        gate: SensitiveActionGate,
        guard: MemoryWriteGuard,
    ): ToolContext = ToolContext(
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

    /** Ends the detached [state] trace, builds its output and records the turn in the transcript. */
    private fun finishDetached(prompt: String, state: TurnState): TurnOutput {
        state.trace.turnEnded(outcomeLabel(state.outcome), clock())
        val output = buildOutput(state, emptyList())
        PhoneContentPolicy.markOutputPhrases(TurnInput.Automation(prompt), output)
        transcript?.onTurn(TurnInput.Automation(prompt), output, output.sessionId, output.chainId)
        return output
    }

    /**
     * Records a fallback output that did not come through [run] or [runDetached] (the engine's
     * disabled switch, cancellation or crash fallback) and returns it with explicit session and
     * chain ids. A live fallback uses the current live conversation's identity when [output] has
     * none; a detached fallback ([TurnInput.Automation]) gets a fresh isolated session/chain id,
     * so it never touches the live chain. Empty ids remain only when no live conversation exists.
     */
    fun recordFallbackTurn(input: TurnInput, output: TurnOutput): TurnOutput {
        val detached = input.origin == TurnOrigin.AUTOMATION
        val live = if (detached) null else store.current()
        val sessionId = output.sessionId.ifEmpty {
            if (detached) UUID.randomUUID().toString() else live?.id.orEmpty()
        }
        val chainId = output.chainId.ifEmpty {
            if (detached) sessionId else (live?.chainId ?: sessionId)
        }
        val resolved = if (sessionId == output.sessionId && chainId == output.chainId) {
            output
        } else {
            output.copy(sessionId = sessionId, chainId = chainId)
        }
        transcript?.onTurn(input, resolved, resolved.sessionId, resolved.chainId)
        // A switched-off assistant never sends the words anywhere. Other fallbacks were never
        // classified, so their journal text stays held back.
        val disabled = resolved.failure == AssistantFailure.DISABLED
        if (disabled && input.origin == TurnOrigin.VOICE) {
            val phoneContent = PhoneContentPolicy.turnTouchedLinkContent(input, resolved)
            PhoneContentPolicy.notifyTurnCommitted(wallClock(), phoneContent)
        }
        return resolved
    }

    /**
     * The conversation's [CardStager], keyed on its [EntityStore]: the store survives compaction
     * and model-facing settings changes (Section 4.14), so card ids keep advancing while a
     * successor session still carries events or a visible card naming them. A new store gets a new
     * stager that continues the ids. The [ToolRegistry]
     * offer cache resets whenever the conversation id changes (a new session, AV-08).
     */
    private fun stagerFor(conversation: Conversation): CardStager = synchronized(stagerLock) {
        if (stagerEntityStore !== conversation.entityStore) {
            stagerEntityStore = conversation.entityStore
            conversationStager = conversationStager.successor()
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
     * see the taint (AV-09). Also exposes the turn's remaining hard-deadline time
     * ([ToolContext.remainingTurnMs]) against [startedAt], so a tool waiting on a slower
     * background write returns `pending` before the outer batch timeout fires (D-6).
     */
    private fun liveToolContext(
        input: TurnInput,
        turnId: Long,
        stager: CardStager,
        cardsEnabled: Boolean,
        scope: CapabilityScope,
        startedAt: Long,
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
        turnRemainingMs = { AssistantBudgets.HARD_DEADLINE_MS - (clock() - startedAt) },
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
                preferredRoute = state.preferredRoute,
                preferredUpstream = state.preferredUpstream,
            )
            when (val response = streamRound(state, request)) {
                is RoundResponse.Failed -> {
                    fail(state, response.failure, response.partialText)
                    return
                }
                is RoundResponse.Completed -> {
                    if (advanceRound(state, response, forcedFinal)) return
                }
            }
        }
        fail(state, AssistantFailure.TOO_MANY_TOOL_ROUNDS, partialText = null)
    }

    /**
     * Applies one completed response to the turn state; returns true when the turn is finished.
     * Calls with a blank name are dropped before anything is committed. In the [forcedFinal]
     * round no call is executed (see [runForcedFinalRound]).
     */
    private suspend fun advanceRound(
        state: TurnState,
        response: RoundResponse.Completed,
        forcedFinal: Boolean,
    ): Boolean {
        if (response.route != null) {
            state.preferredRoute = response.route
            state.preferredUpstream = response.upstream
        }
        val content = response.text
        val providerCalls = response.calls.filter { it.name.isNotBlank() }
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
        val normalizedCalls = providerCalls.map { call ->
            call.copy(arguments = normalizedToolArguments(call.arguments))
        }
        state.turnBuffer += LlmMessage.Assistant(
            content = content,
            toolCalls = normalizedCalls,
            metadata = response.metadata,
        )
        if (forcedFinal) return runForcedFinalRound(state, content, providerCalls)
        if (response.finishReason.equals(FINISH_REASON_LENGTH, ignoreCase = true)) {
            return runTruncatedToolRound(state, content, providerCalls)
        }
        return runToolRound(state, content, providerCalls)
    }

    /**
     * Handles tool calls returned in the forced-final round (soft deadline, `tool_choice` none):
     * none is executed, history gets paired `cancelled` results, and the round's text is spoken
     * as the final reply. Without text the turn fails with [AssistantFailure.TIMEOUT].
     */
    private fun runForcedFinalRound(
        state: TurnState,
        content: String?,
        providerCalls: List<LlmToolCall>,
    ): Boolean {
        val now = clock()
        providerCalls.forEach { providerCall ->
            val call = ToolCall(id = providerCall.id, name = providerCall.name, argumentsJson = providerCall.arguments)
            val outcome = cancelledOutcome(call)
            state.trace.toolFinished(call.name, call.argumentsJson, outcome.status, outcome.ok, startedAtMs = now, atMs = now)
            state.outcomes += outcome
            state.contentOrigin = state.contentOrigin.merge(outcome.contentOrigin)
            state.turnBuffer += LlmMessage.Tool(
                toolCallId = call.id,
                content = outcome.resultJson,
                contentOrigin = outcome.contentOrigin,
            )
        }
        if (content.isNullOrBlank()) {
            state.failure = AssistantFailure.TIMEOUT
            state.outcome = TurnOutcome.FAILED
            return true
        }
        state.finalReply = content
        state.finalReplyRound = state.roundIndex
        state.outcome = TurnOutcome.COMPLETED
        return true
    }

    /**
     * Handles a response cut off by `finish_reason=length` that still requested tool calls:
     * none of the calls is executed; history gets paired `truncated` (or `invalid_args` for
     * malformed arguments) results, and the next round runs with the cutoff note so the model
     * retries briefly. Never ends the turn here.
     */
    private fun runTruncatedToolRound(
        state: TurnState,
        content: String?,
        providerCalls: List<LlmToolCall>,
    ): Boolean {
        if (content != null) state.trace.unspoken(content, UNSPOKEN_TRUNCATED_OUTPUT)
        val trace = state.trace
        val now = clock()
        providerCalls.forEach { providerCall ->
            val call = ToolCall(id = providerCall.id, name = providerCall.name, argumentsJson = providerCall.arguments)
            val outcome = truncatedOutcome(call)
            trace.toolFinished(call.name, call.argumentsJson, outcome.status, outcome.ok, startedAtMs = now, atMs = now)
            state.outcomes += outcome
            state.contentOrigin = state.contentOrigin.merge(outcome.contentOrigin)
            state.turnBuffer += LlmMessage.Tool(
                toolCallId = call.id,
                content = outcome.resultJson,
                contentOrigin = outcome.contentOrigin,
            )
        }
        state.turnBuffer += LlmMessage.User(ContextAssembler.TRUNCATED_OUTPUT_NOTE)
        return false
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
        if (batch == null) return failToolRound(state, AssistantFailure.HARD_DEADLINE, content, unspokenReason)
        applyBatchEffects(state, batch)
        if (state.toolContext.isLoopLimitReached) {
            return failToolRound(state, AssistantFailure.LOOP_DETECTED, content, UNSPOKEN_LOOP_LIMIT)
        }
        val allSucceeded = batch.all { it.ok }
        val allTerminal = batch.all { isTerminalResult(it.status) }
        val spokenReply = content?.takeIf { allFinalWhenOk && allSucceeded && allTerminal }
        if (spokenReply != null) {
            state.finalReply = spokenReply
            state.finalReplyRound = state.roundIndex
            state.outcome = TurnOutcome.COMPLETED
            return true
        }
        if (content != null) {
            val pendingFinal = allFinalWhenOk && allSucceeded && !allTerminal
            state.trace.unspoken(content, if (pendingFinal) UNSPOKEN_FINAL_TOOL_PENDING else unspokenReason)
        }
        if (state.endsTurn) {
            state.outcome = TurnOutcome.COMPLETED
            return true
        }
        return false
    }

    private fun applyBatchEffects(state: TurnState, batch: List<TurnToolOutcome>) {
        batch.forEach { outcome ->
            if (outcome.endsTurn && isTerminalResult(outcome.status)) state.endsTurn = true
        }
        val callOutcome = batch.lastOrNull {
            it.ok && it.endsTurn && it.name == TOOL_CALL && isTerminalResult(it.status)
        }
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
            trace.roundFailed(
                failure,
                textBytes = textBytes(partial),
                httpBody = (error as? LlmError.Http)?.body,
            )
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
        val proposalStatesBefore = state.gate?.proposals()?.associate { it.id to it.state }.orEmpty()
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
                executor.execute(
                    calls,
                    state.toolContext,
                    onOutcome = { outcome ->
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
                    },
                    onFailure = { call, result, durationMs ->
                        transcript?.onToolFailure(state.sessionId, call, result, durationMs)
                    },
                )
                true
            }
        }
        val batch = completeBatch(state, calls)
        val newProposals = state.gate?.proposals()?.filter { it.id !in proposalIdsBefore }.orEmpty()
        state.stagedProposals += newProposals
        traceSafetyDecisions(state, batch, newProposals)
        traceProposalTransitions(state, proposalStatesBefore, newProposals)
        return if (finished == null) null else batch
    }

    /**
     * Records `CONFIRMED`/`CANCELLED`/`EXPIRED`/`SUPERSEDED` for proposals that existed before the
     * batch and left `STAGED`/`SHOWN` during it; new proposals are traced as created by
     * [traceSafetyDecisions]. Only a ref'd proposal has a trace identity.
     */
    private fun traceProposalTransitions(
        state: TurnState,
        statesBefore: Map<String, ProposalState>,
        newProposals: List<Proposal>,
    ) {
        val trace = state.trace
        val newIds = newProposals.mapTo(HashSet()) { it.id }
        state.gate?.proposals()?.forEach { proposal ->
            val ref = proposal.ref ?: return@forEach
            val before = statesBefore[proposal.id] ?: return@forEach
            if (proposal.id in newIds || (before != ProposalState.STAGED && before != ProposalState.SHOWN)) {
                return@forEach
            }
            val kind = when (proposal.state) {
                ProposalState.CONFIRMED, ProposalState.SENDING, ProposalState.DONE,
                ProposalState.UNKNOWN -> ProposalTraceKind.CONFIRMED
                ProposalState.CANCELLED -> ProposalTraceKind.CANCELLED
                ProposalState.EXPIRED -> ProposalTraceKind.EXPIRED
                ProposalState.SUPERSEDED -> ProposalTraceKind.SUPERSEDED
                ProposalState.FAILED -> ProposalTraceKind.FAILED
                ProposalState.STAGED, ProposalState.SHOWN -> null
            } ?: return@forEach
            trace.proposal(ref, kind, proposal.action.wire)
        }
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
            state.contentOrigin = state.contentOrigin.merge(outcome.contentOrigin)
            state.turnBuffer += LlmMessage.Tool(
                toolCallId = call.id,
                content = outcome.resultJson,
                contentOrigin = outcome.contentOrigin,
            )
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

    /** Records the gate proposals a batch staged and the memory guard verdicts of memory writes. */
    private fun traceSafetyDecisions(state: TurnState, batch: List<TurnToolOutcome>, newProposals: List<Proposal>) {
        val trace = state.trace
        if (newProposals.isNotEmpty()) {
            val choseNumber = batch.any { it.status == STATUS_CHOOSE_NUMBER }
            newProposals.forEach { proposal ->
                val status = if (choseNumber) ConfirmationStatus.CHOOSE_NUMBER else ConfirmationStatus.NEEDS_CONFIRMATION
                trace.gateDecision(proposal.action, proposal.target, GateDecision.ConfirmationRequired(proposal, status))
                // P8-U2 registers a v3 write proposal with its `x<n>` ref at staging time; v2
                // proposals have no ref and no proposal trace line.
                proposal.ref?.let { ref ->
                    trace.proposal(ref, ProposalTraceKind.CREATED, proposal.action.wire)
                }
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
                state.turnBuffer += LlmMessage.Assistant(content = partial, spoken = false)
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
            state.turnBuffer += LlmMessage.Assistant(content = partialText, spoken = false)
            state.trace.unspoken(partialText, UNSPOKEN_FAILED)
        }
        state.failure = failure
        state.outcome = TurnOutcome.FAILED
    }

    /**
     * Commits the live turn (AV-07): strips provider metadata of finished assistant messages,
     * appends the buffer to the conversation, advances the memory guard, queues the `turn failed`
     * event on failure, applies [DefaultCardPolicy] to a completed turn, copies the turn's memory
     * changes into the conversation, schedules compaction and builds the [TurnOutput], which is
     * recorded once in the session transcript under the conversation's id and chain id. Runs in
     * [NonCancellable] so a cancellation arriving at commit time cannot leave the history
     * half-applied.
     */
    private suspend fun commitLive(
        conversation: Conversation,
        state: TurnState,
        input: TurnInput,
        startedCarMs: Long,
    ): TurnOutput =
        withContext(NonCancellable) {
            val committed = committedMessages(state)
            if (state.origin == TurnOrigin.SYSTEM) {
                conversation.appendWithoutActivity(committed)
            } else {
                conversation.append(committed)
                // Only a driver turn moves the taint window (HAR-09, PRO-08).
                conversation.memoryGuard.onTurnComplete()
            }
            if (state.outcome == TurnOutcome.FAILED) {
                state.failure?.let { failure ->
                    val line = ConversationEvents.turnFailed(failure.key)
                    val event = ConversationEvent.of(line, assembler.phoneNowMs())
                    conversation.recordEvent(event)
                    state.suggestedEvents += event
                }
            }
            val defaultCard = if (state.outcome == TurnOutcome.COMPLETED && state.origin != TurnOrigin.SYSTEM) {
                defaultCardFor(conversation, state)
            } else {
                null
            }
            val surfaces = buildSurfaces(state, defaultCard)
            state.trace.turnEnded(outcomeLabel(state.outcome), clock())
            recordMemoryChanges(conversation)
            store.compactIfNeeded(clock())
            lastConversationId = store.current()?.id ?: conversation.id
            val output = buildOutput(state, surfaces)
            // The voice layer never sees the output of a cancelled turn, so the journal is told here.
            // Only a spoken turn has a held journal entry to release; any driver turn can redact.
            val phoneContent = PhoneContentPolicy.turnTouchedLinkContent(input, output)
            if (state.origin == TurnOrigin.VOICE || state.origin != TurnOrigin.SYSTEM && phoneContent) {
                PhoneContentPolicy.notifyTurnCommitted(startedCarMs, phoneContent)
            }
            PhoneContentPolicy.markOutputPhrases(input, output)
            transcript?.onTurn(input, output, conversation.id, conversation.chainId)
            output
        }

    /**
     * The turn buffer as it goes into history: provider metadata stripped from assistant
     * messages. A cancelled or failed turn was never fully classified and its words may be a message
     * being dictated, so while messages are available it is marked phone content before history or
     * compaction can see it.
     */
    private fun committedMessages(state: TurnState): List<LlmMessage> {
        val isUnclassified = state.outcome == TurnOutcome.CANCELLED || state.outcome == TurnOutcome.FAILED
        val isDictationCut = isUnclassified && registry.availability.messagesAvailable
        if (isDictationCut) state.contentOrigin = state.contentOrigin.merge(ContentOrigin.PHONE)
        return state.turnBuffer.map { message ->
            when {
                message is LlmMessage.Assistant -> llm.stripOnCommit(message)
                message is LlmMessage.User && isDictationCut ->
                    message.copy(contentOrigin = message.contentOrigin.merge(ContentOrigin.PHONE))
                else -> message
            }
        }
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
        val live = liveContext.current()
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
            liveBatteryPercent = live.batteryPercent,
            liveRangeKm = live.rangeKm,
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
}

/** Marks the tool round as failed and returns true so the caller ends the turn. */
private fun failToolRound(
    state: TurnState,
    failure: AssistantFailure,
    content: String?,
    reason: String,
): Boolean {
    if (content != null) state.trace.unspoken(content, reason)
    state.failure = failure
    state.outcome = TurnOutcome.FAILED
    return true
}

/**
 * Terminal-result rule (A2): `needs_confirmation`, `choose_number`, `multiple`, `contacts_loading`,
 * `needs_final_destination` and any `blocked_*` result never end the turn, even when the tool's
 * policy is final-when-ok or the result carries `endsTurn`; the model gets the next round with the
 * result hint.
 */
private fun isTerminalResult(status: String): Boolean = when {
    status in NON_TERMINAL_STATUSES -> false
    status.startsWith(BLOCKED_STATUS_PREFIX) -> false
    else -> true
}

private fun truncatedOutcome(call: ToolCall): TurnToolOutcome {
    val result = if (isValidArgumentsObject(call.argumentsJson)) {
        ToolResult.fail(TruncatedCallStatus.TRUNCATED, hint = TRUNCATED_CALL_HINT)
    } else {
        ToolResult.invalidArgs(INVALID_ARGUMENTS_HINT)
    }
    return TurnToolOutcome(
        callId = call.id,
        name = call.name,
        argumentsJson = call.argumentsJson,
        status = result.status,
        ok = false,
        endsTurn = false,
        resultJson = result.json,
        durationMs = 0L,
        contentOrigin = PhoneContentPolicy.toolCallOrigin(call.name, call.argumentsJson),
    )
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
    contentOrigin = PhoneContentPolicy.toolCallOrigin(call.name, call.argumentsJson),
)

private fun toTurnOutcome(outcome: ToolCallOutcome): TurnToolOutcome = TurnToolOutcome(
    callId = outcome.call.id,
    name = outcome.call.name,
    argumentsJson = outcome.call.argumentsJson,
    status = outcome.result.status,
    ok = outcome.result.ok,
    endsTurn = outcome.result.endsTurn,
    resultJson = outcome.result.json,
    durationMs = outcome.durationMs,
    contentOrigin = outcome.result.origin,
)

private fun buildOutput(state: TurnState, surfaces: List<SurfaceRequest>): TurnOutput {
    val finalReply = state.finalReply
    val completed = state.outcome == TurnOutcome.COMPLETED
    val listening = listeningHint(state, finalReply)
    return TurnOutput(
        origin = state.origin,
        turnId = state.turnId,
        outcome = state.outcome,
        finalReply = finalReply,
        failure = state.failure,
        surfaces = surfaces,
        cardStager = if (state.automation || state.origin == TurnOrigin.SYSTEM) null else state.stager,
        confirmationProposals = if (completed && !state.automation && state.origin != TurnOrigin.SYSTEM) {
            state.stagedProposals.toList()
        } else {
            emptyList()
        },
        toolOutcomes = state.outcomes.toList(),
        events = state.events,
        suggestedEvents = state.suggestedEvents.toList(),
        endsTurn = state.endsTurn,
        startedCall = state.startedCall,
        callAnnouncement = state.callAnnouncement,
        pendingDial = if (completed && state.origin != TurnOrigin.SYSTEM) state.capabilityScope?.pendingDial() else null,
        endConversation = state.endConversation,
        listening = listening,
        capabilityScope = state.capabilityScope,
        trace = state.trace,
        sessionId = state.sessionId,
        chainId = state.chainId,
        contentOrigin = state.contentOrigin,
    )
}

/**
 * The listening window of the finished [state] for [finalReply]. A turn that asked a v3
 * confirmation question keeps a QUESTION listening window even when the model's question does
 * not end with a question mark or cards are off (D-5).
 */
private fun listeningHint(state: TurnState, finalReply: String?): ListeningHint {
    val asksProposalQuestion = state.stagedProposals.any { it.action.isV3Write && it.ref != null }
    return when {
        state.startedCall || state.endConversation -> ListeningHint.CLOSE_AFTER_SPEECH
        state.systemQuestion || asksProposalQuestion ||
            finalReply != null && finalReply.trimEnd().endsWith("?") -> ListeningHint.QUESTION
        else -> ListeningHint.STATEMENT
    }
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
    val sessionId: String,
    val chainId: String,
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
    /** True for a SYSTEM trigger that asks the driver something (explicit question hint). */
    var systemQuestion: Boolean = false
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
    var preferredRoute: LlmRoute? = null
    var preferredUpstream: String? = null
    /** Combined content origin of the turn (D-9): trigger/events mark merged with tool results. */
    var contentOrigin: ContentOrigin = ContentOrigin.CAR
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
    private var route: LlmRoute? = null
    private var upstream: String? = null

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
                route = event.route
                upstream = event.upstream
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
            finishReason = finishReason,
            route = route,
            upstream = upstream,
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
        val finishReason: String? = null,
        val route: LlmRoute? = null,
        val upstream: String? = null,
    ) : RoundResponse

    /** A failed round; [partialText] is the text streamed before the failure. */
    data class Failed(val failure: AssistantFailure, val partialText: String) : RoundResponse
}

/** Local status wire code of a tool call that was not run because the output was cut off. */
private enum class TruncatedCallStatus { TRUNCATED }

private fun normalizedToolArguments(raw: String): String =
    strictArgumentsObject(raw)?.toString() ?: EMPTY_JSON_OBJECT

private fun isValidArgumentsObject(raw: String): Boolean = strictArgumentsObject(raw) != null

/** Parses a complete JSON object; null for blank input, non-objects or trailing garbage. */
private fun strictArgumentsObject(raw: String): JSONObject? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    val tokener = JSONTokener(text)
    val value = runCatching { tokener.nextValue() }.getOrNull()
    if (value !is JSONObject) return null
    val trailing = runCatching { tokener.nextClean() }.getOrNull() ?: return null
    return if (trailing == JSON_EOF_CHAR) value else null
}

private const val JSON_EOF_CHAR = '\u0000'

private const val TAG = "TurnRunner"
private const val TOOL_CALL = "call"
private const val TOOL_END_CONVERSATION = "end_conversation"
private const val KEY_NAME = "name"
private const val KEY_NUMBER = "number"
private const val STATUS_CANCELLED = "cancelled"
private const val STATUS_CHOOSE_NUMBER = "choose_number"
private const val STATUS_NEEDS_CONFIRMATION = "needs_confirmation"
private const val STATUS_MULTIPLE = "multiple"
private const val STATUS_CONTACTS_LOADING = "contacts_loading"
private const val STATUS_NEEDS_FINAL_DESTINATION = "needs_final_destination"
private const val BLOCKED_STATUS_PREFIX = "blocked_"
private const val STATUS_BLOCKED_UNTRUSTED = "blocked_untrusted"
private const val STATUS_NOT_IN_AUTOMATION = "not_in_automation"
private const val FINISH_REASON_LENGTH = "length"
private const val EMPTY_JSON_OBJECT = "{}"
private const val CANCELLED_HINT = "Not run because the turn was cancelled."
private const val TRUNCATED_CALL_HINT =
    "Not run because the model output was cut off. Call again in the next round."
private const val INVALID_ARGUMENTS_HINT =
    "Tool call arguments were not valid JSON; arguments must be a JSON object."
private const val UNSPOKEN_NON_FINAL_TOOL = "called a non-final tool"
private const val UNSPOKEN_FINAL_TOOL_FAILED = "a final tool call failed"
private const val UNSPOKEN_FINAL_TOOL_PENDING = "a final tool call needs another round"
private const val UNSPOKEN_TRUNCATED_OUTPUT = "model output was cut off"
private const val UNSPOKEN_LOOP_LIMIT = "loop guard ended the turn"
private const val UNSPOKEN_FAILED = "turn failed before the reply was spoken"
private const val UNSPOKEN_CANCELLED = "turn cancelled before the reply was spoken"
private const val LABEL_DONE = "done"
private const val LABEL_FAILED = "failed"
private const val LABEL_CANCELLED = "cancelled"
private val NON_TERMINAL_STATUSES =
    setOf(
        STATUS_NEEDS_CONFIRMATION,
        STATUS_CHOOSE_NUMBER,
        STATUS_MULTIPLE,
        STATUS_CONTACTS_LOADING,
        STATUS_NEEDS_FINAL_DESTINATION,
    )
private val MEMORY_WRITE_TOOLS = setOf("remember", "forget", "set_place")
