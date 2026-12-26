package com.bydmate.app.assistant.stage

import android.util.Log
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.assistant.cards.MessageCardLine
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.ScreenState
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.SystemConfirmationSurfaces
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardCloser
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.core.VisibleStrip
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.safety.ProposalRegistry
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage

/** Outcome of asking the Stage to speak a message read-out (MSG-15, SET-12). */
enum class MessageReadOutStart {
    /** The read-out was queued for speech. */
    STARTED,

    /** Speech is unavailable (TTS off or no speech engine), so nothing was queued. */
    SPEECH_UNAVAILABLE,

    /** The offline voice is forced but its local voice is not available, so nothing was queued. */
    OFFLINE_VOICE_MISSING,
}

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
 * [onDriverSpeaking], [announceButtonConfirmation], [announceCall] and [onDialOutcome]. A model
 * reply that reached the driver (audio started, or the turn was displayed only) is reported
 * through the [onReplyPresented] observer. Every delay goes through [StageScheduler] and every
 * reading through [clock] (monotonic) or [wallClock] (epoch), so tests run the timelines on
 * virtual time.
 *
 * A card exists in two steps: [CardSurface.showCard] stages a pending candidate, and the card
 * becomes the confirmed visible card only when the surface reports [CardSurfaceEvent.Attached]
 * through its callback. A refused or failed show drops the candidate (`not_shown`) and leaves
 * the previous visible card and its countdown in place; a surface dismissal hides the visible
 * card as [CardHideReason.SURFACE_DISMISSED]. The candidate's countdown starts, pauses and
 * expires like the visible card's.
 *
 * Thread-safe: the bridge, the speech listener, the scheduler and the card surface callback call
 * in from different threads and every state change is guarded by one lock. The sinks and the
 * [onSurfaceEvent] and [onReplyPresented] observers are called while the Stage holds that lock,
 * on the bridge's, the scheduler's, the speech listener's or the surface callback's thread (card
 * surface, speech, transcript, listening output, dialer, surface events, reply presentations):
 * they must not block and must not call back into the Stage.
 * The Stage never waits on the main thread; a surface callback re-enters the lock briefly
 * (reentrantly when a main-thread `showCard` reports [CardSurfaceEvent.Attached] synchronously).
 *
 * Optional transcript hooks (item 1): [onReplySpoken] receives each turn-output
 * reply message's TTS text as its audio starts (only turn-bound TURN batches, not wait cues or
 * app phrases; the [TranscriptSink] keeps receiving the displayed line), [onReplyDisplayed]
 * receives the displayed text of the same turn-bound messages (at audio start, or at display
 * time on the typed / TTS-off path, never for wait cues or app phrases), and [onStageTrace]
 * receives the turn's session id and `TurnTrace` when the turn drains or finishes (or is
 * abandoned or interrupted), so the transcript can store its Stage events and audio timings.
 * All default to no-ops and run isolated from the timeline.
 *
 * Ordering contract for the bridge: [onTurnStarted] returns a token identifying the turn; pass it
 * to [onTurnOutput]. An output whose token matches no awaiting turn (interrupted, superseded by a
 * newer [onTurnStarted], or of a dead session) is ignored for every outcome instead of disturbing
 * the current turn. After [interrupt] the interrupted turn is already accounted for, so do not
 * forward its output at all.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one method per bridge/ScreenState interaction, one lock for the whole timeline; the ports are the constructor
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
    private val onReplyPresented: (ReplyPresentation) -> Unit = {},
    private val onReplySpoken: (String) -> Unit = {},
    private val onStageTrace: (String, TurnTrace) -> Unit = { _, _ -> },
    private val onReplyDisplayed: (String) -> Unit = {},
    // Notification-strip seam (Section 4.12): true while a call is active (ringing or in a call),
    // which holds the strip chime and disables Play. Defaults to the process-wide call probe
    // (updated by CallStatePort from app launch) or the strip's own signal; a test or a call
    // state port can override it.
    private val callActive: () -> Boolean = {
        CallActivityProbe.active() || StripCallSignals.isCallActive()
    },
) : ScreenState, VisibleCardCloser {
    private val lock = Any()
    private val speechPolicy = SpeechPolicy(phrases)
    private val listeningPolicy = ListeningPolicy()
    private val progressPolicy = ProgressPolicy()
    private val pendingEvents = ArrayDeque<ConversationEvent>()
    private val turnSessions = LinkedHashMap<Long, String>()

    private var turnSequence = 0L
    private var activeTurn: TurnTimeline? = null
    private var activeSpeech: SpeechBatch? = null
    private var deferredTurnAfterPhrase: TurnTimeline? = null

    /** App phrases waiting for a call, a question or other speech to end; spoken oldest first. */
    private val heldPhrases = ArrayDeque<HeldPhrase>()
    private var heldPhraseTimer: StageTimer? = null

    /** Until this [clock] instant a call just dialled may not show as a call yet. */
    private var dialSettlesAtMs = 0L

    /** A listening close that waits for the app phrase being spoken. */
    private var closeAfterPhrase = false

    /** The bridge's session close that waits for the app phrase being spoken. */
    private var sessionCloseAfterPhrase: (() -> Unit)? = null

    /** Speech callbacks collected under [lock]; [locked] runs them after releasing it. */
    private val pendingCallbacks = ArrayList<() -> Unit>()

    /** Interruption callbacks of read-outs that did not drain yet, keyed by their batch. */
    private val readOutInterruptedCallbacks = HashMap<SpeechBatch, () -> Unit>()

    @Volatile
    private var messagePlayInterrupt: (() -> Unit)? = null

    @Volatile
    private var listeningRestarted: ((windowMs: Long) -> Unit)? = null

    private var visible: VisibleEntry? = null
    private var pendingShow: PendingShow? = null
    private var showSequence = 0L
    private var messageCardSequence = 0L
    private val questionUnavailableListeners = mutableListOf<() -> Unit>()
    private val questionWindowClosedListeners = mutableListOf<() -> Unit>()

    private var listening: ListeningWindow? = null
    private var watchedHeldCard: CardTtl? = null
    private var heldCardTimer: StageTimer? = null
    private var pendingCall: PendingCall? = null

    /** Recorded and spoken wording of the next message question of a turn. */
    private var messageWording: Pair<String, String>? = null
    private var driverSpeaking = false

    // --- ScreenState ---

    /**
     * The single visible card (AV-03): a visible system confirmation surface registered outside
     * the card window ([SystemConfirmationSurfaces], the automation-rule confirmation overlay in
     * `ConfirmOverlayManager`) takes precedence over the Stage's own card, so `ScreenState` always
     * reports it and [ScreenState.isIdleExpirySuspended] keeps the conversation alive while it is
     * visible. Merging here (rather than in a wrapper) keeps the contract when the Stage itself is
     * bound as the production `ScreenState` at P2-U4/P4-U2.
     *
     * The notification strip is never reported here: it is reported separately through
     * [visibleStrip], so strip content cannot reach the compaction digest or the persisted
     * session transcript that read this card (AV-16, Section 4.10 items 16 and 18).
     */
    override fun visibleCard(): VisibleCard? = synchronized(lock) {
        SystemConfirmationSurfaces.visibleCard() ?: visible?.visible
    }

    /**
     * The notification strip entry on screen (Section 4.10 item 10), or null when no strip is
     * shown. Kept apart from [visibleCard]; `ContextAssembler` renders it beside the card
     * (P8-U4), with the sender and the ref only.
     */
    override fun visibleStrip(): VisibleStrip? = StripSurfaces.visibleStrip()

    /**
     * Dialogue holds the notification strip consults (Sections 4.6.3, 4.12):
     * - it waits while a list or confirmation card is on screen (Stage card, pending candidate or
     *   system confirmation surface);
     * - the chime is held while the assistant speaks or a call is active ([callActive] or a call
     *   being announced/dialled);
     * - Play is disabled while a call is active or TTS is off.
     */
    val stripGate: StripGate = object : StripGate {
        override fun isWaitingForDialogue(): Boolean = synchronized(lock) { dialogueSurfaceVisible() }
        override fun isChimeHeld(): Boolean = synchronized(lock) { activeSpeech != null || callInProgress() }
        override fun isPlayDisabled(): Boolean = synchronized(lock) { callInProgress() || !settings.ttsEnabled() }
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
     * anchor's audio end starts its own countdown now and expires normally. An open listening
     * window of the previous turn is cancelled through the listening sink
     * ([ListeningOutput.Cancel]), so the voice session does not close on its old timer.
     *
     * Returns the token that identifies this turn; pass it to [onTurnOutput]. When the turn barges
     * in on speech or on a running turn, the bridge calls [interrupt] first so the interruption is
     * recorded as an event, and does not forward the interrupted turn's output afterwards.
     */
    fun onTurnStarted(origin: TurnOrigin): Long {
        val token = locked {
            cancelListening()
            closeAfterPhrase = false
            sessionCloseAfterPhrase = null
            activeTurn?.let { abandonTurn(it, SurfaceDropReason.TURN_STARTED) }
            activeSpeech?.let { batch ->
                // A proactive turn is the app's own doing, so it may not swallow a write result.
                if (origin == TurnOrigin.SYSTEM) holdAgain(batch)
                stopActiveSpeech(batch)
            }
            startVisibleCountdown()
            val turn = TurnTimeline(++turnSequence)
            turn.holdsCardClock = origin != TurnOrigin.SYSTEM
            activeTurn = turn
            syncCardPause()
            // Proactive SYSTEM speech gets no "One moment" wait cue (Section 4.8.5): it is spoken
            // as the driver hears it, and a wait cue would contradict a template pause.
            val delay = if (origin == TurnOrigin.SYSTEM) {
                null
            } else {
                progressPolicy.waitCueDelay(origin, settings.waitCueEnabled())
            }
            if (delay != null) turn.waitCueTimer = scheduler.schedule(delay) { onWaitCueDue(turn) }
            turn.token
        }
        return token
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
     * instead and everything else is dropped. A typed turn is displayed only: nothing is spoken
     * and the length backstop is not applied. A started call from a displayed turn (typed, or
     * speech unavailable) dials at once without queuing `call announcement failed`: that event
     * is reserved for an announcement whose audio stalled.
     *
     * A voice turn whose reply is only displayed (TTS off) keeps the session open for a reading
     * dwell, clamp(2 s + 50 ms per character, 4 s, 12 s), or for the follow-up window when that
     * is longer; a typed turn or a started call gets none.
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
        locked {
            val turn = resolveTurn(output, turnToken) ?: return false
            turnSessions[turn.token] = output.sessionId
            if (turnSessions.size > MAX_TURN_SESSIONS) turnSessions.remove(turnSessions.keys.first())
            turn.trace = output.trace
            turn.awaitingOutput = false
            syncCardPause()
            turn.isTyped = output.origin == TurnOrigin.TYPED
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
            val batch = if (spoken) startTurnBatch(turn, messages, announcePending) else null
            if (batch == null) {
                val readOnly = output.origin != TurnOrigin.TYPED && pending == null
                finishDisplayedTurn(turn, messages, pending, readOnly)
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
     * is a voice confirmation of an open proposal (Section 4.9). A reading hold that only delays
     * the session close ([ListeningWindow.closeOnly]) is not an open window.
     */
    fun isListeningWindowOpen(): Boolean = synchronized(lock) { listening?.closeOnly == false }

    /**
     * Drops the open listening window without reporting [ListeningOutput.Cancel], for a window
     * the voice layer no longer holds: an offline command claimed the utterance (the voice layer
     * dropped its own window and arms the command's follow-up itself; the Stage's old timer
     * would otherwise close the session inside that follow-up), or the voice layer could not
     * open a session for the window.
     */
    fun dropListeningWindow() {
        locked {
            val dropped = listening
            cancelListening(report = false)
            if (dropped != null && !dropped.closeOnly && dropped.mode == ListeningMode.QUESTION) {
                questionUnavailableListeners.toList().forEach { listener ->
                    isolated("question unavailable listener") { listener() }
                }
            }
            // A question nobody can answer no longer holds phrases back. A follow-up window is
            // dropped for an offline command, which is about to speak itself.
            if (dropped?.mode != ListeningMode.FOLLOW_UP) flushHeld()
        }
    }

    /**
     * Registers [listener] for a QUESTION listening window dropped because the voice layer could
     * not open a session (`VoiceSessionPort.openSession` returned false, Section 4.8.5), so the
     * initiative can record `no_listen`. Called under the Stage lock: the listener must return
     * quickly and must not call back into the Stage.
     */
    fun addQuestionUnavailableListener(listener: () -> Unit) {
        synchronized(lock) { questionUnavailableListeners += listener }
    }

    /** Removes a listener registered with [addQuestionUnavailableListener]. */
    fun removeQuestionUnavailableListener(listener: () -> Unit) {
        synchronized(lock) { questionUnavailableListeners -= listener }
    }

    /**
     * Registers [listener] for a QUESTION listening window closed normally (timer, barge-in or a
     * new turn), so the initiative engine clears its open question. Not called when the window is
     * replaced by another turn plan or dropped because no voice session could be opened (that
     * path reports to [addQuestionUnavailableListener] instead). Called under the Stage lock:
     * the listener must return quickly and must not call back into the Stage.
     */
    fun addQuestionWindowClosedListener(listener: () -> Unit) {
        synchronized(lock) { questionWindowClosedListeners += listener }
    }

    /** Removes a listener registered with [addQuestionWindowClosedListener]. */
    fun removeQuestionWindowClosedListener(listener: () -> Unit) {
        synchronized(lock) { questionWindowClosedListeners -= listener }
    }

    /**
     * Sets [listener] for an open listening window whose timer restarted in full because the
     * driver stopped speaking: the window now ends `windowMs` from now, later than the
     * [ListeningOutput.Listen] that opened it said; `windowMs` is shorter than the full window
     * when a question window is near its cap. Called under the Stage lock: the listener
     * must return quickly and must not call back into the Stage.
     */
    fun setListeningRestartedListener(listener: (windowMs: Long) -> Unit) {
        listeningRestarted = listener
    }

    /** True while a speech batch (announcement, reply or card read-out) still has audio queued. */
    fun isSpeaking(): Boolean = synchronized(lock) { activeSpeech != null }

    /** True while the running speech says [text], as its only text or as one of its messages. */
    fun isSpeakingPhrase(text: String): Boolean =
        synchronized(lock) { activeSpeech?.messages?.any { it.spoken == text } == true }

    /**
     * True while the assistant prompt is active: a speech batch (question, reply, announcement or
     * read-out) or a listening window is open (plan SET-07/CLL-18). The voice bridge takes the
     * short "be quiet" words only then; idle single media words reach the agent as a normal turn.
     */
    fun isPromptActive(): Boolean = synchronized(lock) { activeSpeech != null || listening != null }

    /**
     * True while the conversation idle timer must not expire: a visible list/confirmation card,
     * a call in progress (ringing or active, Section 4.10 item 12), or a visible card the driver
     * held: its buttons name entity refs of this conversation, which a new one would reuse.
     */
    override fun isIdleExpirySuspended(): Boolean =
        super<ScreenState>.isIdleExpirySuspended() ||
            synchronized(lock) { callInProgress() || visible?.ttl?.wasHeld == true }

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
     * Registers the handler that interrupts a running turn before a strip Play read-out starts
     * (MSG-03). Null restores the Stage-only [interrupt].
     */
    fun setMessagePlayInterrupt(handler: (() -> Unit)?) {
        messagePlayInterrupt = handler
    }

    /**
     * Stops the running turn or speech for a strip Play read-out (MSG-03) through the registered
     * bridge handler; without one only the Stage timeline is interrupted.
     */
    fun interruptForMessagePlay() {
        val handler = messagePlayInterrupt
        if (handler != null) {
            isolated("message play interrupt") { handler() }
        } else {
            interrupt()
        }
    }

    /**
     * Stops an active message read-out phrase that is still speaking (messages switched off or
     * link content cleared, plan D-1/MSG-02). Returns false when no read-out is speaking. The
     * read-out's `onDrained` never runs, so its messages stay unread (MSG-03); its interrupted
     * callback runs instead so an in-flight auto-read clears its state and can run again.
     */
    fun stopMessageReadOut(): Boolean = locked {
        val batch = activeSpeech?.takeIf { it.readOut }
        if (batch != null) stopActiveSpeech(batch)
        batch != null
    }

    /**
     * Ends the current speech after the voice engine dropped its queue by itself (a voice or
     * engine change), so the queue will never drain. A turn that still awaits its output keeps
     * running and speaks with the new voice; otherwise this is [interrupt], after which the next
     * waiting phrase is spoken or the voice session is closed. A message read-out reports
     * [MessageReadOutResult.INTERRUPTED_BY_SPEECH].
     */
    fun onSpeechDropped() {
        locked {
            val batch = activeSpeech ?: return
            if (activeTurn?.awaitingOutput == true) {
                stopActiveSpeech(batch)
                return
            }
            // A dropped app phrase with a callback opens its own answer window from it (CLL-01).
            val opensOwnWindow = !batch.readOut && batch.onDrained != null
            interrupt()
            if (flushHeld()) {
                closeAfterPhrase = !opensOwnWindow
            } else if (!opensOwnWindow) {
                planListening(ListeningHint.CLOSE_AFTER_SPEECH)
            }
        }
    }

    /**
     * Interrupts the current speech and turn timeline (Section 4.10): stops TTS, drops the turn's
     * staged surfaces, keeps the visible card and a pending card candidate (their countdowns
     * start now when they awaited the anchor's audio end) and, when the model's timeline was cut
     * (a live turn or a turn's own speech), queues `your reply was interrupted after: "<heard>"`
     * with only the final-reply text the driver actually heard. Stopping a pure app phrase (a
     * button confirmation, the call announcement of a card-button call) queues no
     * reply-interrupted line, and neither does a phrase that delays the listening window of a turn
     * whose own output was already delivered. A pending call announcement keeps its dial deadline.
     *
     * After this call the bridge must not forward the interrupted turn's output: the interruption
     * is already recorded and the turn's staged surfaces are already dropped.
     *
     * An open listening window is cancelled and reported to the listening sink as
     * [ListeningOutput.Cancel]. [retainListening] keeps it instead (a card tap: the visible card
     * stays on screen, so the card-hide rule or the next turn decides whether the microphone
     * closes; a card-linked window that the tap's card action hides closes through the
     * close-on-card-hide rule before anything cancels it).
     *
     * A dropped non-read-out app phrase with an `onDrained` callback (the ringing-call
     * announcement) counts as drained, so the answer window still opens after an interruption or
     * barge-in (plan CLL-01); a dropped read-out invokes its interrupted callback instead and
     * never marks its messages played (MSG-03).
     *
     * A protected app phrase ([announceAppPhrase]) that is cut by the driver is gone; with
     * [forCall] a ringing or active call cut it, so it is held and spoken once after the call.
     */
    fun interrupt(retainListening: Boolean = false, forCall: Boolean = false): InterruptResult {
        val result = locked {
            sessionCloseAfterPhrase = null
            closeAfterPhrase = false
            val turn = activeTurn
            val batch = activeSpeech
            val heard = heardText(batch?.takeIf { it.role == BatchRole.TURN })
            // A turn waiting behind a held phrase was already heard in full.
            val cutTurn = turn?.takeIf { it !== deferredTurnAfterPhrase }
            val cutModelOutput = cutTurn != null || batch?.role == BatchRole.TURN
            val interrupted = cutModelOutput || batch != null
            if (!retainListening) cancelListening()
            if (batch != null) {
                if (forCall) {
                    batch.cutByCall = true
                    holdAgain(batch)
                }
                stopActiveSpeech(batch)
            }
            if (turn != null) {
                cancelTurnTimers(turn)
                dropStaged(turn, turn.staged.toList(), SurfaceDropReason.INTERRUPTED)
                turn.done = true
                if (activeTurn === turn) activeTurn = null
                if (deferredTurnAfterPhrase === turn) deferredTurnAfterPhrase = null
                emitStageTrace(turn)
            }
            startVisibleCountdown()
            syncCardPause()
            if (cutModelOutput) queueEvent(ConversationEvents.replyInterrupted(heard))
            InterruptResult(interrupted, heard)
        }
        return result
    }

    /**
     * Withdraws the calendar-derived cards on screen or still queued for the active turn when
     * phone calendar content is switched off (D-1): leave, briefing and running-late cards,
     * event entity and event list cards, and calendar-write or running-late offer confirmation
     * cards. A visible card hides as [CardHideReason.CLOSED] without queueing a card event; a
     * pending candidate and staged cards are dropped as [SurfaceDropReason.INTERRUPTED], which
     * cancels a confirmation proposal that never rendered. Other cards are untouched.
     */
    fun withdrawCalendarCards() {
        locked {
            activeTurn?.let { turn ->
                val due = turn.staged.filter { surface ->
                    surface is StagedSurface.Show && surface.card.isCalendarDerived()
                }
                dropStaged(turn, due, SurfaceDropReason.INTERRUPTED)
            }
            pendingShow?.takeIf { it.card.isCalendarDerived() }?.let { candidate ->
                dropPendingShow(candidate, CardHideReason.CLOSED, SurfaceDropReason.INTERRUPTED)
                afterCardHidden(candidate.card.kind)
            }
            visible?.takeIf { it.card.isCalendarDerived() }?.let { entry ->
                hideVisible(entry, CardHideReason.CLOSED, null)
            }
        }
    }

    /**
     * The driver dismissed the card (the close control or a Cancel button; Section 4.11):
     * hides the visible card — dropping a still-pending card candidate as unshown — and, when
     * [emitEvent] is true and a card was visible, queues `card kN (<kind>) closed by the driver`.
     * A lone pending candidate with no visible card is dropped unshown the same way and nothing
     * is queued (there is no visible card to report closed).
     *
     * P2-U4 passes false for a confirmation card whose proposal emits its own
     * `confirmation for <action> <name> cancelled` line. A card-linked listening window closes
     * through the card-hide rule as the card hides; any other open window stays for its timer.
     * Returns the hidden card, or null when no card was visible (after dropping any pending
     * candidate).
     */
    fun closeByDriver(emitEvent: Boolean = true): VisibleCard? {
        locked {
            val entry = visible
            val line = if (entry != null && emitEvent) {
                ConversationEvents.cardClosedByDriver(entry.card.id, entry.visible)
            } else {
                null
            }
            pendingShow?.let { dropPendingShow(it, CardHideReason.CLOSED_BY_DRIVER) }
            if (entry == null) return null
            hideVisible(entry, CardHideReason.CLOSED_BY_DRIVER, line)
            return entry.visible
        }
    }

    /**
     * A tap on a list row hid the list card (Section 4.11): picking is communicated by the
     * `<driver_pick>` turn itself, so no card event is queued and the new turn's listening window
     * replaces the current one. A pending candidate (the picked card itself, or a newer card
     * still attaching) is dropped unshown. Returns false when [cardId] is neither the visible
     * card nor the pending candidate.
     *
     * The open window is cancelled before the card hides so the pick never closes the voice
     * session: the card-hide rule protects a card the driver dismissed, while a pick is answered
     * by the `CARD_TAP` turn whose speech opens a fresh window.
     */
    fun closeForPick(cardId: String): Boolean {
        locked {
            val entry = visible?.takeIf { it.card.id == cardId }
            if (entry != null) {
                cancelListening()
                pendingShow?.let { dropPendingShow(it, CardHideReason.PICKED) }
                hideVisible(entry, CardHideReason.PICKED, null)
                return true
            }
            val candidate = pendingShow?.takeIf { it.card.id == cardId } ?: return false
            cancelListening()
            dropPendingShow(candidate, CardHideReason.PICKED)
            return true
        }
    }

    /**
     * The driver confirmed a visible confirmation card (Section 4.9): the card closes as
     * confirmed, with no card event line of its own — the gate proposal is already CONFIRMED and
     * the confirm tap starts the call announcement or dial.
     *
     * The card-linked listening window is cancelled (reported as [ListeningOutput.Cancel]) and the
     * card hides **without** the card-hide rule's `Close`: the confirmed action owns the session's
     * end — a call closes it after the dial (`closeVoiceSession`), a successful other action
     * closes it itself, and a failed or warned action starts a `CARD_ACTION` turn that speaks and
     * opens its own listening window on the still-open session. A tap-time `Close` would race the
     * asynchronous session-end teardown against the call announcement and the `CARD_ACTION`
     * turn. The card-hide rule still applies to a driver dismissal, cancellation and expiry.
     * A pending candidate (this card or a newer one still attaching) is dropped unshown; returns
     * false when [cardId] is neither the visible card nor the pending candidate.
     */
    fun closeConfirmed(cardId: String): Boolean = closeForOwnAction(cardId, CardHideReason.CLOSED)

    /**
     * The driver tapped an action on the card: the card closes before the action runs, exactly as
     * [closeConfirmed] does (no card event line, no session `Close`; the action or its
     * `CARD_ACTION` turn owns what happens to the voice session). A harness-owned card removal
     * (AV-02). Returns false when [cardId] is neither the visible card nor the pending candidate.
     */
    fun closeForTappedAction(cardId: String): Boolean = closeForOwnAction(cardId, CardHideReason.ACTION)

    /**
     * A tool is about to start a route or has claimed a call (AV-02, harness-owned removal): the
     * visible card and a pending candidate close, and `card kN (<kind>) closed for the action` is
     * queued for a visible one. A confirmation card stays with its own flow. The listening window
     * is left alone.
     */
    override fun closeForAction() {
        locked {
            if (visible?.card is ConfirmationCard) return
            pendingShow?.takeIf { it.card !is ConfirmationCard }?.let { dropPendingShow(it, CardHideReason.ACTION) }
            val entry = visible ?: return
            val line = StageEvents.cardClosedForAction(entry.card.id, entry.visible.kind)
            hideVisible(entry, CardHideReason.ACTION, line, applyCardHideRule = false)
        }
    }

    /**
     * `close_card` while its tool runs: closes the visible card and a pending candidate at once.
     * Returns false, closing nothing, when either is a confirmation card; that close is applied at
     * the turn's reply.
     */
    override fun closeForRequest(): Boolean = locked {
        if (visible?.card is ConfirmationCard || pendingShow?.card is ConfirmationCard) return@locked false
        closeAllCards()
        true
    }

    /**
     * Holds or releases the countdown of [cardId] for the driver's pause toggle. The hold lasts
     * until it is released or the card goes, across turns and interrupts; a confirmation card
     * ignores it. Stops no speech and no turn. Ignored for a card neither visible nor pending.
     */
    fun setDriverPause(cardId: String, paused: Boolean) {
        locked {
            val countdown = countdownOf(cardId) ?: return
            countdown.heldByDriver = paused
            syncCardPause()
        }
    }

    /**
     * Holds the countdown of [cardId] while its image viewer is [open]. Stops no speech and no
     * turn. Ignored for a card neither visible nor pending.
     */
    fun setImageViewerOpen(cardId: String, open: Boolean) {
        locked {
            val countdown = countdownOf(cardId) ?: return
            countdown.heldByViewer = open
            syncCardPause()
        }
    }

    private fun countdownOf(cardId: String): CardTtl? =
        visible?.takeIf { it.card.id == cardId }?.ttl ?: pendingShow?.takeIf { it.card.id == cardId }?.ttl

    /**
     * Closes [cardId] for an action that owns the voice session's end: the listening window is
     * cancelled and the card-hide rule is skipped.
     */
    private fun closeForOwnAction(cardId: String, reason: CardHideReason): Boolean {
        locked {
            val entry = visible?.takeIf { it.card.id == cardId }
            if (entry != null) {
                cancelListening()
                pendingShow?.let { dropPendingShow(it, reason) }
                hideVisible(entry, reason, null, applyCardHideRule = false)
                return true
            }
            val candidate = pendingShow?.takeIf { it.card.id == cardId } ?: return false
            cancelListening()
            dropPendingShow(candidate, reason)
            return true
        }
    }

    /**
     * The voice session ended (Section 4.10): the open listening window is cancelled (reported as
     * [ListeningOutput.Cancel]) and the turn timeline abandoned; a visible list or confirmation
     * closes with `card kN (list|confirmation) closed: voice session ended`, except a list the
     * driver paused, and a pending list or
     * confirmation candidate is dropped unshown; an entity or info card expires normally on its
     * own timer, its countdown starting now when it still awaited the anchor's audio end (speech
     * stops here, so that audio end never arrives).
     */
    fun onSessionEnded() {
        locked {
            cancelListening()
            closeAfterPhrase = false
            sessionCloseAfterPhrase = null
            activeTurn?.let { abandonTurn(it, SurfaceDropReason.INTERRUPTED) }
            activeSpeech?.let { stopActiveSpeech(it) }
            val entry = visible
            val isKept = entry?.visible?.kind == VisibleCardKind.LIST && entry.ttl.heldByDriver
            if (entry != null && isListOrConfirmation(entry.visible.kind) && !isKept) {
                hideVisible(
                    entry,
                    CardHideReason.SESSION_ENDED,
                    ConversationEvents.cardClosedSessionEnd(entry.card.id, entry.visible.kind),
                )
            }
            pendingShow?.takeIf { isListOrConfirmation(it.card.kind) }?.let {
                dropPendingShow(it, CardHideReason.SESSION_ENDED)
            }
            startVisibleCountdown()
            flushHeld()
        }
    }

    /**
     * The driver started or stopped speaking (ASR capture): the visible card's countdown ring
     * pauses while [active] is true and resumes with the remaining time afterwards (a pending
     * card candidate's countdown pauses and resumes likewise), and an open listening window's
     * timer pauses likewise and restarts its full window when the driver stops speaking
     * (Section 4.10), which is reported to [setListeningRestartedListener]. A question window
     * (`CARD` or `QUESTION`) never lasts longer than
     * [ProposalRegistry.ANSWER_WAIT_CAP_FACTOR] times its window from when it opened: there the
     * window, its cards and the microphone end together.
     */
    fun onDriverSpeaking(active: Boolean) {
        locked {
            if (driverSpeaking == active) return
            driverSpeaking = active
            syncCardPause()
            val window = listening ?: return
            if (active) {
                window.timer?.cancel()
                window.timer = null
            } else if (window.timer == null) {
                scheduleListenTimer(window)
                reportListeningRestarted(window)
            }
            // The cap timer is left running: noise cannot carry a question window past it.
        }
    }

    /**
     * Speaks the canned confirmation or feedback of a harness entity-card button that ran
     * (Section 4.11): CardActionRunner calls this after a Navigate or Add stop button ran,
     * including the outcomes that started no route (`multiple`, `preview_shown`). The caller
     * interrupts first for a tap during speech, so this never supersedes a turn's speech.
     */
    fun announceButtonConfirmation(confirmation: ButtonConfirmation) {
        locked {
            val language = settings.voiceLanguage()
            val text = when (confirmation) {
                is ButtonConfirmation.RouteStarted -> phrases.routeStarted(language, confirmation.minutes)
                ButtonConfirmation.StopAdded -> phrases.stopAdded(language)
                ButtonConfirmation.MultipleMatches -> phrases.multipleMatches(language)
                ButtonConfirmation.PreviewShown -> phrases.previewShown(language)
            }
            val endsInteraction = confirmation.isTerminal
            if (text.isBlank()) {
                if (endsInteraction) planListening(ListeningHint.CLOSE_AFTER_SPEECH)
                return
            }
            val message = SpokenMessage(SpeechRole.BUTTON_CONFIRMATION, text, text)
            val batch = startBatch(BatchRole.APP_PHRASE, null, listOf(message), endsInteraction = endsInteraction)
            if (batch != null) return
            isolated("transcript sink") { transcript.onReplyLine(text) }
            if (endsInteraction) planListening(ListeningHint.CLOSE_AFTER_SPEECH, text.length)
        }
    }

    /**
     * Shows [card] silently while an initiative is held (Sections 4.5.6 and 4.8.3): a held P1
     * reminder's card is visible while the hold lasts and its speech follows when the hold ends.
     * No turn, speech or listening window starts, and the card's countdown waits for the
     * delivery turn ([onTurnStarted]). Returns true when the surface accepted the show or the
     * card is already visible. Returns false without touching the screen while any list or
     * confirmation card is visible or pending (a Stage card or a system confirmation surface):
     * whatever hold reason delivered the held card, it never replaces an open question or
     * confirmation (HAR-03), so its proposal stays confirmable.
     */
    fun showHeldCard(card: CardSpec, trace: TurnTrace? = null): Boolean {
        locked {
            if (!settings.cardsEnabled()) return false
            if (visible?.card?.id == card.id || pendingShow?.card?.id == card.id) return true
            if (dialogueSurfaceVisible()) return false
            val turn = TurnTimeline(++turnSequence)
            turn.trace = trace
            present(
                turn = turn,
                surface = StagedSurface.Show(
                    card = card,
                    anchor = SurfaceAnchor.TURN_END,
                    isDefault = false,
                    order = 0,
                ),
                countdownAtShow = false,
            )
            return pendingShow?.card?.id == card.id || visible?.card?.id == card.id
        }
    }

    /**
     * Starts the countdown of a held card ([showHeldCard]) that is delivered without speech
     * (a P1 reminder while "be quiet" is on and "Speak reminders while quiet" is off).
     * Returns false when the card is neither visible nor pending.
     */
    fun startHeldCardCountdown(cardId: String): Boolean {
        synchronized(lock) {
            if (visible?.card?.id != cardId && pendingShow?.card?.id != cardId) return false
            startVisibleCountdown()
            return true
        }
    }

    /**
     * Speaks an app phrase outside a turn, optionally followed by a listening window
     * (Section 4.8.5). [listeningHint] `QUESTION` opens a [ListeningMode.QUESTION] window of
     * [AssistantBudgets.QUESTION_LISTEN_MS] (doubled by [AssistantBudgets.answerWindowMs]) once
     * the phrase drained (the answer is a normal VOICE turn); the voice layer opens a session when
     * closed or the window is dropped (`no_listen`).
     *
     * The phrase is protected (contract C5): it waits while a call rings, is active or was just
     * dialled, while other speech plays and while a question waits for its answer; speech or a
     * call that takes its place before it finished makes it wait again; and the app's own
     * listening and session close wait until it finished. Only the driver cuts it. A phrase that
     * stayed blocked for [HELD_PHRASE_MAX_AGE_MS] outside calls is outdated: it is only written
     * to the transcript.
     *
     * Returns true when the phrase was queued or is waiting; false when [text] is blank or speech
     * is unavailable, in which case the phrase is displayed and the window is still planned.
     */
    fun announceAppPhrase(text: String, listeningHint: ListeningHint? = null): Boolean = locked {
        if (text.isBlank()) return@locked false
        val phrase = HeldPhrase(text, listeningHint, heldAtMs = clock())
        if (mustWait()) {
            heldPhrases.addLast(phrase)
            armHeldPhraseTimer()
            true
        } else {
            speakAppPhrase(phrase)
        }
    }

    /** Drops a waiting app phrase with [text] that became outdated before it could be spoken. */
    fun withdrawAppPhrase(text: String) {
        synchronized(lock) {
            heldPhrases.removeAll { it.text == text }
            if (heldPhrases.isEmpty()) cancelHeldPhraseTimer()
        }
    }

    /** Speaks the app phrases that waited for a call to end. */
    fun onCallEnded() {
        locked {
            // Waiting out the call did not age them.
            heldPhrases.forEach { it.heldAtMs = clock() }
            dialSettlesAtMs = 0L
            flushHeld(callOver = true)
        }
    }

    /**
     * Keeps [action] (a session close) until the protected app phrase being spoken finished.
     * Returns false, keeping nothing, when no such phrase is playing. Driver input, a new turn
     * and the session end discard a kept action.
     */
    fun deferUntilAppPhraseDone(action: () -> Unit): Boolean = locked {
        if (activeSpeech?.protectedPhrase == null) {
            false
        } else {
            sessionCloseAfterPhrase = action
            true
        }
    }

    /**
     * Speaks an app phrase outside a turn and runs [onDrained] once the phrase's audio finished,
     * or once it was displayed without speech (plan CLL-01: a ringing-call answer window opens
     * only after the announcement ended). No listening hint is planned; the caller owns the
     * window. Returns true when the phrase was queued for speech, false when speech is
     * unavailable (the transcript line is written and [onDrained] runs at once).
     */
    fun announceAppPhrase(text: String, listeningHint: ListeningHint?, onDrained: () -> Unit): Boolean {
        val queued = locked {
            if (text.isBlank()) {
                false
            } else {
                val message = SpokenMessage(SpeechRole.APP_PHRASE, text, text)
                val batch = startBatch(
                    BatchRole.APP_PHRASE,
                    null,
                    listOf(message),
                    listeningHint = listeningHint,
                    onDrained = onDrained,
                )
                if (batch != null) return true
                isolated("transcript sink") { transcript.onReplyLine(text) }
                if (listeningHint != null) planListening(listeningHint, text.length)
                false
            }
        }
        // Outside the Stage lock, matching handleDrained: the callback opens a window or a session.
        if (!queued) isolated("onDrained") { onDrained() }
        return queued
    }

    /**
     * Speaks [spoken] in place of [recorded] in the next turn that says it: a message question
     * that names the chat, which the conversation history keeps without the name. With the
     * offline voice chosen for messages that turn uses it.
     */
    fun voiceMessageQuestion(recorded: String, spoken: String) {
        synchronized(lock) { messageWording = recorded to spoken }
    }

    /**
     * Speaks an app phrase of a message exchange that names a sender, then plans
     * [listeningHint]. With the offline voice chosen for messages it never goes to an online
     * voice. [onStarted] runs at its first audio, outside the Stage lock. Returns false when it
     * isn't spoken; then no listening window is planned either.
     */
    fun announceMessagePhrase(text: String, listeningHint: ListeningHint, onStarted: () -> Unit): Boolean = locked {
        if (text.isBlank()) return@locked false
        val batch = startBatch(
            BatchRole.APP_PHRASE,
            null,
            listOf(SpokenMessage(SpeechRole.APP_PHRASE, text, text)),
            listeningHint = listeningHint,
            readOutLocal = true.takeIf { readOutLocalVoice() },
            onStarted = onStarted,
        )
        if (batch != null) return@locked true
        isolated("transcript sink") { transcript.onReplyLine(text) }
        false
    }

    /**
     * Speaks a message read-out made of speech and voice messages in one speech batch, and shows
     * [MessageReadOut.card] with its first audio. Audio focus, media pause, barge-in, calls and
     * the listening window behave as for any speech. The card stays, without counting down,
     * until [releaseMessageCard]; without speech it is shown at once. It never replaces a
     * confirmation card. A card nobody releases is released by the Stage after
     * [HELD_CARD_IDLE_LIMIT_MS] without speech, a listening window or a running turn.
     *
     * [onResult] runs exactly once, outside the Stage lock, only when the ticket says
     * [MessageReadOutStart.STARTED]; it may run before this call returns. A read-out with a
     * voice message that could not be played reports [MessageReadOutResult.UNPLAYABLE] after
     * its other parts were spoken.
     */
    fun startMessageReadOut(
        readOut: MessageReadOut,
        onResult: (MessageReadOutResult) -> Unit,
    ): MessageReadOutTicket = locked {
        val messages = readOut.spokenMessages()
        if (messages.isEmpty()) return@locked MessageReadOutTicket(MessageReadOutStart.SPEECH_UNAVAILABLE)
        val card = readOut.card?.takeIf { settings.cardsEnabled() }
            ?.let { MessageCard("$MESSAGE_CARD_ID_PREFIX${++messageCardSequence}", it) }
        val readOutLocal = readOutLocalVoice()
        val batch = startBatch(
            BatchRole.APP_PHRASE,
            null,
            messages,
            listeningHint = readOut.listeningHint,
            readOutLocal = readOutLocal,
            readOut = true,
            messageCard = card,
            onReadOutResult = onResult,
            onStarted = readOut.onStarted,
        )
        if (batch != null) return@locked MessageReadOutTicket(MessageReadOutStart.STARTED, card?.id)
        isolated("transcript sink") { transcript.onReplyLine(readOut.displayed) }
        card?.let { showMessageCard(it, isHeld = true) }
        readOut.listeningHint?.let { planListening(it, readOut.displayed.length) }
        val isLocalVoiceMissing = readOutLocal && settings.ttsEnabled()
        val start = if (isLocalVoiceMissing) {
            MessageReadOutStart.OFFLINE_VOICE_MISSING
        } else {
            MessageReadOutStart.SPEECH_UNAVAILABLE
        }
        MessageReadOutTicket(start, card?.id)
    }

    /**
     * Adds [lines] to the message card [cardId] and, when [image] is not null, gives it that
     * image. Returns false when the card is gone (closed, replaced or never shown): start the
     * next read-out with a card of its own then.
     */
    fun addToMessageCard(cardId: String, lines: List<MessageCardLine>, image: MessageImage? = null): Boolean =
        updateMessageCard(cardId) {
            it.copy(lines = (it.lines + lines).takeLast(MAX_MESSAGE_CARD_LINES), image = image ?: it.image)
        }

    /** Fills in or, with null, drops the image of the message card [cardId]; false when the card is gone. */
    fun setMessageCardImage(cardId: String, image: MessageImage?): Boolean =
        updateMessageCard(cardId) { it.copy(image = image) }

    /**
     * The exchange of the message card [cardId] ended: its normal card time starts now. Returns
     * false when the card is gone already.
     */
    fun releaseMessageCard(cardId: String): Boolean = locked {
        val queued = activeSpeech?.takeIf { it.messageCard?.id == cardId }
        queued?.isMessageCardReleased = true
        val countdown = countdownOf(cardId)
        countdown?.heldForExchange = false
        syncCardPause()
        queued != null || countdown != null
    }

    /**
     * Takes every message card off the screen at once, including one still waiting for its first
     * audio (message content cleared, plan Q-8). Speech is stopped by [stopMessageReadOut].
     */
    fun withdrawMessageCards() {
        locked {
            activeSpeech?.messageCard = null
            pendingShow?.takeIf { it.card is MessageCard }?.let { dropPendingShow(it, CardHideReason.CLOSED) }
            visible?.takeIf { it.card is MessageCard }?.let { hideVisible(it, CardHideReason.CLOSED, null) }
        }
    }

    private fun MessageReadOut.spokenMessages(): List<SpokenMessage> {
        val messages = parts.mapNotNull { part ->
            when (part) {
                is ReadOutPart.Speech ->
                    part.text.takeIf { it.isNotBlank() }?.let { SpokenMessage(SpeechRole.APP_PHRASE, it, "") }
                is ReadOutPart.Recording -> SpokenMessage(SpeechRole.APP_PHRASE, "", "", part.recording)
            }
        }
        // One transcript line per read-out, at its first audio.
        return messages.mapIndexed { index, message -> if (index == 0) message.copy(displayed = displayed) else message }
    }

    private fun updateMessageCard(cardId: String, change: (MessageCardContent) -> MessageCardContent): Boolean =
        locked {
            fun changed(card: CardSpec): CardSpec =
                if (card is MessageCard) card.copy(content = change(card.content)) else card

            val queued = activeSpeech?.takeIf { it.messageCard?.id == cardId }
            queued?.messageCard = queued?.messageCard?.let { it.copy(content = change(it.content)) }
            val pending = pendingShow?.takeIf { it.card.id == cardId && it.card is MessageCard }
            pending?.let { show ->
                show.card = changed(show.card)
                isolated("card surface") { cardSurface.updateCard(show.card) }
            }
            val entry = visible?.takeIf { it.card.id == cardId && it.card is MessageCard }
            entry?.let { shown ->
                shown.card = changed(shown.card)
                isolated("card surface") { cardSurface.updateCard(shown.card) }
            }
            queued != null || pending != null || entry != null
        }

    /**
     * Shows [card], held until its release when [isHeld]; an open confirmation keeps the screen,
     * and so does a list card the driver paused or is looking into.
     */
    private fun showMessageCard(card: MessageCard, isHeld: Boolean) {
        val isListInUse = visible?.let { it.card is ListCard && (it.ttl.heldByDriver || it.ttl.heldByViewer) } == true
        if (isListInUse) return
        val isConfirmationOpen = SystemConfirmationSurfaces.visibleCard() != null ||
            visible?.card is ConfirmationCard ||
            pendingShow?.card is ConfirmationCard
        if (isConfirmationOpen) return
        present(
            turn = TurnTimeline(++turnSequence),
            surface = StagedSurface.Show(card, SurfaceAnchor.TURN_END, isDefault = false, order = 0),
            countdownAtShow = true,
            isHeldForExchange = isHeld,
        )
    }

    /**
     * True when a read-out is forced onto the local engine: the offline voice setting is on and
     * the assistant language has a local voice (SET-12). Languages without one (KK, UZ) stay on
     * the assistant voice route.
     */
    private fun readOutLocalVoice(): Boolean =
        settings.messagesOfflineVoice() && TtsVoiceCatalog.ALL.any { it.speaks(settings.voiceLanguage()) }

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
     *
     * When speech is unavailable (toggle off, engine not ready) the phrase is displayed only and
     * the call dials at once. `call announcement failed` is reserved for an announcement whose
     * queued audio never started in time; an announcement whose audio started but never ended
     * still dials at [AssistantBudgets.CALL_DIAL_DEADLINE_MS] without an event.
     */
    fun announceCall(announcement: CallAnnouncement?, request: DialRequest) {
        locked {
            pendingCall?.cancelTimers()
            val pending = PendingCall(request, announcement)
            pendingCall = pending
            PhoneContentPolicy.markSensitiveName(announcement?.name, PhoneContentKind.CALLS)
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
                // No audio can be produced now (e.g. speech switched off): the phrase is displayed
                // and the call dials at once. Only a stall of an announcement that was queued
                // reports `call announcement failed` (onAnnouncementStalled / handleDrained).
                isolated("transcript sink") { transcript.onReplyLine(text) }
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
        synchronized(lock) {
            dialSettlesAtMs = 0L
            queueEvent(StageEvents.callFailed(request, reason))
            // No call will end now, so phrases that waited for this dial are free.
            flushHeld()
        }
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
        PhoneContentPolicy.markSensitiveName(output.callAnnouncement?.name, PhoneContentKind.CALLS)
        return pending
    }

    private fun finishCancelledTurn(turn: TurnTimeline) {
        cancelTurnTimers(turn)
        dropStaged(turn, turn.staged.toList(), SurfaceDropReason.INTERRUPTED)
        activeSpeech?.takeIf { it.turn === turn }?.let { stopActiveSpeech(it) }
        turn.done = true
        if (activeTurn === turn) activeTurn = null
        if (deferredTurnAfterPhrase === turn) deferredTurnAfterPhrase = null
        syncCardPause()
        emitStageTrace(turn)
    }

    /**
     * Finishes a turn whose messages are only displayed (typed turn or speech unavailable).
     * [readOnly] marks a voice turn the driver has to read: the listening plan then keeps the
     * session open for the reading dwell.
     */
    private fun finishDisplayedTurn(
        turn: TurnTimeline,
        messages: List<SpokenMessage>,
        pending: PendingCall?,
        readOnly: Boolean,
    ) {
        messages.forEach { message ->
            isolated("transcript sink") { transcript.onReplyLine(message.displayed) }
            isolated("transcript sink") { onReplyDisplayed(message.displayed) }
            if (message.role == SpeechRole.REPLY) publishReplyPresented(turn, message.displayed)
        }
        fireStaged(turn, turn.staged.toList(), countdownAtShow = true)
        // Speech unavailable (typed turn or TTS off): the announcement is only displayed, so the
        // call dials at once and no `call announcement failed` line is queued (that event is
        // reserved for a queued announcement whose audio stalls).
        pending?.let(::dialNow)
        if (activeSpeech?.let { it.role == BatchRole.APP_PHRASE && !it.endsInteraction } == true) {
            // An app phrase still speaks for this turn (a read-out, or the result of a confirmed
            // write): the listening plan waits until it drained.
            deferredTurnAfterPhrase = turn
            return
        }
        if (speakHeldBeforeListening(turn)) return
        val readingChars = if (readOnly) messages.sumOf { it.displayed.length } else 0
        openListening(turn, readingChars)
        finishTurn(turn)
    }

    private fun finishTurn(turn: TurnTimeline) {
        turn.done = true
        cancelTurnTimers(turn)
        if (activeTurn === turn) activeTurn = null
        if (activeSpeech?.turn === turn) activeSpeech = null
        if (deferredTurnAfterPhrase === turn) deferredTurnAfterPhrase = null
        syncCardPause()
        emitStageTrace(turn)
    }

    private fun abandonTurn(turn: TurnTimeline, reason: SurfaceDropReason) {
        cancelTurnTimers(turn)
        dropStaged(turn, turn.staged.toList(), reason)
        turn.done = true
        if (activeTurn === turn) activeTurn = null
        if (deferredTurnAfterPhrase === turn) deferredTurnAfterPhrase = null
        syncCardPause()
        emitStageTrace(turn)
    }

    /**
     * Reports the finished turn's Stage timeline to [onStageTrace]: the pending session id
     * (removed once reported) and the turn's `TurnTrace` when the output set one. Runs isolated
     * so a transcript hook failure never breaks the Stage timeline.
     */
    private fun emitStageTrace(turn: TurnTimeline) {
        val sessionId = turnSessions.remove(turn.token).orEmpty()
        val trace = turn.trace ?: return
        isolated("transcript sink") { onStageTrace(sessionId, trace) }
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
        locked {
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
            locked { onStallFallback(turn) }
        }
    }

    private fun onStallFallback(turn: TurnTimeline) {
        turn.stallTimer = null
        if (activeTurn !== turn || turn.done || turn.replyMessageIndex == null) return
        val due = turn.staged.filter { it.anchor != SurfaceAnchor.TURN_END }
        fireStaged(turn, due, countdownAtShow = true)
    }

    // --- Speech ---

    /** Starts the speech of [turn], in the wording [voiceMessageQuestion] gave it, if any. */
    private fun startTurnBatch(turn: TurnTimeline, messages: List<SpokenMessage>, pending: PendingCall?): SpeechBatch? {
        val wording = messageWording
        messageWording = null
        if (wording == null || messages.none { it.spoken == wording.first }) {
            return startBatch(BatchRole.TURN, turn, messages, pending)
        }
        val spoken = messages.map {
            if (it.spoken == wording.first) it.copy(spoken = wording.second, displayed = wording.second) else it
        }
        return startBatch(BatchRole.TURN, turn, spoken, pending, readOutLocal = true.takeIf { readOutLocalVoice() })
    }

    private fun startBatch(
        role: BatchRole,
        turn: TurnTimeline?,
        messages: List<SpokenMessage>,
        pending: PendingCall? = null,
        endsInteraction: Boolean = false,
        listeningHint: ListeningHint? = null,
        readOutLocal: Boolean? = null,
        readOut: Boolean = false,
        onDrained: (() -> Unit)? = null,
        protectedPhrase: HeldPhrase? = null,
        messageCard: MessageCard? = null,
        onReadOutResult: ((MessageReadOutResult) -> Unit)? = null,
        onStarted: (() -> Unit)? = null,
    ): SpeechBatch? {
        if (messages.isEmpty()) return null
        // Speech starting supersedes the listening window of the previous reply or question: the
        // driver is now hearing new speech, so the old window is cancelled (reported as Cancel)
        // and the batch's own drain opens the next one.
        cancelListening()
        val superseded = activeSpeech
        activeSpeech = null
        if (superseded != null) {
            holdAgain(superseded)
            pendingCallbacks += dropBatchCallbacks(superseded)
        }
        // A call announcement names the callee, so it must never reach the speech cache (D-9).
        messages.filter { it.role == SpeechRole.CALL_ANNOUNCEMENT }
            .forEach { PhoneContentPolicy.markSensitivePhrase(it.spoken, PhoneContentKind.CALLS) }
        val batch = SpeechBatch(role, turn, messages)
        batch.protectedPhrase = protectedPhrase
        batch.queuedAtMs = clock()
        batch.endsInteraction = endsInteraction
        batch.listeningHint = listeningHint
        batch.readOut = readOut
        batch.onDrained = onDrained
        batch.messageCard = messageCard
        batch.onStarted = onStarted
        // The pending call is bound before speech.start: a listener may report a callback synchronously.
        pending?.let { call ->
            call.batch = batch
            call.announcementIndex = messages.indexOfFirst { message -> message.role == SpeechRole.CALL_ANNOUNCEMENT }
        }
        activeSpeech = batch
        val handle = isolated("speech start") {
            if (readOutLocal == null) {
                speech.start(listenerFor(batch))
            } else {
                speech.startReadOut(listenerFor(batch), readOutLocal)
            }
        }
        if (handle == null) {
            activeSpeech = null
            pending?.let { call ->
                call.batch = null
                call.announcementIndex = null
            }
            return null
        }
        // Registered before the first enqueue: a queue may drain synchronously from inside it.
        onReadOutResult?.let { reportReadOutResult(batch, it) }
        val trace = turn?.trace
        messages.forEachIndexed { index, message ->
            trace?.messageEnqueued(messageId(index), message.spoken.length, clock())
            enqueueMessage(handle, batch, index)
            if (index < messages.lastIndex) isolated("speech message boundary") { handle.endMessage() }
        }
        isolated("speech finish") { handle.finish() }
        return batch
    }

    /**
     * Makes [batch] report exactly one [MessageReadOutResult]: at its drain, or when it is
     * stopped or runs out without audio. Caller holds the Stage lock.
     */
    private fun reportReadOutResult(batch: SpeechBatch, onResult: (MessageReadOutResult) -> Unit) {
        batch.onDrained = { onResult(batch.drainedReadOutResult()) }
        readOutInterruptedCallbacks[batch] = {
            val result = when {
                batch.cutByCall -> MessageReadOutResult.INTERRUPTED_BY_CALL
                batch.drained && !batch.wasStopped -> MessageReadOutResult.NOT_SPOKEN
                else -> MessageReadOutResult.INTERRUPTED_BY_SPEECH
            }
            onResult(result)
        }
    }

    private fun enqueueMessage(handle: SpeechQueueHandle, batch: SpeechBatch, index: Int) {
        val message = batch.messages[index]
        val recording = message.recording
        if (recording == null) {
            isolated("speech enqueue") { handle.enqueue(message.spoken) }
            return
        }
        val isAccepted = isolated("speech recording") { handle.enqueueRecording(recording) } == true
        if (!isAccepted) batch.failed[index] = true
    }

    private fun listenerFor(batch: SpeechBatch): SpeechEventListener = object : SpeechEventListener {
        override fun onMessageAudioStart(id: Int) = handleAudioStart(batch, id)

        override fun onMessageAudioEnd(id: Int) = handleAudioEnd(batch, id)

        override fun onMessageAudioFailed(id: Int) = handleAudioFailed(batch, id)

        override fun onDrained() = handleDrained(batch)
    }

    private fun handleAudioStart(batch: SpeechBatch, index: Int) {
        locked {
            if (activeSpeech !== batch || index !in batch.messages.indices || batch.started[index]) return
            batch.started[index] = true
            batch.onStarted?.let { pendingCallbacks += it }
            batch.onStarted = null
            val now = clock()
            val message = batch.messages[index]
            batch.turn?.trace?.messageAudioStarted(messageId(index), now)
            batch.messageCard?.let { card ->
                batch.messageCard = null
                showMessageCard(card, isHeld = !batch.isMessageCardReleased)
            }
            // A later part of a read-out has no line of its own.
            if (message.displayed.isNotEmpty()) isolated("transcript sink") { transcript.onReplyLine(message.displayed) }
            val turn = batch.turn.takeIf { batch.role == BatchRole.TURN }
            if (turn != null) {
                isolated("transcript sink") { onReplySpoken(message.modelText) }
                isolated("transcript sink") { onReplyDisplayed(message.transcriptText) }
                if (message.role == SpeechRole.REPLY) publishReplyPresented(turn, message.modelText)
            }
            startingAnnouncement(batch, index)?.let(::markAnnouncementStarted)
            if (turn != null && turn.replyMessageIndex == index) {
                fireStaged(turn, turn.staged.filter { it.anchor != SurfaceAnchor.TURN_END }, countdownAtShow = false)
            }
        }
    }

    /** The [pendingCall] whose announcement message [index] of [batch] is starting, or null. */
    private fun startingAnnouncement(batch: SpeechBatch, index: Int): PendingCall? =
        pendingCall?.takeIf { it.batch === batch && it.announcementIndex == index }

    /** Marks [pending]'s announcement audio as started and replaces its enqueue deadline with the audio deadline. */
    private fun markAnnouncementStarted(pending: PendingCall) {
        pending.announcementStarted = true
        pending.enqueueDeadline?.cancel()
        pending.enqueueDeadline = null
        armAudioDeadline(pending)
    }

    private fun handleAudioEnd(batch: SpeechBatch, index: Int) {
        locked {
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

    private fun handleAudioFailed(batch: SpeechBatch, index: Int) {
        locked {
            if (activeSpeech !== batch || index !in batch.messages.indices) return
            batch.failed[index] = true
        }
    }

    private fun handleDrained(batch: SpeechBatch) {
        locked {
            if (activeSpeech !== batch || batch.drained) return
            // A read-out that drained without any audio was never heard: it counts as
            // interrupted, so its messages stay unread. A voice message that failed is
            // reported as such instead.
            val unheard = batch.readOut && batch.started.none { it } && batch.failed.none { it }
            batch.messageCard = null
            val interrupted = readOutInterruptedCallbacks.remove(batch)
            if (unheard) {
                batch.onDrained = null
                interrupted?.let { pendingCallbacks += it }
            }
            batch.drained = true
            activeSpeech = null
            finishPendingCall(batch)
            handleAppPhraseDrained(batch)
            finishDrainedTurn(batch)
            batch.onDrained?.let { pendingCallbacks += it }
            flushHeld()
            releaseSessionClose()
        }
    }

    /** Hands a kept session close to [locked] once no protected phrase is playing any more. */
    private fun releaseSessionClose() {
        if (activeSpeech?.protectedPhrase != null) return
        sessionCloseAfterPhrase?.let { pendingCallbacks += it }
        sessionCloseAfterPhrase = null
    }

    private fun finishPendingCall(batch: SpeechBatch) {
        val pending = pendingCall?.takeIf { it.batch === batch } ?: return
        if (pending.dialed) return
        if (!pending.announcementStarted) {
            queueEvent(StageEvents.callAnnouncementFailed(announcementName(pending), REASON_AUDIO_DID_NOT_START))
        }
        dialNow(pending)
    }

    private fun handleAppPhraseDrained(batch: SpeechBatch) {
        if (batch.role != BatchRole.APP_PHRASE) {
            if (batch.endsInteraction) planListening(ListeningHint.CLOSE_AFTER_SPEECH)
            return
        }
        // An app phrase that asks something opens its listening window once the phrase drained
        // (Section 4.8.5); other app-phrase batches derive no listening output.
        batch.listeningHint?.let { planListening(it) }
        val deferred = deferredTurnAfterPhrase?.takeIf { it === activeTurn && !it.done }
        // A read-out outside any turn (strip Play) closes a session that was still open, so the
        // "Reply?" question after it is not held back by it.
        val strayReadOut = batch.readOut && batch.listeningHint == null && deferred == null
        val closes = batch.endsInteraction || closeAfterPhrase || strayReadOut
        if (flushHeld()) {
            closeAfterPhrase = closes
            return
        }
        if (deferred != null) {
            deferredTurnAfterPhrase = null
            // A read-out that spoke for an ended turn opens no follow-up window: the queued
            // "Reply?" question follows right after it.
            if (batch.readOut) planListening(ListeningHint.CLOSE_AFTER_SPEECH) else openListening(deferred)
            finishTurn(deferred)
            return
        }
        if (closes) planListening(ListeningHint.CLOSE_AFTER_SPEECH)
    }

    private fun finishDrainedTurn(batch: SpeechBatch) {
        val turn = batch.turn
        if (batch.role != BatchRole.TURN || turn == null || turn.done) return
        fireStaged(turn, turn.staged.toList(), countdownAtShow = true)
        // A card whose anchor audio started must have its ring running once the queue drained.
        startVisibleCountdown()
        if (speakHeldBeforeListening(turn)) return
        openListening(turn)
        finishTurn(turn)
    }

    // --- App phrases ---

    /**
     * Speaks the waiting app phrases before [turn]'s listening window is planned, unless the turn
     * asked something. Returns true when one started: the turn then finishes when it drained.
     */
    private fun speakHeldBeforeListening(turn: TurnTimeline): Boolean {
        val asks = turn.listeningHint == ListeningHint.QUESTION && !turn.closeAfterSpeech
        if (asks || dialogueSurfaceVisible() || !flushHeld()) return false
        deferredTurnAfterPhrase = turn
        cancelTurnTimers(turn)
        return true
    }

    /** Starts [phrase] now; returns false when speech is unavailable and it was only displayed. */
    private fun speakAppPhrase(phrase: HeldPhrase): Boolean {
        val message = SpokenMessage(SpeechRole.APP_PHRASE, phrase.text, phrase.text)
        val batch = startBatch(
            BatchRole.APP_PHRASE,
            null,
            listOf(message),
            listeningHint = phrase.listeningHint,
            protectedPhrase = phrase,
        )
        if (batch != null) return true
        isolated("transcript sink") { transcript.onReplyLine(phrase.text) }
        phrase.listeningHint?.let { planListening(it, phrase.text.length) }
        return false
    }

    /**
     * Speaks the next waiting phrase when nothing else holds it back; [callOver] skips the call
     * probe for the caller that just saw the call end. Returns true when a phrase started.
     */
    private fun flushHeld(callOver: Boolean = false): Boolean {
        if (activeSpeech != null || answerExpected()) return false
        if (!callOver && (callBusy() || dialSettling())) return false
        while (heldPhrases.isNotEmpty()) {
            val phrase = heldPhrases.removeFirst()
            if (heldPhrases.isEmpty()) cancelHeldPhraseTimer()
            if (speakAppPhrase(phrase)) return true
        }
        return false
    }

    /** True when a new app phrase has to queue instead of being spoken at once. */
    private fun mustWait(): Boolean {
        if (heldPhrases.isNotEmpty() || activeSpeech != null) return true
        return callBusy() || dialSettling() || answerExpected()
    }

    private fun dialSettling(): Boolean = clock() < dialSettlesAtMs

    /** Puts a protected phrase that did not finish back at the front of the waiting phrases. */
    private fun holdAgain(batch: SpeechBatch) {
        val phrase = batch.protectedPhrase ?: return
        if (batch.drained) return
        heldPhrases.addFirst(phrase)
        armHeldPhraseTimer()
    }

    /**
     * Looks at the waiting phrases again later, so one is spoken even when what held it never
     * reports its end.
     */
    private fun armHeldPhraseTimer() {
        if (heldPhraseTimer != null) return
        heldPhraseTimer = scheduler.schedule(HELD_PHRASE_RECHECK_MS) {
            locked { onHeldPhraseTimer() }
        }
    }

    private fun cancelHeldPhraseTimer() {
        heldPhraseTimer?.cancel()
        heldPhraseTimer = null
    }

    /**
     * Speaks a waiting phrase in a free moment. It never cuts audible speech, a turn, a question
     * or a listening window.
     */
    private fun onHeldPhraseTimer() {
        heldPhraseTimer = null
        if (heldPhrases.isEmpty()) return
        if (callBusy()) {
            heldPhrases.forEach { it.heldAtMs = clock() }
        } else {
            stopSilentSpeech()
            dropOutdatedPhrases()
            if (isFreeMoment()) flushHeld()
        }
        if (heldPhrases.isNotEmpty()) armHeldPhraseTimer()
    }

    /**
     * Stops speech outside a turn that was queued long ago and never made a sound: a speech queue
     * stopped outside the Stage never drains.
     */
    private fun stopSilentSpeech() {
        val batch = activeSpeech ?: return
        if (batch.role == BatchRole.TURN || batch.started.any { it }) return
        if (clock() - batch.queuedAtMs < HELD_PHRASE_RECHECK_MS) return
        holdAgain(batch)
        stopActiveSpeech(batch)
    }

    private fun dropOutdatedPhrases() {
        val outdated = heldPhrases.filter { clock() - it.heldAtMs > HELD_PHRASE_MAX_AGE_MS }
        outdated.forEach { phrase ->
            heldPhrases.remove(phrase)
            isolated("transcript sink") { transcript.onReplyLine(phrase.text) }
        }
    }

    /** True when no turn is under way, no window is open and the driver is not speaking. */
    private fun isFreeMoment(): Boolean {
        val turnUnderWay = activeTurn != null && activeTurn !== deferredTurnAfterPhrase
        return !turnUnderWay && listening == null && !driverSpeaking
    }

    /** True while a call rings or is active; a failing probe does not hold phrases back for ever. */
    private fun callBusy(): Boolean = isolated("call state") { callActive() } ?: false

    /** True while a question or card window waits for the driver's answer. */
    private fun answerExpected(): Boolean =
        listening?.let { !it.closeOnly && it.mode != ListeningMode.FOLLOW_UP } == true

    /** Stops [batch]; the callbacks it owes run once [locked] released the lock. */
    private fun stopActiveSpeech(batch: SpeechBatch) {
        if (activeSpeech === batch) activeSpeech = null
        isolated("speech stop") { speech.stop() }
        pendingCallbacks += dropBatchCallbacks(batch)
    }

    /**
     * Runs [block] under the Stage lock, then the callbacks it collected once this thread no
     * longer holds the lock: they reach into the inbox and other components with locks of their own.
     * Every change of speech, listening or turn goes through here, so the held card watch follows.
     */
    private inline fun <T> locked(block: () -> T): T {
        try {
            return synchronized(lock) {
                try {
                    block()
                } finally {
                    syncHeldCardWatch()
                }
            }
        } finally {
            runPendingCallbacks()
        }
    }

    /**
     * Times a message card that waits for its release while nothing happens: no speech, no
     * listening window and no running turn. After [HELD_CARD_IDLE_LIMIT_MS] of that the Stage
     * releases it itself; any activity starts the time over.
     */
    private fun syncHeldCardWatch() {
        val held = visible?.ttl?.takeIf { it.heldForExchange } ?: pendingShow?.ttl?.takeIf { it.heldForExchange }
        val isIdle = activeSpeech == null && listening?.closeOnly != false && activeTurn?.awaitingOutput != true
        val watched = held.takeIf { isIdle }
        if (watched === watchedHeldCard) return
        heldCardTimer?.cancel()
        watchedHeldCard = watched
        heldCardTimer = watched?.let { ttl ->
            scheduler.schedule(HELD_CARD_IDLE_LIMIT_MS) {
                locked { releaseAbandonedCard(ttl) }
            }
        }
    }

    private fun releaseAbandonedCard(ttl: CardTtl) {
        if (watchedHeldCard !== ttl) return
        ttl.heldForExchange = false
        syncCardPause()
    }

    private fun runPendingCallbacks() {
        if (Thread.holdsLock(lock)) return
        val due = synchronized(lock) { pendingCallbacks.toList().also { pendingCallbacks.clear() } }
        due.forEach { callback -> isolated("onDrained") { callback() } }
    }

    /**
     * Callbacks owed by a batch that stopped without draining. Caller holds the Stage lock. A
     * non-read-out app phrase with an `onDrained` callback counts as drained (ringing-call
     * announcement, CLL-01); a read-out never runs its `onDrained` (messages stay unread, MSG-03)
     * and runs its interrupted callback instead (MSG-09).
     */
    private fun dropBatchCallbacks(batch: SpeechBatch): List<() -> Unit> {
        if (batch.drained) return emptyList()
        batch.drained = true
        batch.wasStopped = true
        batch.messageCard = null
        // A call that took the speaker with its own speech did not come through [interrupt].
        if (pendingCall != null || callBusy()) batch.cutByCall = true
        val callbacks = ArrayList<() -> Unit>(1)
        if (batch.readOut) {
            readOutInterruptedCallbacks.remove(batch)?.let { callbacks += it }
        } else {
            batch.onDrained?.let { callbacks += it }
        }
        batch.onDrained = null
        return callbacks
    }

    /** The model text the driver actually heard: only started [SpeechRole.REPLY] messages of [batch]. */
    private fun heardText(batch: SpeechBatch?): String {
        if (batch == null) return ""
        return batch.messages
            .filterIndexed { index, message -> message.role == SpeechRole.REPLY && batch.started[index] }
            .joinToString(" ") { it.modelText }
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
                is StagedSurface.Close -> closeAllCards()
            }
        }
    }

    /**
     * Asks the surface to show [surface]'s card: the card becomes a pending candidate until the
     * surface reports it attached. A main-thread surface may report [CardSurfaceEvent.Attached]
     * synchronously from inside `showCard`, so the candidate is installed before the call. A
     * synchronous refusal (false) drops the candidate as `not_shown`; a posted attach failure
     * arrives as [CardSurfaceEvent.AttachFailed] and is dropped the same way. In both cases a
     * previously visible card keeps its own countdown.
     */
    private fun present(
        turn: TurnTimeline,
        surface: StagedSurface.Show,
        countdownAtShow: Boolean,
        isHeldForExchange: Boolean = false,
    ) {
        val card = surface.card
        // A candidate still waiting for its attach is superseded by this show: it is dropped and
        // the surface is told to hide it, while the confirmed visible card (if any) stays until
        // this card attaches.
        pendingShow?.let { dropPendingShow(it, CardHideReason.REPLACED) }
        val ttlMs = settings.cardTtlMs(isListOrConfirmation(card.kind))
        // A write confirmation must not stay up with buttons once its proposal expired.
        val isWriteConfirmation = card is ConfirmationCard && card.action.isV3Write
        val lifetimeMs = ProposalRegistry.PROPOSAL_TTL_MS.takeIf { isWriteConfirmation }
        val ttl = CardTtl(ttlMs, clock, scheduler, lifetimeMs) { onCardExpired(it) }
        ttl.heldForExchange = isHeldForExchange
        if (driverSpeaking || isHeldForExchange) ttl.setPaused(true)
        if (countdownAtShow) ttl.startCounting()
        val token = ++showSequence
        val candidate = PendingShow(
            token = token,
            card = card,
            trace = turn.trace,
            turnId = turn.turnId,
            ttl = ttl,
            isDefault = surface.isDefault,
        )
        pendingShow = candidate
        val accepted = isolated("card surface") {
            cardSurface.showCard(card, ttl.snapshot()) { event -> onCardSurfaceCallback(token, event) }
        } ?: false
        if (!accepted && pendingShow === candidate) cancelPendingShow(candidate)
    }

    /**
     * Applies one [CardSurfaceEvent] of the show attempt [token]. Events arrive on the main thread
     * — possibly synchronously from a main-thread `showCard` call — and take the Stage lock
     * briefly; events of an attempt that is no longer pending are stale and ignored.
     */
    private fun onCardSurfaceCallback(token: Long, event: CardSurfaceEvent) {
        locked {
            isolated("card surface callback") { applyCardSurfaceEvent(token, event) }
        }
    }

    private fun applyCardSurfaceEvent(token: Long, event: CardSurfaceEvent) {
        when (event) {
            is CardSurfaceEvent.Attached -> confirmAttached(token, event.cardId)
            is CardSurfaceEvent.AttachFailed -> confirmAttachFailed(token, event.cardId)
            is CardSurfaceEvent.Dismissed -> confirmDismissed(token, event.cardId)
        }
    }

    /**
     * The surface attached the pending candidate: it becomes the confirmed visible card. A still
     * visible previous card is hidden as [CardHideReason.REPLACED] (one that expired while the
     * candidate was pending was already hidden, so the new card names no replaced id), and the
     * candidate's current countdown snapshot is pushed to the surface.
     */
    private fun confirmAttached(token: Long, cardId: String) {
        val candidate = pendingShow?.takeIf { it.token == token && it.card.id == cardId } ?: return
        pendingShow = null
        val previous = visible
        if (previous != null) hideVisible(previous, CardHideReason.REPLACED, null)
        val visibleCard = SurfaceMapper.visibleCard(candidate.card)
        visible = VisibleEntry(candidate.card, visibleCard, candidate.trace, candidate.ttl, token)
        candidate.trace?.cardShown(candidate.card.id, candidate.card.kind, previous?.card?.id, clock())
        isolated("card surface") { cardSurface.updateCountdown(candidate.card.id, candidate.ttl.snapshot()) }
        emit(
            SurfaceEvent.Shown(
                candidate.card,
                visibleCard,
                candidate.turnId,
                previous?.card?.id,
                wallClock(),
                candidate.isDefault,
            ),
        )
        afterCardShown(candidate.card.kind)
    }

    /** A posted attach failed: the candidate never became visible and the previous card stays. */
    private fun confirmAttachFailed(token: Long, cardId: String) {
        val candidate = pendingShow?.takeIf { it.token == token && it.card.id == cardId } ?: return
        cancelPendingShow(candidate)
    }

    /** Anchor geometry destroyed the visible card: the Stage hides it as SURFACE_DISMISSED. */
    private fun confirmDismissed(token: Long, cardId: String) {
        val entry = visible?.takeIf { it.token == token && it.card.id == cardId } ?: return
        hideVisible(entry, CardHideReason.SURFACE_DISMISSED, null)
    }

    /**
     * Drops a pending candidate that never became visible and that the surface never attached:
     * its countdown stops and the Stage reports it dropped as [SurfaceDropReason.NOT_SHOWN]. A
     * previously visible card and its countdown are untouched.
     */
    private fun cancelPendingShow(candidate: PendingShow) {
        if (pendingShow === candidate) pendingShow = null
        candidate.ttl.cancel()
        candidate.trace?.cardHidden(candidate.card.id, SurfaceDropReason.NOT_SHOWN.wire, clock())
        emit(SurfaceEvent.Dropped(candidate.card, SurfaceDropReason.NOT_SHOWN, wallClock()))
    }

    /**
     * Drops a pending candidate the surface may already hold (its countdown expired, a newer card
     * superseded it, it was closed or the session ended): the surface is told to hide the card id
     * and the Stage reports it dropped as [dropReason] (default [SurfaceDropReason.NOT_SHOWN]),
     * never shown.
     */
    private fun dropPendingShow(
        candidate: PendingShow,
        hideReason: CardHideReason,
        dropReason: SurfaceDropReason = SurfaceDropReason.NOT_SHOWN,
    ) {
        if (pendingShow === candidate) pendingShow = null
        candidate.ttl.cancel()
        candidate.trace?.cardHidden(candidate.card.id, dropReason.wire, clock())
        isolated("card surface") { cardSurface.hideCard(candidate.card.id, hideReason) }
        emit(SurfaceEvent.Dropped(candidate.card, dropReason, wallClock()))
    }

    /** `close_card`: drops a pending candidate and hides the confirmed visible card as CLOSED. */
    private fun closeAllCards() {
        pendingShow?.let { dropPendingShow(it, CardHideReason.CLOSED) }
        visible?.let { hideVisible(it, CardHideReason.CLOSED, null) }
    }

    private fun hideVisible(
        entry: VisibleEntry,
        reason: CardHideReason,
        eventLine: String?,
        applyCardHideRule: Boolean = true,
    ) {
        if (visible === entry) visible = null
        entry.ttl.cancel()
        entry.trace?.cardHidden(entry.card.id, reason.wire, clock())
        isolated("card surface") { cardSurface.hideCard(entry.card.id, reason) }
        emit(SurfaceEvent.Hidden(entry.card, entry.visible, reason, wallClock()))
        if (eventLine != null) queueEvent(eventLine)
        // A card closed for an action skips the rule: the action owns the session's end.
        if (applyCardHideRule && reason != CardHideReason.REPLACED) afterCardHidden(entry.visible.kind)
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
        locked {
            // A timer that fired while a pause was taking the lock must not close the paused card.
            // No pause outlasts the card's lifetime.
            if (ttl.paused && !ttl.isLifetimeOver) return
            val entry = visible?.takeIf { it.ttl === ttl }
            if (entry != null) {
                val kind = entry.visible.kind
                val line = if (isListOrConfirmation(kind)) ConversationEvents.cardExpired(entry.card.id, kind) else null
                hideVisible(entry, CardHideReason.EXPIRED, line)
                return
            }
            val candidate = pendingShow?.takeIf { it.ttl === ttl } ?: return
            dropPendingShow(candidate, CardHideReason.EXPIRED)
        }
    }

    /**
     * Starts the countdown of the confirmed visible card and of a pending candidate whose anchor
     * audio ended (or that counts from show time); a visible card's new ring state is pushed to
     * the surface, a pending candidate receives its snapshot when it attaches.
     */
    private fun startVisibleCountdown() {
        val entry = visible
        if (entry != null) {
            val snapshot = entry.ttl.startCounting()
            if (snapshot != null) isolated("card surface") { cardSurface.updateCountdown(entry.card.id, snapshot) }
        }
        pendingShow?.ttl?.startCounting()
    }

    /**
     * Applies every reason to hold a card's countdown: the driver speaking, the card's own holds
     * ([setDriverPause], [setImageViewerOpen]) and, for a confirmation card, a driver turn that may
     * answer it still running.
     */
    private fun syncCardPause() {
        val answering = activeTurn?.let { it.holdsCardClock && it.awaitingOutput } == true
        val entry = visible
        if (entry != null) {
            val snapshot = applyPause(entry.ttl, entry.visible.kind, answering)
            if (snapshot != null && visible === entry) {
                isolated("card surface") { cardSurface.updateCountdown(entry.card.id, snapshot) }
            }
        }
        // A pending candidate's ring state is pushed to the surface when it attaches.
        pendingShow?.let { applyPause(it.ttl, it.card.kind, answering) }
    }

    private fun applyPause(ttl: CardTtl, kind: VisibleCardKind, answering: Boolean): CardCountdown? {
        val isConfirmation = kind == VisibleCardKind.CONFIRMATION
        val byDriver = ttl.heldByDriver && !isConfirmation
        val isHeld = byDriver || ttl.heldByViewer || ttl.heldForExchange
        val paused = driverSpeaking || isHeld || (answering && isConfirmation)
        return ttl.setPaused(paused, byDriver)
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

    private fun publishReplyPresented(turn: TurnTimeline, text: String) {
        isolated("reply presentation observer") {
            onReplyPresented(ReplyPresentation(turn.token, turn.turnId, text))
        }
    }

    // --- Listening ---

    private fun openListening(turn: TurnTimeline, readingChars: Int = 0) {
        val hint = if (turn.closeAfterSpeech) {
            ListeningHint.CLOSE_AFTER_SPEECH
        } else {
            turn.listeningHint ?: ListeningHint.STATEMENT
        }
        planListening(hint, readingChars, canOpenSession = !turn.isTyped)
    }

    /**
     * Replaces the listening window by the plan for [hint]. [readingChars] is the length of a
     * reply the driver can only read (0 when it was spoken): the plan then holds the session open
     * long enough to read it. [canOpenSession] is passed on to the voice layer with the window.
     */
    private fun planListening(hint: ListeningHint, readingChars: Int = 0, canOpenSession: Boolean = true) {
        cancelListening()
        // A card presented in this turn may still await its attach on the main thread: the window
        // is planned from the card the turn presented, as it was when a main-thread surface
        // attached it inline before the plan was computed (Section 4.10 card-linked listening).
        val kind = pendingShow?.card?.kind ?: visible?.visible?.kind
        val plan = listeningPolicy.plan(
            hint,
            kind,
            settings.followUpSeconds(),
            readingChars,
            settings.questionLongWait(),
        )
        // Closing now would cut the protected phrase: its drain closes instead.
        closeAfterPhrase = plan is ListeningPlan.Close && activeSpeech?.protectedPhrase != null
        if (closeAfterPhrase) return
        if (plan is ListeningPlan.Listen) sessionCloseAfterPhrase = null
        when (plan) {
            ListeningPlan.Close -> reportListening(ListeningOutput.Close)
            is ListeningPlan.CloseAfter -> {
                val hold = ListeningWindow(ListeningMode.FOLLOW_UP, plan.delayMs, closeOnly = true)
                listening = hold
                if (!driverSpeaking) scheduleListenTimer(hold)
            }
            is ListeningPlan.Listen -> {
                val window = ListeningWindow(plan.mode, plan.windowMs)
                listening = window
                if (!driverSpeaking) scheduleListenTimer(window)
                if (plan.mode != ListeningMode.FOLLOW_UP) armWindowCap(window)
                reportListening(ListeningOutput.Listen(plan.mode, plan.windowMs, canOpenSession))
            }
        }
    }

    /**
     * Arms [window]'s close timer for its full window. The timer starts when the window opens
     * and restarts from the driver's stop-speaking edge (Section 4.10: the window does not run
     * out while the driver is still talking).
     */
    private fun scheduleListenTimer(window: ListeningWindow) {
        window.timer?.cancel()
        keepQuestionCardFor(window)
        window.timer = scheduler.schedule(window.windowMs) {
            locked { if (listening === window) closeListening() }
        }
    }

    /** Sets the moment a question [window] ends at the latest, however often it restarts. */
    private fun armWindowCap(window: ListeningWindow) {
        val capMs = ProposalRegistry.ANSWER_WAIT_CAP_FACTOR * window.windowMs
        window.deadlineMs = clock() + capMs
        window.capTimer = scheduler.schedule(capMs) {
            locked { onWindowCapReached(window) }
        }
    }

    /** What [window] still has when it (re)starts now: its full length, or less near its cap. */
    private fun startingWindowMs(window: ListeningWindow): Long {
        val deadline = window.deadlineMs ?: return window.windowMs
        return (deadline - clock()).coerceIn(0L, window.windowMs)
    }

    /**
     * Ends a question [window] that noise or speech carried to its cap: the window closes with
     * the microphone, and the card it listened for expires with it. A list the driver paused
     * stays.
     */
    private fun onWindowCapReached(window: ListeningWindow) {
        if (listening !== window) return
        closeListening()
        if (window.mode != ListeningMode.CARD) return
        pendingShow?.takeIf { isListOrConfirmation(it.card.kind) }?.let {
            dropPendingShow(it, CardHideReason.EXPIRED)
        }
        val entry = visible?.takeIf { isListOrConfirmation(it.visible.kind) && !it.ttl.heldByDriver } ?: return
        val line = ConversationEvents.cardExpired(entry.card.id, entry.visible.kind)
        hideVisible(entry, CardHideReason.EXPIRED, line)
    }

    /**
     * With the longer wait after questions on, keeps the list or confirmation card of a CARD
     * [window] up at least as long as the window: its expiry would close the window and, for a
     * confirmation, cancel the proposal the driver may still say yes to.
     */
    private fun keepQuestionCardFor(window: ListeningWindow) {
        if (window.mode != ListeningMode.CARD || !settings.questionLongWait()) return
        val windowMs = startingWindowMs(window)
        pendingShow?.takeIf { isListOrConfirmation(it.card.kind) }?.ttl?.ensureRemaining(windowMs)
        val entry = visible?.takeIf { isListOrConfirmation(it.visible.kind) } ?: return
        val snapshot = entry.ttl.ensureRemaining(windowMs) ?: return
        isolated("card surface") { cardSurface.updateCountdown(entry.card.id, snapshot) }
    }

    private fun closeListening() {
        val window = listening ?: return
        listening = null
        window.cancelTimers()
        if (heldPhrases.isNotEmpty() && !callBusy()) {
            reportListening(ListeningOutput.Cancel)
            flushHeld()
        }
        closeAfterPhrase = activeSpeech?.protectedPhrase != null
        if (!closeAfterPhrase) reportListening(ListeningOutput.Close)
        notifyQuestionWindowClosed(window)
    }

    /**
     * Drops the open listening window without closing the microphone or the voice session: new
     * speech, a new turn, a pick, a confirmation, a barge-in or the session end replaced the
     * reason the window existed; the next reply opens a fresh window. Reported to the listening
     * sink as [ListeningOutput.Cancel] when a window was open, so the voice controller resets
     * its own window timer through the voice session port. A [ListeningWindow.closeOnly] hold
     * and a call with [report] false are dropped silently: the voice layer has no such window.
     */
    private fun cancelListening(report: Boolean = true) {
        val window = listening ?: return
        window.cancelTimers()
        listening = null
        if (report && !window.closeOnly) {
            reportListening(ListeningOutput.Cancel)
            notifyQuestionWindowClosed(window)
        }
    }

    private fun notifyQuestionWindowClosed(window: ListeningWindow) {
        if (window.closeOnly || window.mode != ListeningMode.QUESTION) return
        questionWindowClosedListeners.toList().forEach { listener ->
            isolated("question window closed listener") { listener() }
        }
    }

    /** A [ListeningWindow.closeOnly] hold is not a window the driver can answer in. */
    private fun reportListeningRestarted(window: ListeningWindow) {
        if (window.closeOnly) return
        isolated("listening restarted listener") { listeningRestarted?.invoke(startingWindowMs(window)) }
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
            locked { onAnnouncementStalled(pending) }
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
            locked { dialNow(pending) }
        }
    }

    private fun dialNow(pending: PendingCall) {
        if (pending.dialed) return
        pending.dialed = true
        pending.cancelTimers()
        if (pendingCall === pending) pendingCall = null
        // Set before dialling: a synchronous dialer may report the failure that clears it.
        dialSettlesAtMs = clock() + DIAL_SETTLE_MS
        val attempt = isolated("call dialer") { callDialer.dial(pending.request) }
        if (attempt == null) {
            dialSettlesAtMs = 0L
            queueEvent(StageEvents.callFailed(pending.request, REASON_DIAL_FAILED))
        }
    }

    private fun announcementName(pending: PendingCall): String = pending.announcement?.name ?: pending.request.name

    private fun isMoving(): Boolean = (isolated("live context") { liveContext.current() }?.movingKmh ?: 0) > 0

    private fun isListOrConfirmation(kind: VisibleCardKind): Boolean =
        kind == VisibleCardKind.LIST || kind == VisibleCardKind.CONFIRMATION

    /**
     * True when this card shows phone calendar content (D-1): event entity, event list and
     * calendar-write confirmation cards, plus the leave, briefing and running-late cards built
     * from calendar-derived initiatives. Those initiative producers keep these id prefixes.
     */
    private fun CardSpec.isCalendarDerived(): Boolean = when (this) {
        is EntityCard -> subject == EntityCardSubject.EVENT || ref.kind == EntityKind.EVENT
        is ListCard -> rows.any { row -> (row as? ListCardRow.Ref)?.ref?.kind == EntityKind.EVENT }
        is ConfirmationCard ->
            action == SensitiveActionKind.CALENDAR_WRITE || id.startsWith(LATE_CARD_ID_PREFIX)
        is InfoCard -> id.startsWith(LEAVE_CARD_ID_PREFIX) || id.startsWith(BRIEFING_CARD_ID_PREFIX)
        is MessageCard -> false
    }

    /**
     * True while a list or confirmation card is on screen: a Stage card, a pending candidate about
     * to attach or a system confirmation surface. The strip waits behind it (Section 4.12).
     */
    private fun dialogueSurfaceVisible(): Boolean {
        val kinds = listOfNotNull(
            SystemConfirmationSurfaces.visibleCard()?.kind,
            visible?.visible?.kind,
            pendingShow?.card?.kind,
        )
        return kinds.any(::isListOrConfirmation)
    }

    /**
     * True while a call is being announced or dialled, or the injected call state reports an
     * active call. A failing call-state probe counts as a call (fail-closed), so the strip chime
     * is held and Play stays disabled rather than chiming into a call.
     */
    private fun callInProgress(): Boolean =
        pendingCall != null || (isolated("call state") { callActive() } ?: true)

    private companion object {
        const val TAG = "AssistantStage"
        const val MAX_SPOKEN_OPTIONS = 3

        /** A message card keeps the newest lines of an exchange. */
        const val MAX_MESSAGE_CARD_LINES = 20
        const val MAX_TURN_SESSIONS = 16

        /** How often the waiting app phrases are looked at when nothing releases them. */
        const val HELD_PHRASE_RECHECK_MS = 60_000L

        /** Longest a waiting app phrase is still useful, not counting time spent in calls. */
        const val HELD_PHRASE_MAX_AGE_MS = 5 * 60_000L

        /** How long the phone may take to report a call just dialled. */
        const val DIAL_SETTLE_MS = 15_000L

        /** How long a held message card waits for its release while nothing happens. */
        const val HELD_CARD_IDLE_LIMIT_MS = 2 * 60_000L
        const val LEAVE_CARD_ID_PREFIX = "leave-card-"
        const val BRIEFING_CARD_ID_PREFIX = "briefing-card-"
        const val LATE_CARD_ID_PREFIX = "late-card-"
        const val MESSAGE_CARD_ID_PREFIX = "message-card-"
        const val REASON_AUDIO_DID_NOT_START = "audio did not start"
        const val REASON_PERMISSION_DENIED = "permission denied"
        const val REASON_DIAL_FAILED = "dial failed"
    }
}
