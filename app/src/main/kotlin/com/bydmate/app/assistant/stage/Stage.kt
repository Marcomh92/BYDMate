package com.bydmate.app.assistant.stage

import android.util.Log
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.ScreenState
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.SystemConfirmationSurfaces
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.voice.VoiceLanguage

/**
 * Stage: the speech-screen timeline of the assistant and its [ScreenState] (Section 4.10).
 *
 * One rule drives it (AV-01): the voice leads, the screen follows. The Stage speaks what a
 * finished [TurnOutput] carries (AV-14), shows each card at the first audio of its anchor message,
 * counts the "Card time" from the anchor's audio end, decides the listening window and reports
 * every card transition as a [SurfaceEvent] plus, where Appendix B has a line for it, a queued
 * [ConversationEvent] for the next turn.
 *
 * The Stage never imports UI code: the card window is the [CardSurface] port (P2-U3), speech is
 * [StageSpeech] (P2-U4), the transcript is [TranscriptSink] and microphone guidance is
 * [ListeningOutputSink]. The bridge (P2-U4) drives it through [onUserUtterance], [onTurnStarted],
 * [onTurnOutput], [interrupt], [closeByDriver], [closeForPick], [onSessionEnded],
 * [onDriverSpeaking], [announceButtonConfirmation], [announceCall] and [onDialOutcome]. Every
 * delay goes through [StageScheduler] and every reading through [clock] (monotonic) or
 * [wallClock] (epoch), so tests run the timelines on virtual time.
 *
 * Thread-safe: the bridge, the speech listener and the scheduler call in from different threads
 * and every state change is guarded by one lock. The sinks and the [onSurfaceEvent] observer are
 * called while the Stage holds that lock, on the bridge's or the scheduler's thread (card surface,
 * speech, transcript, listening output, dialer, surface events): they must not block and must not
 * call back into the Stage.
 *
 * Ordering contract for the bridge: [onTurnStarted] returns a token identifying the turn; pass it
 * to [onTurnOutput]. An output whose token matches no awaiting turn (interrupted, superseded by a
 * newer [onTurnStarted], or of a dead session) is ignored for every outcome instead of disturbing
 * the current turn. After [interrupt] the interrupted turn is already accounted for, so do not
 * forward its output at all.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one method per bridge/ScreenState interaction; the ports are the constructor
class Stage(
    private val settings: AssistantSettings,
    private val speech: StageSpeech,
    private val cardSurface: CardSurface,
    private val scheduler: StageScheduler,
    private val transcript: TranscriptSink = TranscriptSink.None,
    private val listeningOutput: ListeningOutputSink = ListeningOutputSink.None,
    private val callDialer: CallDialer = CallDialer.None,
    private val onSurfaceEvent: (SurfaceEvent) -> Unit = {},
    private val liveContext: LiveContextProvider = LiveContextProvider.Empty,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) : ScreenState {
    private val lock = Any()
    private val speechPolicy = SpeechPolicy(phrases)
    private val listeningPolicy = ListeningPolicy()
    private val progressPolicy = ProgressPolicy()
    private val pendingEvents = ArrayDeque<ConversationEvent>()

    private var turnSequence = 0L
    private var activeTurn: TurnTimeline? = null
    private var activeSpeech: SpeechBatch? = null
    private var visible: VisibleEntry? = null
    private var listening: ListeningWindow? = null
    private var pendingCall: PendingCall? = null
    private var driverSpeaking = false

    // --- ScreenState ---

    /**
     * The single visible card (AV-03): a visible system confirmation surface registered outside
     * the card window ([SystemConfirmationSurfaces], the automation-rule confirmation overlay in
     * `ConfirmOverlayManager`) takes precedence over the Stage's own card, so `ScreenState` always
     * reports it and [ScreenState.isIdleExpirySuspended] keeps the conversation alive while it is
     * visible. Merging here (rather than in a wrapper) keeps the contract when the Stage itself is
     * bound as the production `ScreenState` at P2-U4/P4-U2.
     */
    override fun visibleCard(): VisibleCard? = synchronized(lock) {
        SystemConfirmationSurfaces.visibleCard() ?: visible?.visible
    }

    override fun drainEvents(): List<ConversationEvent> = synchronized(lock) {
        if (pendingEvents.isEmpty()) return emptyList()
        val events = pendingEvents.toList()
        pendingEvents.clear()
        events
    }

    // --- Bridge inputs ---

    /** The driver's utterance was finalized by ASR: its line appears in the transcript now (Section 4.10). */
    fun onUserUtterance(text: String) {
        synchronized(lock) { isolated("transcript sink") { transcript.onUserLine(text) } }
    }

    /**
     * A live turn started (the bridge is about to call the engine): resets the turn timeline and
     * schedules the wait cue, one short phrase if nothing is audible after 2.5 s while a round or
     * tool runs. Typed turns get none; the "Wait cue" setting turns it off.
     *
     * A running turn's speech stops here, so a visible entity or info card that still awaited the
     * anchor's audio end starts its own countdown now and expires normally.
     *
     * Returns the token that identifies this turn; pass it to [onTurnOutput]. When the turn barges
     * in on speech or on a running turn, the bridge calls [interrupt] first so the interruption is
     * recorded as an event, and does not forward the interrupted turn's output afterwards.
     */
    fun onTurnStarted(origin: TurnOrigin): Long {
        synchronized(lock) {
            cancelListening()
            activeTurn?.let { abandonTurn(it, SurfaceDropReason.TURN_STARTED) }
            activeSpeech?.let(::stopActiveSpeech)
            startVisibleCountdown()
            val turn = TurnTimeline(++turnSequence)
            activeTurn = turn
            val delay = progressPolicy.waitCueDelay(origin, settings.waitCueEnabled())
            if (delay != null) turn.waitCueTimer = scheduler.schedule(delay) { onWaitCueDue(turn) }
            return turn.token
        }
    }

    /**
     * Applies one finished turn [output] to the timeline (Section 4.10): speaks its reply, failure
     * phrase or call announcement, stages its surfaces — plus [extraSurfaces], e.g. P2-U4's
     * confirmation cards built from `confirmationProposals` — at their anchors, starts the call
     * dial flow of `pendingDial`, and decides the listening window once the speech drains.
     *
     * Pass the [turnToken] [onTurnStarted] returned to bind the output to its turn: an output
     * whose token matches no awaiting turn (interrupted, superseded, or of a dead session) is
     * ignored for every outcome instead of cancelling or disturbing the new turn's timeline.
     * Without a token the output applies to the awaiting active turn, or to a fresh timeline when
     * no turn is awaiting.
     *
     * A [TurnOutcome.CANCELLED] output drops the turn's staged surfaces and keeps the visible
     * card. With cards off no card is presented: a list card's options (at most three) are spoken
     * instead and everything else is dropped. A typed turn is displayed only: nothing is spoken,
     * the length backstop is not applied and a started call queues no speech failure.
     *
     * Returns true when the output was applied to the awaiting turn; false when [turnToken]
     * matched no awaiting turn (the output was ignored as stale, so surfaces it staged were not
     * taken over).
     */
    fun onTurnOutput(
        output: TurnOutput,
        extraSurfaces: List<SurfaceRequest> = emptyList(),
        turnToken: Long? = null,
    ): Boolean {
        synchronized(lock) {
            val turn = resolveTurn(output, turnToken) ?: return false
            turn.awaitingOutput = false
            cancelWaitCue(turn)
            if (output.outcome == TurnOutcome.CANCELLED) {
                finishCancelledTurn(turn)
                return true
            }
            val messages = ArrayList<SpokenMessage>()
            val mainRole = prepareOutput(turn, output, extraSurfaces, messages)
            val pending = trackPendingCall(output)
            val spoken = output.origin != TurnOrigin.TYPED && messages.isNotEmpty()
            val announcePending = pending?.takeIf { mainRole == SpeechRole.CALL_ANNOUNCEMENT }
            if (spoken) turn.replyMessageIndex = if (mainRole == SpeechRole.REPLY) 0 else null
            val batch = if (spoken) startBatch(BatchRole.TURN, turn, messages, announcePending) else null
            if (batch == null) {
                finishDisplayedTurn(turn, messages, spoken && announcePending != null, pending)
                return true
            }
            // A synchronous speech double may have drained inside startBatch.
            if (!turn.done) armStallFallback(turn)
            startPendingCall(pending, announcePending, batch)
            return true
        }
    }

    /**
     * True while the post-reply listening window is open (Section 4.10): the microphone keeps
     * listening after the turn's speech drained and before the window timer or a card close ends
     * it. The bridge samples this when a voice utterance arrives to decide whether that answer
     * is a voice confirmation of an open proposal (Section 4.9).
     */
    fun isListeningWindowOpen(): Boolean = synchronized(lock) { listening != null }

    /**
     * Records [output] on [turn], plans its speech into [messages] and stages its surfaces plus
     * [extraSurfaces] at their anchors. Returns the role of the main message, or null when silent.
     */
    private fun prepareOutput(
        turn: TurnTimeline,
        output: TurnOutput,
        extraSurfaces: List<SurfaceRequest>,
        messages: MutableList<SpokenMessage>,
    ): SpeechRole? {
        turn.turnId = output.turnId
        turn.trace = output.trace
        turn.listeningHint = output.listening
        turn.closeAfterSpeech = output.endConversation || output.startedCall
        val language = settings.voiceLanguage()
        val plan = speechPolicy.plan(
            output = output,
            language = language,
            replyStyle = settings.replyStyle(),
            announceCalls = settings.announceCalls(),
            moving = isMoving(),
        )
        val mainRole = addMainMessage(plan, messages)
        val requests = if (output.outcome == TurnOutcome.FAILED) emptyList() else output.surfaces + extraSurfaces
        stageSurfaces(turn, requests, messages, language)
        return mainRole
    }

    /** Starts the call dial flow of [pending] once its announcement batch runs, or dials at once without one. */
    private fun startPendingCall(pending: PendingCall?, announcePending: PendingCall?, batch: SpeechBatch) {
        when {
            pending == null -> Unit
            announcePending != null -> armAnnouncement(pending, batch)
            else -> dialNow(pending)
        }
    }

    /**
     * Interrupts the current speech and turn timeline (Section 4.10): stops TTS, drops the turn's
     * staged surfaces, keeps the visible card (its countdown starts now when it awaited the
     * anchor's audio end) and, when the model's timeline was cut (a live turn or a turn's own
     * speech), queues `your reply was interrupted after: "<heard>"` with only the final-reply text
     * the driver actually heard. Stopping a pure app phrase (a button confirmation, the call
     * announcement of a card-button call) queues no reply-interrupted line. A pending call
     * announcement keeps its dial deadline.
     *
     * After this call the bridge must not forward the interrupted turn's output: the interruption
     * is already recorded and the turn's staged surfaces are already dropped.
     */
    fun interrupt(): InterruptResult {
        synchronized(lock) {
            val turn = activeTurn
            val batch = activeSpeech
            val heard = heardText(batch?.takeIf { it.role == BatchRole.TURN })
            val cutModelOutput = turn != null || batch?.role == BatchRole.TURN
            val interrupted = cutModelOutput || batch != null
            cancelListening()
            if (batch != null) stopActiveSpeech(batch)
            if (turn != null) {
                cancelTurnTimers(turn)
                dropStaged(turn, turn.staged.toList(), SurfaceDropReason.INTERRUPTED)
                turn.done = true
                if (activeTurn === turn) activeTurn = null
            }
            startVisibleCountdown()
            if (cutModelOutput) queueEvent(ConversationEvents.replyInterrupted(heard))
            return InterruptResult(interrupted, heard)
        }
    }

    /**
     * The driver dismissed the visible card (the close control or a Cancel button; Section 4.11):
     * hides it and, when [emitEvent] is true, queues `card kN (<kind>) closed by the driver`.
     *
     * P2-U4 passes false for a confirmation card whose proposal emits its own
     * `confirmation for <action> <name> cancelled` line. Returns the hidden card, or null when the
     * screen is clear.
     */
    fun closeByDriver(emitEvent: Boolean = true): VisibleCard? {
        synchronized(lock) {
            val entry = visible ?: return null
            val line = if (emitEvent) ConversationEvents.cardClosedByDriver(entry.card.id, entry.visible) else null
            hideVisible(entry, CardHideReason.CLOSED_BY_DRIVER, line)
            return entry.visible
        }
    }

    /**
     * A tap on a list row hid the list card (Section 4.11): picking is communicated by the
     * `<driver_pick>` turn itself, so no card event is queued and the new turn's listening window
     * replaces the current one. Returns false when [cardId] is not the visible card.
     */
    fun closeForPick(cardId: String): Boolean {
        synchronized(lock) {
            val entry = visible ?: return false
            if (entry.card.id != cardId) return false
            cancelListening()
            hideVisible(entry, CardHideReason.PICKED, null)
            return true
        }
    }

    /**
     * The driver confirmed a visible confirmation card (Section 4.9): the card closes as
     * confirmed, with no card event line of its own — the gate proposal is already CONFIRMED and
     * the confirm tap starts the call announcement or dial — and the next listening window
     * replaces the current one. Returns false when [cardId] is not the visible card.
     */
    fun closeConfirmed(cardId: String): Boolean {
        synchronized(lock) {
            val entry = visible ?: return false
            if (entry.card.id != cardId) return false
            cancelListening()
            hideVisible(entry, CardHideReason.CLOSED, null)
            return true
        }
    }

    /**
     * The voice session ended (Section 4.10): a visible list or confirmation closes with
     * `card kN (list|confirmation) closed: voice session ended`; an entity or info card expires
     * normally on its own timer, its countdown starting now when it still awaited the anchor's
     * audio end (speech stops here, so that audio end never arrives).
     */
    fun onSessionEnded() {
        synchronized(lock) {
            cancelListening()
            activeTurn?.let { abandonTurn(it, SurfaceDropReason.INTERRUPTED) }
            activeSpeech?.let(::stopActiveSpeech)
            val entry = visible ?: return
            val kind = entry.visible.kind
            if (isListOrConfirmation(kind)) {
                hideVisible(entry, CardHideReason.SESSION_ENDED, ConversationEvents.cardClosedSessionEnd(entry.card.id, kind))
            } else {
                startVisibleCountdown()
            }
        }
    }

    /**
     * The driver started or stopped speaking (ASR capture): the visible card's countdown ring
     * pauses while [active] is true and resumes with the remaining time afterwards (Section 4.10).
     */
    fun onDriverSpeaking(active: Boolean) {
        synchronized(lock) {
            if (driverSpeaking == active) return
            driverSpeaking = active
            val entry = visible ?: return
            val snapshot = entry.ttl.setPaused(active) ?: return
            if (visible === entry) isolated("card surface") { cardSurface.updateCountdown(entry.card.id, snapshot) }
        }
    }

    /**
     * Speaks a canned confirmation of a harness entity-card button that succeeded (Section 4.11):
     * P2-U4's CardActionRunner calls this after a Navigate or Add stop button ran. The caller
     * interrupts first for a tap during speech, so this never supersedes a turn's speech.
     */
    fun announceButtonConfirmation(confirmation: ButtonConfirmation) {
        synchronized(lock) {
            val language = settings.voiceLanguage()
            val text = when (confirmation) {
                is ButtonConfirmation.RouteStarted -> phrases.routeStarted(language, confirmation.minutes)
                ButtonConfirmation.StopAdded -> phrases.stopAdded(language)
            }
            if (text.isBlank()) return
            val message = SpokenMessage(SpeechRole.BUTTON_CONFIRMATION, text, text)
            if (startBatch(BatchRole.APP_PHRASE, null, listOf(message)) == null) {
                isolated("transcript sink") { transcript.onReplyLine(text) }
            }
        }
    }

    /**
     * Announces and places a call that started outside a turn (Section 4.9): P2-U4's
     * CardActionRunner calls this for a Call card button. With "Announce calls" on and an
     * [announcement], the Stage speaks `Calling {name}` and dials when the phrase ends or within
     * [AssistantBudgets.CALL_DIAL_DEADLINE_MS]; otherwise it dials at once.
     *
     * Caller obligations, as for [announceButtonConfirmation]: call [interrupt] first when the tap
     * lands during speech, so this never supersedes a turn's speech or its TURN_END surfaces. The
     * announcement is an app phrase outside any turn, so the Stage reports no [ListeningOutput]
     * for it: the caller closes the voice session once the announcement ends or the dial is placed.
     */
    fun announceCall(announcement: CallAnnouncement?, request: DialRequest) {
        synchronized(lock) {
            pendingCall?.cancelTimers()
            val pending = PendingCall(request, announcement)
            pendingCall = pending
            val text = if (settings.announceCalls() && announcement != null) {
                phrases.callAnnouncement(settings.voiceLanguage(), announcement)
            } else {
                null
            }
            if (text == null) {
                dialNow(pending)
                return
            }
            val message = SpokenMessage(SpeechRole.CALL_ANNOUNCEMENT, text, text)
            val batch = startBatch(BatchRole.APP_PHRASE, null, listOf(message), pending)
            if (batch == null) {
                isolated("transcript sink") { transcript.onReplyLine(text) }
                queueEvent(StageEvents.callAnnouncementFailed(announcementName(pending), REASON_SPEECH_UNAVAILABLE))
                dialNow(pending)
                return
            }
            armAnnouncement(pending, batch)
        }
    }

    /**
     * Reports the outcome of [callDialer]'s [DialRequest] (Section 4.9): a failed or denied dial
     * queues `call to <name> failed: <reason>` for the next turn; a placed call or an opened dial
     * screen needs nothing.
     */
    fun onDialOutcome(request: DialRequest, outcome: DialOutcome) {
        val reason = when (outcome) {
            DialOutcome.CallPlaced, DialOutcome.DialOpened -> return
            DialOutcome.PermissionDenied -> REASON_PERMISSION_DENIED
            DialOutcome.Failed -> REASON_DIAL_FAILED
        }
        synchronized(lock) { queueEvent(StageEvents.callFailed(request, reason)) }
    }

    // --- Turn timeline ---

    /**
     * The timeline [output] belongs to, or null when the output must be ignored.
     *
     * A non-null [turnToken] binds the output to the awaiting active turn [onTurnStarted] created
     * with that token; any other case is stale (interrupted, superseded, or of a dead session) and
     * is ignored for every outcome with a debug log, leaving the replacement turn and the visible
     * card untouched. Without a token the output applies to the awaiting active turn, or to a
     * fresh timeline when no turn is awaiting.
     */
    private fun resolveTurn(output: TurnOutput, turnToken: Long?): TurnTimeline? {
        val current = activeTurn
        if (turnToken != null) {
            if (current != null && current.token == turnToken && current.awaitingOutput) return current
            Log.d(TAG, "ignored ${output.outcome.name} output of a stale turn token=$turnToken")
            return null
        }
        if (current != null && current.awaitingOutput) return current
        current?.let { abandonTurn(it, SurfaceDropReason.TURN_STARTED) }
        val created = TurnTimeline(++turnSequence)
        activeTurn = created
        Log.d(TAG, "turn output applied without onTurnStarted: ${output.origin.name}")
        return created
    }

    private fun addMainMessage(plan: TurnSpeechPlan, messages: MutableList<SpokenMessage>): SpeechRole? {
        val message = when (plan) {
            is TurnSpeechPlan.Reply -> SpokenMessage(SpeechRole.REPLY, plan.reply.spoken, plan.reply.displayed)
            is TurnSpeechPlan.Failure -> SpokenMessage(SpeechRole.FAILURE, plan.phrase, plan.phrase)
            is TurnSpeechPlan.CallAnnouncement -> SpokenMessage(SpeechRole.CALL_ANNOUNCEMENT, plan.phrase, plan.phrase)
            TurnSpeechPlan.Silent -> return null
        }
        messages += message
        return message.role
    }

    private fun stageSurfaces(
        turn: TurnTimeline,
        requests: List<SurfaceRequest>,
        messages: MutableList<SpokenMessage>,
        language: VoiceLanguage,
    ) {
        val cardsEnabled = settings.cardsEnabled()
        requests.forEachIndexed { order, request ->
            when (request) {
                is SurfaceRequest.Show -> if (cardsEnabled) {
                    turn.staged += StagedSurface.Show(request.card, request.anchor, request.isDefault, order)
                } else {
                    dropForCardsOff(turn, request.card, messages, language)
                }
                is SurfaceRequest.Close -> if (cardsEnabled) turn.staged += StagedSurface.Close(request.anchor, order)
            }
        }
    }

    private fun dropForCardsOff(
        turn: TurnTimeline,
        card: CardSpec,
        messages: MutableList<SpokenMessage>,
        language: VoiceLanguage,
    ) {
        turn.trace?.cardHidden(card.id, SurfaceDropReason.CARDS_OFF.wire, clock())
        emit(SurfaceEvent.Dropped(card, SurfaceDropReason.CARDS_OFF, wallClock()))
        if (card !is ListCard) return
        val labels = card.rows.sortedBy { it.ordinal }.take(MAX_SPOKEN_OPTIONS).map { it.label }
        val phrase = phrases.listOptions(language, card.title, labels)
        messages += SpokenMessage(SpeechRole.SPOKEN_LIST, phrase, phrase)
    }

    private fun trackPendingCall(output: TurnOutput): PendingCall? {
        val dial = output.pendingDial ?: return null
        pendingCall?.cancelTimers()
        val pending = PendingCall(dial, output.callAnnouncement)
        pendingCall = pending
        return pending
    }

    private fun finishCancelledTurn(turn: TurnTimeline) {
        cancelTurnTimers(turn)
        dropStaged(turn, turn.staged.toList(), SurfaceDropReason.INTERRUPTED)
        activeSpeech?.takeIf { it.turn === turn }?.let(::stopActiveSpeech)
        turn.done = true
        if (activeTurn === turn) activeTurn = null
    }

    private fun finishDisplayedTurn(
        turn: TurnTimeline,
        messages: List<SpokenMessage>,
        announceFailed: Boolean,
        pending: PendingCall?,
    ) {
        messages.forEach { message -> isolated("transcript sink") { transcript.onReplyLine(message.displayed) } }
        fireStaged(turn, turn.staged.toList(), countdownAtShow = true)
        if (pending != null) {
            if (announceFailed) {
                queueEvent(StageEvents.callAnnouncementFailed(announcementName(pending), REASON_SPEECH_UNAVAILABLE))
            }
            dialNow(pending)
        }
        openListening(turn)
        finishTurn(turn)
    }

    private fun finishTurn(turn: TurnTimeline) {
        turn.done = true
        cancelTurnTimers(turn)
        if (activeTurn === turn) activeTurn = null
        if (activeSpeech?.turn === turn) activeSpeech = null
    }

    private fun abandonTurn(turn: TurnTimeline, reason: SurfaceDropReason) {
        cancelTurnTimers(turn)
        dropStaged(turn, turn.staged.toList(), reason)
        turn.done = true
        if (activeTurn === turn) activeTurn = null
    }

    private fun cancelWaitCue(turn: TurnTimeline) {
        turn.waitCueTimer?.cancel()
        turn.waitCueTimer = null
    }

    private fun cancelTurnTimers(turn: TurnTimeline) {
        turn.waitCueTimer?.cancel()
        turn.waitCueTimer = null
        turn.stallTimer?.cancel()
        turn.stallTimer = null
    }

    private fun onWaitCueDue(turn: TurnTimeline) {
        synchronized(lock) {
            turn.waitCueTimer = null
            if (activeTurn !== turn || !turn.awaitingOutput) return
            if (turn.waitCuePlayed || activeSpeech != null) return
            turn.waitCuePlayed = true
            val text = phrases.waitCue(settings.voiceLanguage())
            val message = SpokenMessage(SpeechRole.WAIT_CUE, text, text)
            startBatch(BatchRole.WAIT_CUE, null, listOf(message))
        }
    }

    private fun armStallFallback(turn: TurnTimeline) {
        turn.stallTimer?.cancel()
        turn.stallTimer = scheduler.schedule(progressPolicy.stallFallbackDelay()) {
            synchronized(lock) { onStallFallback(turn) }
        }
    }

    private fun onStallFallback(turn: TurnTimeline) {
        turn.stallTimer = null
        if (activeTurn !== turn || turn.done || turn.replyMessageIndex == null) return
        val due = turn.staged.filter { it.anchor != SurfaceAnchor.TURN_END }
        fireStaged(turn, due, countdownAtShow = true)
    }

    // --- Speech ---

    private fun startBatch(
        role: BatchRole,
        turn: TurnTimeline?,
        messages: List<SpokenMessage>,
        pending: PendingCall? = null,
    ): SpeechBatch? {
        if (messages.isEmpty()) return null
        activeSpeech = null
        val batch = SpeechBatch(role, turn, messages)
        // The pending call is bound before speech.start: a listener may report a callback synchronously.
        pending?.let { call ->
            call.batch = batch
            call.announcementIndex = messages.indexOfFirst { message -> message.role == SpeechRole.CALL_ANNOUNCEMENT }
        }
        activeSpeech = batch
        val handle = isolated("speech start") { speech.start(listenerFor(batch)) }
        if (handle == null) {
            activeSpeech = null
            pending?.let { call ->
                call.batch = null
                call.announcementIndex = null
            }
            return null
        }
        val trace = turn?.trace
        messages.forEachIndexed { index, message ->
            trace?.messageEnqueued(messageId(index), message.spoken.length, clock())
            isolated("speech enqueue") { handle.enqueue(message.spoken) }
            if (index < messages.lastIndex) isolated("speech message boundary") { handle.endMessage() }
        }
        isolated("speech finish") { handle.finish() }
        return batch
    }

    private fun listenerFor(batch: SpeechBatch): SpeechEventListener = object : SpeechEventListener {
        override fun onMessageAudioStart(id: Int) = handleAudioStart(batch, id)

        override fun onMessageAudioEnd(id: Int) = handleAudioEnd(batch, id)

        override fun onDrained() = handleDrained(batch)
    }

    private fun handleAudioStart(batch: SpeechBatch, index: Int) {
        synchronized(lock) {
            if (activeSpeech !== batch || index !in batch.messages.indices || batch.started[index]) return
            batch.started[index] = true
            val now = clock()
            val message = batch.messages[index]
            batch.turn?.trace?.messageAudioStarted(messageId(index), now)
            isolated("transcript sink") { transcript.onReplyLine(message.displayed) }
            val pending = pendingCall
            if (pending != null && pending.batch === batch && pending.announcementIndex == index) {
                pending.announcementStarted = true
                pending.enqueueDeadline?.cancel()
                pending.enqueueDeadline = null
                armAudioDeadline(pending)
            }
            val turn = batch.turn
            if (batch.role == BatchRole.TURN && turn != null && turn.replyMessageIndex == index) {
                fireStaged(turn, turn.staged.filter { it.anchor != SurfaceAnchor.TURN_END }, countdownAtShow = false)
            }
        }
    }

    private fun handleAudioEnd(batch: SpeechBatch, index: Int) {
        synchronized(lock) {
            if (activeSpeech !== batch || index !in batch.messages.indices || batch.ended[index]) return
            batch.ended[index] = true
            val now = clock()
            batch.turn?.trace?.messageAudioEnded(messageId(index), now)
            val pending = pendingCall
            if (pending != null && pending.batch === batch && pending.announcementIndex == index) dialNow(pending)
            val turn = batch.turn
            if (batch.role == BatchRole.TURN && turn != null && turn.replyMessageIndex == index) startVisibleCountdown()
        }
    }

    private fun handleDrained(batch: SpeechBatch) {
        synchronized(lock) {
            if (activeSpeech !== batch || batch.drained) return
            batch.drained = true
            activeSpeech = null
            val pending = pendingCall?.takeIf { it.batch === batch }
            if (pending != null && !pending.dialed) {
                if (!pending.announcementStarted) {
                    queueEvent(StageEvents.callAnnouncementFailed(announcementName(pending), REASON_AUDIO_DID_NOT_START))
                }
                dialNow(pending)
            }
            // An app-phrase batch has no turn: no listening output is derived from it (the caller
            // closes the session after a card-button call).
            val turn = batch.turn
            if (batch.role != BatchRole.TURN || turn == null || turn.done) return
            fireStaged(turn, turn.staged.toList(), countdownAtShow = true)
            // A card whose anchor audio started must have its ring running once the queue drained.
            startVisibleCountdown()
            openListening(turn)
            finishTurn(turn)
        }
    }

    private fun stopActiveSpeech(batch: SpeechBatch) {
        if (activeSpeech === batch) activeSpeech = null
        isolated("speech stop") { speech.stop() }
    }

    /** The model text the driver actually heard: only started [SpeechRole.REPLY] messages of [batch]. */
    private fun heardText(batch: SpeechBatch?): String {
        if (batch == null) return ""
        return batch.messages
            .filterIndexed { index, message -> message.role == SpeechRole.REPLY && batch.started[index] }
            .joinToString(" ") { it.spoken }
    }

    private fun messageId(index: Int): String = "msg$index"

    private fun queueEvent(text: String) {
        pendingEvents.addLast(ConversationEvent.of(text, wallClock()))
    }

    /** Runs a sink or observer call, logging a failure instead of letting it break the timeline. */
    private inline fun <T> isolated(what: String, block: () -> T): T? =
        runCatching(block).onFailure { error -> Log.w(TAG, "$what failed", error) }.getOrNull()

    // --- Surfaces and card time ---

    private fun fireStaged(turn: TurnTimeline, due: List<StagedSurface>, countdownAtShow: Boolean) {
        if (due.isEmpty()) return
        due.forEach { turn.staged.remove(it) }
        val lastShow = due.indexOfLast { it is StagedSurface.Show }
        due.forEachIndexed { position, surface ->
            when (surface) {
                is StagedSurface.Show ->
                    if (position == lastShow) present(turn, surface, countdownAtShow) else dropStaged(turn, surface)
                is StagedSurface.Close -> visible?.let { hideVisible(it, CardHideReason.CLOSED, null) }
            }
        }
    }

    private fun present(turn: TurnTimeline, surface: StagedSurface.Show, countdownAtShow: Boolean) {
        val card = surface.card
        val previous = visible
        if (previous != null) hideVisible(previous, CardHideReason.REPLACED, null)
        val visibleCard = SurfaceMapper.visibleCard(card)
        val ttlMs = settings.cardTtlMs(isListOrConfirmation(card.kind))
        val ttl = CardTtl(ttlMs, clock, scheduler) { onCardExpired(it) }
        if (driverSpeaking) ttl.setPaused(true)
        if (countdownAtShow) ttl.startCounting()
        visible = VisibleEntry(card, visibleCard, turn.trace, ttl)
        turn.trace?.cardShown(card.id, card.kind, previous?.card?.id, clock())
        isolated("card surface") { cardSurface.showCard(card, ttl.snapshot()) }
        emit(SurfaceEvent.Shown(card, visibleCard, turn.turnId, previous?.card?.id, wallClock(), surface.isDefault))
        afterCardShown(card.kind)
    }

    private fun hideVisible(entry: VisibleEntry, reason: CardHideReason, eventLine: String?) {
        if (visible === entry) visible = null
        entry.ttl.cancel()
        entry.trace?.cardHidden(entry.card.id, reason.wire, clock())
        isolated("card surface") { cardSurface.hideCard(entry.card.id, reason) }
        emit(SurfaceEvent.Hidden(entry.card, entry.visible, reason, wallClock()))
        if (eventLine != null) queueEvent(eventLine)
        if (reason != CardHideReason.REPLACED) afterCardHidden(entry.visible.kind)
    }

    private fun dropStaged(turn: TurnTimeline, due: List<StagedSurface>, reason: SurfaceDropReason) {
        if (due.isEmpty()) return
        due.forEach { turn.staged.remove(it) }
        val now = clock()
        due.forEach { surface ->
            val card = (surface as? StagedSurface.Show)?.card ?: return@forEach
            turn.trace?.cardHidden(card.id, reason.wire, now)
            emit(SurfaceEvent.Dropped(card, reason, wallClock()))
        }
    }

    private fun dropStaged(turn: TurnTimeline, surface: StagedSurface.Show) {
        dropStaged(turn, listOf(surface), SurfaceDropReason.SUPERSEDED)
    }

    private fun onCardExpired(ttl: CardTtl) {
        synchronized(lock) {
            val entry = visible?.takeIf { it.ttl === ttl } ?: return
            val kind = entry.visible.kind
            val line = if (isListOrConfirmation(kind)) ConversationEvents.cardExpired(entry.card.id, kind) else null
            hideVisible(entry, CardHideReason.EXPIRED, line)
        }
    }

    private fun startVisibleCountdown() {
        val entry = visible ?: return
        val snapshot = entry.ttl.startCounting() ?: return
        isolated("card surface") { cardSurface.updateCountdown(entry.card.id, snapshot) }
    }

    private fun afterCardHidden(kind: VisibleCardKind) {
        if (listening?.mode == ListeningMode.CARD && isListOrConfirmation(kind)) closeListening()
    }

    private fun afterCardShown(kind: VisibleCardKind) {
        if (listening?.mode == ListeningMode.CARD && !isListOrConfirmation(kind)) closeListening()
    }

    private fun emit(event: SurfaceEvent) {
        isolated("surface event observer") { onSurfaceEvent(event) }
    }

    // --- Listening ---

    private fun openListening(turn: TurnTimeline) {
        cancelListening()
        val hint = if (turn.closeAfterSpeech) {
            ListeningHint.CLOSE_AFTER_SPEECH
        } else {
            turn.listeningHint ?: ListeningHint.STATEMENT
        }
        when (val plan = listeningPolicy.plan(hint, visible?.visible?.kind, settings.followUpSeconds())) {
            ListeningPlan.Close -> reportListening(ListeningOutput.Close)
            is ListeningPlan.Listen -> {
                val window = ListeningWindow(plan.mode)
                listening = window
                window.timer = scheduler.schedule(plan.windowMs) {
                    synchronized(lock) { if (listening === window) closeListening() }
                }
                reportListening(ListeningOutput.Listen(plan.mode, plan.windowMs))
            }
        }
    }

    private fun closeListening() {
        val window = listening ?: return
        listening = null
        window.timer?.cancel()
        reportListening(ListeningOutput.Close)
    }

    private fun cancelListening() {
        listening?.timer?.cancel()
        listening = null
    }

    private fun reportListening(output: ListeningOutput) {
        isolated("listening output sink") { listeningOutput.onListeningOutput(output) }
    }

    // --- Call announcement and dial ---

    private fun armAnnouncement(pending: PendingCall, batch: SpeechBatch) {
        // The pending call is bound to the batch before speech starts: nothing to arm when the
        // batch already drained (synchronous speech double) or was superseded.
        if (pending.dialed || pending.batch !== batch) return
        pending.enqueueDeadline?.cancel()
        pending.enqueueDeadline = scheduler.schedule(AssistantBudgets.CALL_DIAL_DEADLINE_MS) {
            synchronized(lock) { onAnnouncementStalled(pending) }
        }
    }

    private fun onAnnouncementStalled(pending: PendingCall) {
        pending.enqueueDeadline = null
        if (pending.dialed || pending.announcementStarted) return
        queueEvent(StageEvents.callAnnouncementFailed(announcementName(pending), REASON_AUDIO_DID_NOT_START))
        dialNow(pending)
    }

    private fun armAudioDeadline(pending: PendingCall) {
        pending.audioDeadline?.cancel()
        pending.audioDeadline = scheduler.schedule(AssistantBudgets.CALL_DIAL_DEADLINE_MS) {
            synchronized(lock) { dialNow(pending) }
        }
    }

    private fun dialNow(pending: PendingCall) {
        if (pending.dialed) return
        pending.dialed = true
        pending.cancelTimers()
        if (pendingCall === pending) pendingCall = null
        val attempt = isolated("call dialer") { callDialer.dial(pending.request) }
        if (attempt == null) queueEvent(StageEvents.callFailed(pending.request, REASON_DIAL_FAILED))
    }

    private fun announcementName(pending: PendingCall): String = pending.announcement?.name ?: pending.request.name

    private fun isMoving(): Boolean = (isolated("live context") { liveContext.current() }?.movingKmh ?: 0) > 0

    private fun isListOrConfirmation(kind: VisibleCardKind): Boolean =
        kind == VisibleCardKind.LIST || kind == VisibleCardKind.CONFIRMATION

    private companion object {
        const val TAG = "AssistantStage"
        const val MAX_SPOKEN_OPTIONS = 3
        const val REASON_SPEECH_UNAVAILABLE = "speech unavailable"
        const val REASON_AUDIO_DID_NOT_START = "audio did not start"
        const val REASON_PERMISSION_DENIED = "permission denied"
        const val REASON_DIAL_FAILED = "dial failed"
    }
}
