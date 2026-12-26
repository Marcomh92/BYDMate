package com.bydmate.app.assistant.voice

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.ports.MessageAnswerPort
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ReplyPresentation
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.SurfaceDropReason
import com.bydmate.app.assistant.stage.SurfaceEvent
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.di.AssistantApplicationScope
import com.bydmate.app.voice.SpeakerSeat
import com.bydmate.app.voice.VoiceJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps the voice session ([VoiceSessionPort]) and the card surface onto the assistant engine
 * and the [Stage] (Sections 4.3, 4.9, 4.10, 4.11).
 *
 * One turn runs at a time on the injected application scope. A new input (utterance, tapped
 * card button) cancels the running turn, interrupts the Stage — which stops
 * speech and drops staged surfaces, recording `your reply was interrupted after: "<heard>"`
 * when the driver cut a reply — and starts the next turn with its own Stage token. Turn outputs
 * are forwarded to the Stage together with the confirmation cards built for the turn's
 * [TurnOutput.confirmationProposals] (none when cards are off); the bridge keeps each card's
 * gate/entity binding and settles it as the Stage reports card transitions to [onSurfaceEvent].
 *
 * Presentations (Section 4.8, AV-04): when the Stage reports that a turn's model reply reached
 * the driver ([onReplyPresented]), the turn's `found` lookups named in that reply are recorded as
 * `SPOKEN_SINGLE` and, with cards off, the `multiple` options it names as `LIST_ITEM`. A tapped
 * list row records `PICKED` for its `CARD_TAP` turn.
 *
 * Voice confirmation (Section 4.9): a VOICE utterance that arrives while the post-reply
 * listening window is open ([Stage.isListeningWindowOpen]) for the turn that forwarded the last
 * output, and that turn left a confirmation proposal open, arms the conversation's gate for
 * that turn ([SensitiveActionGate.armVoiceConfirmation]).
 * The model's retry then confirms the proposal inside `check` — with cards off as well, where
 * no card is built and no proposal is dropped. When a turn confirmed an open proposal, its
 * still-open confirmation card closes as confirmed ([Stage.closeConfirmed]) before the output
 * is applied, for every state after confirming (`SENDING`/`CONFIRMED`/`DONE`/`FAILED`/`UNKNOWN`,
 * HAR-06), so no expired/unanswered or session-ended lines follow a confirmed action. The
 * proposal state — not the card — is the source of truth for a late tap: a tap whose proposal
 * is no longer open is ignored.
 *
 * Answer window and supersession (D-5, D-8): a voice turn records when its utterance started
 * ([VoiceSessionPort.utteranceStartedAtElapsedMs]) so `confirm` judges the answer's start, not
 * when the tool ran. Each v3 question proposal becomes presented and receives its
 * question-finished instant when the Stage's speech-drain `Listen` reaches the bridge
 * ([ProposalRegistry.onQuestionPresented], [ProposalRegistry.onQuestionFinished]), so the
 * answer window starts when the question finished playing even with cards off; the card's
 * `Shown` event also presents it. Registering a proposal or an app offer never supersedes an
 * open question.
 *
 * The voice layer is attached later with [attachSession]: the production wiring calls it with
 * the `VoiceController` (P4-U2), P2-T1 with a fake port, so the Hilt graph does not depend on
 * the voice implementation.
 *
 * Call answers (Section 4.7.3): every final utterance is checked against [AnswerMatcher] for
 * the driver's language before a turn starts; a matched intent is offered to the installed
 * [CallAnswerHandler] (incoming-call answer/decline while the ringing window is open, hang up
 * during a call, "be quiet"), and only when it is not consumed locally does the utterance
 * become a normal VOICE turn. Ringing cancels speech and the running turn through
 * [interruptForCall]. The ringing answer window is applied outside the Stage with
 * [openDirectWindow]: it asks for its own QUESTION answer session (falling back to the open
 * session when one already exists) and stays current only until a newer listening output, a
 * turn start or interruption, a session close or the session end replaces it, at which point
 * its owner is told through the revoke callback so it cancels its own timer;
 * [closeDirectWindow] closes the session only while that window is still current, so a turn
 * started during ringing is never cancelled by the ringing timer.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // bridge inputs, turn lifecycle, surface observer and confirmation binding helpers; ports are the constructor
@Singleton
class AssistantVoiceBridge @Inject constructor(
    private val engine: AssistantEngine,
    private val stage: Stage,
    private val store: ConversationStore,
    private val confirmationCards: ConfirmationCardFactory,
    private val settings: AssistantSettings,
    @AssistantApplicationScope private val scope: CoroutineScope,
    private val journal: VoiceJournal = VoiceJournal(),
) {

    private val turnLock = Any()
    private val surfaceLock = Any()
    private val portLock = Any()

    @Volatile
    private var activeTurn: ActiveTurn? = null
    private var port: VoiceSessionPort? = null
    private var portJobs: List<Job> = emptyList()
    private val confirmations = HashMap<String, ConfirmationBinding>()

    private val systemAnchorLock = Any()

    /**
     * Pending speech-end anchor of a v3 write proposal delivered as an app-created SYSTEM turn
     * (Section 4.8.5, AV-17 (d)): set by the SYSTEM deliverer before its turn output is forwarded
     * and consumed by the Stage's speech-end listening output.
     */
    private var pendingSystemAnchor: PendingSystemAnchor? = null

    /**
     * v3 question proposals of the turn whose output was last forwarded to the Stage and whose
     * spoken question has not finished playing yet (D-5). Consumed by the Stage's speech-end
     * listening output, which marks each as presented (superseding older ones) and stamps the
     * question-finished instant that starts the answer window. Guarded by [surfaceLock]; empty
     * when cards are on and the card was presented before speech drained (idempotent anyway).
     */
    private var pendingQuestions: List<PendingQuestion> = emptyList()

    /**
     * v3 question proposals the Stage's latest listening window can answer; their answer windows
     * grow with that window when it restarts. Replaced by every Stage `Listen`. Guarded by
     * [surfaceLock].
     */
    private var windowQuestions: List<PendingQuestion> = emptyList()

    /** Closed-vocabulary matcher of call answers and "be quiet" (Section 4.7.3). */
    private val answerMatcher = AnswerMatcher()

    /** Local call-answer handler consulted before a final utterance becomes a turn. */
    @Volatile
    private var callAnswerHandler: CallAnswerHandler = CallAnswerHandler.None

    /** Takes yes/no answers to the message queue's questions; set once it asks its first one. */
    @Volatile
    private var messageAnswers: MessageAnswerPort? = null

    private val directWindowLock = Any()

    /** Direct (non-Stage) listening window currently owning the microphone (Section 4.7.3). */
    private var directWindow: DirectWindow? = null

    /**
     * Local handling of a matched [AnswerMatcher] intent before it becomes a turn (Section
     * 4.7.3, Section 4.8.4). Returning true means the utterance was consumed locally and no
     * turn starts; false lets the normal VOICE turn run (for example a "yes" meant for a
     * confirmation question).
     */
    fun interface CallAnswerHandler {
        fun handle(intent: AnswerIntent): Boolean

        /**
         * True while the phone is ringing and no call is active (D-16): every utterance then goes
         * only to [handle] with a ringing vocabulary intent, and anything else is ignored without
         * starting a turn (plan CLL-02). Defaults to false for handlers without calls.
         */
        fun isRinging(): Boolean = false

        companion object {
            /** No local handling: every utterance becomes a turn. */
            val None: CallAnswerHandler = CallAnswerHandler { false }
        }
    }

    /**
     * Presentation log of the conversation whose last turn ran; captured outside the Stage lock
     * so the Stage's surface-event observer never touches [ConversationStore] while the Stage
     * lock is held (the store calls back into the Stage's `ScreenState`, so the observer must not
     * invert that lock order).
     */
    @Volatile
    private var presentationLog: PresentationLog? = null

    /**
     * Reply-presentation context of the turn whose output the bridge last forwarded to the Stage:
     * the lookup results of that turn, the presentation log of its conversation and the Stage
     * turn token they are recorded under. Captured outside the Stage lock so the Stage's reply
     * observer ([onReplyPresented]) never touches [ConversationStore] while the Stage lock is
     * held (the store calls back into the Stage's `ScreenState`, so the observer must not invert
     * that lock order). Cleared when an interruption or the session end stops the turn's speech,
     * so a late reply event can never match a stopped turn.
     */
    @Volatile
    private var replyLookups: TurnReplyLookups? = null

    /**
     * Conversation turn id of the last output forwarded to the Stage (that is, the turn whose
     * listening window is the one currently open): a voice confirmation arms only when an
     * open proposal belongs to this turn (Section 4.9), so a stale proposal left staged while
     * cards are off cannot be confirmed by a window that follows an unrelated turn.
     */
    @Volatile
    private var lastForwardedTurnId: Long? = null

    /**
     * Last listening state reported to the voice session for this session: null before the
     * first output and after the session ended, true while the last report was
     * [ListeningOutput.Listen], false once [ListeningOutput.Close] was sent.
     * [ListeningOutput.Cancel] only drops a window and leaves this flag unchanged, because the
     * session stays open. De-duplicates [closeVoiceSession] so one call never receives two
     * closes; reset at attach and session end so a later session starts clean.
     */
    @Volatile
    private var listeningOpen: Boolean? = null

    /**
     * Counts the listening outputs the Stage reported; an answer-session open that failed drops
     * the Stage window only while no newer output replaced the window it was opened for.
     * Guarded by [listeningOutputLock] together with that check and drop so a new output cannot
     * land between them.
     */
    private val listeningOutputCount = AtomicLong()

    /**
     * Serialises counting a listening output with the "still the latest output" check and Stage
     * window drop of a refused answer-session open, so a new output cannot land between them.
     */
    private val listeningOutputLock = Any()

    /**
     * Counts voice-session close requests (plan CLL-04): an answer session that was still opening
     * when a close arrived sees the changed count and closes itself instead of marking the
     * session open.
     */
    private val closeEpoch = AtomicLong()

    /** Counts what the driver does with the voice session: a turn, speech, a barge-in or its end. */
    private val sessionActivity = AtomicLong()

    init {
        stage.addQuestionUnavailableListener(::onQuestionWindowUnavailable)
        stage.setListeningRestartedListener(::extendWindowQuestions)
        stage.setMessagePlayInterrupt(::interruptForMessagePlay)
    }

    /** Gate, entity store, subject names and confirmed flag of one confirmation card on screen. */
    class ConfirmationBinding internal constructor(
        val card: ConfirmationCard,
        val proposal: Proposal,
        internal val gate: SensitiveActionGate,
        val entities: EntityStore,
        /** Driver-facing subject for the confirmation event line, e.g. `Anna de Vries`. */
        val name: String,
        /** Action words for the confirmation event line, e.g. `call`. */
        val actionLabel: String,
    ) {
        /** True once the confirmation was accepted by tap or voice; the card must not settle the proposal again. */
        @Volatile
        internal var confirmed: Boolean = false
    }

    private class ActiveTurn(
        val token: Long,
        val voiceGate: SensitiveActionGate?,
        val startedAtMs: Long = System.currentTimeMillis(),
    ) {
        @Volatile
        var discardOutput: Boolean = false

        @Volatile
        var job: Job? = null
    }

    /** A direct (non-Stage) listening window and the callback that revokes it (Section 4.7.3). */
    private class DirectWindow(val owner: Any, val onRevoked: () -> Unit)

    /**
     * The v3 write proposal [ref] delivered as a SYSTEM turn [presentedTurnId] whose question
     * listening window is awaited. [windowAnchored] turns true when the Stage's speech-end
     * `Listen` extends the window; until then a new turn or interruption abandons the proposal.
     */
    private class PendingSystemAnchor(
        val gate: SensitiveActionGate,
        val ref: String,
        val presentedTurnId: Long,
        var windowAnchored: Boolean = false,
    )

    /** A v3 proposal question whose speech has not drained yet (D-5). */
    private class PendingQuestion(val gate: SensitiveActionGate, val ref: String)

    private class RegisteredBindings(
        val surfaces: List<SurfaceRequest>,
        val bindings: List<ConfirmationBinding>,
    )

    /**
     * Attaches the voice session [port] and starts collecting its streams on the bridge scope:
     * utterances, barge-ins, session end and driver-speaking state. Attaching again cancels the
     * previous collectors first. The callbacks are dispatched from the port's flows, so the
     * ring's current [VoiceSessionPort.driverSpeaking] value is applied as soon as collection
     * starts.
     */
    fun attachSession(port: VoiceSessionPort) {
        revokeDirectWindow()
        val previous: List<Job>
        synchronized(portLock) {
            previous = portJobs
            this.port = port
            listeningOpen = null
            val jobs = mutableListOf(
                collectFrom(port, "utterances", { it.utterances }, ::onUtterance),
                collectFrom(port, "sessionEnded", { it.sessionEnded }, { onSessionEnded() }),
                collectFrom(port, "bargeIns", { it.bargeIns }, { onBargeIn() }),
                collectFrom(port, "localUtterances", { it.localUtterances }, { stage.dropListeningWindow() }),
                collectFrom(port, "driverSpeaking", { it.driverSpeaking }, ::onDriverSpeaking),
            )
            portJobs = jobs
        }
        previous.forEach { it.cancel() }
    }

    /** Stops collecting the attached port; turns already started keep running. */
    fun detachSession() {
        revokeDirectWindow()
        val previous = synchronized(portLock) {
            port = null
            portJobs.also { portJobs = emptyList() }
        }
        previous.forEach { it.cancel() }
    }

    /** Starts a CARD_TAP or CARD_ACTION turn for a tapped card element (Section 4.11). */
    fun startTapTurn(input: TurnInput) {
        submitTurn(input, userLine = null)
    }

    /**
     * The driver tapped a second card element while another tap was still in flight: the tap
     * is ignored (Section 4.11) and the voice layer may play its busy earcon
     * ([VoiceSessionPort.onTapIgnored]). Ignored while no session is attached; never blocks.
     */
    fun onTapIgnored() {
        val session = synchronized(portLock) { port } ?: return
        runCatching { session.onTapIgnored() }
            .onFailure { error -> Log.w(TAG, "tap-ignored feedback failed", error) }
    }

    /**
     * Closes the voice session after a started call was announced and dialed (Section 4.9).
     * Skips the close when the session's last listening report was already [ListeningOutput.Close],
     * so one call never closes the port twice; the flag is reset when a session is attached and
     * when one ends ([onSessionEnded]), so the next session's close is never skipped. A direct
     * listening window ([openDirectWindow]) is revoked first, since closing the session ends it.
     * While a protected app phrase is spoken (a write result, contract C5) the close waits for
     * it, unless the driver speaks or presses first.
     */
    fun closeVoiceSession() {
        if (stage.deferUntilAppPhraseDone(::closeVoiceSessionImmediately)) return
        closeVoiceSessionImmediately()
    }

    /**
     * Identifies the open voice session and what the driver did in it so far, for a later
     * [closeVoiceSession] with this token; null when no session is open.
     */
    fun voiceSessionToken(): Long? {
        val session = synchronized(portLock) { port } ?: return null
        return if (session.isSessionOpen) sessionActivity.get() else null
    }

    /**
     * Closes the voice session [token] was taken from ([voiceSessionToken]). Does nothing when
     * none was open then, or when it ended or the driver used it since, so work that finishes
     * late never cuts off a newer session or turn.
     */
    fun closeVoiceSession(token: Long?) {
        if (token == null || token != sessionActivity.get()) return
        closeVoiceSession()
    }

    /**
     * A call became active (plan CLL-04): stops all assistant speech and the running turn and
     * closes the voice session at once. The close is always sent, since a session may still be
     * warming up unknown to the bridge; the port ignores it when there is nothing to close.
     * Protected app phrases wait until the call is over.
     */
    fun stopForCall() {
        interruptStage(forCall = true)
        val session = synchronized(portLock) {
            val current = port ?: return
            closeEpoch.incrementAndGet()
            listeningOpen = false
            current
        }
        sendClose(session)
    }

    private fun closeVoiceSessionImmediately() {
        revokeDirectWindow()
        closeVoiceSessionNow()
    }

    private fun closeVoiceSessionNow() {
        val session = synchronized(portLock) {
            val current = port ?: return
            closeEpoch.incrementAndGet()
            if (listeningOpen == false) return
            listeningOpen = false
            current
        }
        sendClose(session)
    }

    private fun sendClose(session: VoiceSessionPort) {
        runCatching { session.applyListening(ListeningOutput.Close) }
            .onFailure { error -> Log.w(TAG, "close voice session failed", error) }
    }

    /**
     * Applies a listening window opened outside the Stage — the ringing answer window
     * (Section 4.7.3) — owned by the caller's opaque [owner] token and registers [onRevoked].
     * The window counts as the latest listening output only until a newer output is applied
     * through [applyListening], the session is closed ([closeVoiceSession]), the Stage is
     * interrupted or a turn starts ([submitTurn], [interruptForCall], [interruptForTap], a
     * barge-in), or the session ends. The bridge then drops the window and calls [onRevoked]
     * once, so the owner cancels its own timer and stops treating answers as the call's. A
     * previously open direct window is revoked first. A direct window is requested outside the
     * Stage (the ringing answer prompt), so it always asks the voice layer for its own question
     * session: the port's session may be open in another mode or unknown ([isSessionOpen]),
     * and the answer window must be set up in QUESTION mode for its full window. When the port
     * refuses to start a fresh session because one is already open, the window is applied to that
     * open session instead. Close it normally with [closeDirectWindow] and the same [owner].
     */
    fun openDirectWindow(owner: Any, output: ListeningOutput.Listen, onRevoked: () -> Unit) {
        val window = DirectWindow(owner, onRevoked)
        val previous = synchronized(directWindowLock) {
            val old = directWindow
            directWindow = window
            old
        }
        previous?.let { invokeDirectWindowRevoker(it.onRevoked) }
        applyListeningOutput(output, forceAnswerSession = true)
    }

    /**
     * Closes the voice session when the direct window opened for [owner] is still the current
     * one. Returns false when the window was revoked or replaced (or never opened), leaving the
     * session and any newer window alone, so a ringing timeout never closes the microphone under
     * a turn.
     */
    fun closeDirectWindow(owner: Any): Boolean {
        val closed = synchronized(directWindowLock) {
            if (directWindow?.owner !== owner) return false
            directWindow = null
            true
        }
        closeVoiceSessionNow()
        return closed
    }

    /** Drops the current direct window (if any) and tells its owner; never touches the session. */
    private fun revokeDirectWindow() {
        val window = synchronized(directWindowLock) {
            val old = directWindow
            directWindow = null
            old
        }
        if (window != null) invokeDirectWindowRevoker(window.onRevoked)
    }

    private fun invokeDirectWindowRevoker(onRevoked: () -> Unit) {
        runCatching { onRevoked() }
            .onFailure { error -> Log.w(TAG, "direct window revoke failed", error) }
    }

    /**
     * Applies the Stage's microphone guidance (Section 4.10) to the attached voice session;
     * ignored while no session is attached. Called on the Stage's thread under its lock, so
     * the port must not block. [ListeningOutput.Cancel] is forwarded like the others but leaves
     * [listeningOpen] as it is: it resets the controller's window timer without closing the
     * session. A [ListeningOutput.Close] while no session is open does not mark the flag, so it
     * cannot make the next session's [closeVoiceSession] skip.
     *
     * A [ListeningOutput.Listen] first extends the window of a proposal delivered as a SYSTEM
     * turn ([anchorSystemProposalWindow]), then gives every v3 write proposal it can answer the
     * planned microphone window, whatever its listening mode; their answer windows also follow a
     * restart of it ([extendWindowQuestions]). Any other output abandons a delivered SYSTEM
     * proposal whose question window never opened ([onListeningNotOpen]).
     *
     * A [ListeningOutput.Listen] while no voice session is open (a card tap after the session
     * closed) goes through [openAnswerSession] instead; [listeningOpen] then stays null unless a
     * session was opened.
     *
     * When no port is attached at all, a QUESTION or CARD `Listen` still drops the Stage's
     * window so a question window does not stay open without a microphone and `no_listen` is
     * recorded (Section 4.8.5).
     *
     * A direct (call) listening window ([openDirectWindow]) is revoked first: this output
     * becomes the latest listening window.
     */
    fun applyListening(output: ListeningOutput) {
        revokeDirectWindow()
        applyListeningOutput(output)
    }

    /**
     * Applies [output] to the attached voice session without revoking a direct window. With
     * [forceAnswerSession] a [ListeningOutput.Listen] goes through [openAnswerSession] even while
     * the port reports an open session, so a direct (ringing) window always asks for QUESTION
     * listening rather than inheriting whatever mode the open session was in.
     */
    private fun applyListeningOutput(output: ListeningOutput, forceAnswerSession: Boolean = false) {
        if (output !is ListeningOutput.Listen) {
            clearPendingQuestions()
            onListeningNotOpen()
        } else if (!forceAnswerSession) {
            // A direct (ringing) window listens for the call only: it is no answer window of a
            // proposal question.
            val asked = finishPendingQuestions()
            anchorSystemProposalWindow(output)
            trackWindowQuestions(asked)
            extendWindowQuestions(output.windowMs)
        }
        val session = synchronized(portLock) { port }
        if (session == null) {
            if (output is ListeningOutput.Listen &&
                (output.mode == ListeningMode.QUESTION || output.mode == ListeningMode.CARD)
            ) {
                stage.dropListeningWindow()
            }
            return
        }
        val outputNumber = synchronized(listeningOutputLock) { listeningOutputCount.incrementAndGet() }
        if (output is ListeningOutput.Listen && (forceAnswerSession || !session.isSessionOpen)) {
            openAnswerSession(session, output, outputNumber, fallbackWhenOpen = forceAnswerSession)
            return
        }
        synchronized(portLock) {
            when (output) {
                is ListeningOutput.Listen -> listeningOpen = true
                ListeningOutput.Close -> if (session.isSessionOpen) listeningOpen = false
                ListeningOutput.Cancel -> Unit
            }
        }
        runCatching { session.applyListening(output) }
            .onFailure { error -> Log.w(TAG, "apply listening failed", error) }
    }

    /**
     * Opens a session for the answer to a question a card tap raised after the voice session
     * closed. Only a question ([ListeningMode.QUESTION] or [ListeningMode.CARD]) of a turn that
     * [ListeningOutput.Listen.canOpenSession] opens the microphone: a CARD window for the Stage
     * window [ListeningOutput.Listen.windowMs] follows the follow-up setting (0 seconds keeps the
     * microphone closed), while a QUESTION window is the app-question window of Section 4.8.5
     * and opens for its window regardless of the follow-up setting. A statement or a typed turn
     * never opens it. The port opens the session on the bridge scope so the Stage thread never
     * blocks. A [SessionOpenResult.OPENED] session becomes the listening bridge ([listeningOpen]
     * true) unless a close arrived while it opened; a [SessionOpenResult.WARMING_UP] keeps the
     * Stage window while the session may still open on its own (and closes the warm-up when a
     * close arrived meanwhile); a [SessionOpenResult.REFUSED] drops the Stage's window (unless a
     * newer listening output, [outputNumber], replaced it) so it does not stay "open" without a
     * microphone; the Stage reports the dropped question as `no_listen`. With [fallbackWhenOpen]
     * (a direct window) a refusal while the port already has a session open applies the window to
     * that session instead, so it still listens in the requested mode for the full window.
     */
    private fun openAnswerSession(
        session: VoiceSessionPort,
        listen: ListeningOutput.Listen,
        outputNumber: Long,
        fallbackWhenOpen: Boolean = false,
    ) {
        val epoch = synchronized(portLock) {
            listeningOpen = null
            closeEpoch.get()
        }
        val isQuestion = listen.mode == ListeningMode.QUESTION || listen.mode == ListeningMode.CARD
        val followUpMs = settings.followUpSeconds() * MILLIS_PER_SECOND
        // A CARD window (a card tap) waits for the follow-up setting; a QUESTION window is the
        // app-question window of Section 4.8.5 and opens for its full windowMs regardless,
        // including with follow-up 0 (the Stage supplies QUESTION_LISTEN_MS / RING_ANSWER_LISTEN_MS).
        val mayOpen = listen.canOpenSession && isQuestion &&
            (listen.mode == ListeningMode.QUESTION || followUpMs > 0L)
        scope.launch {
            val result = if (!mayOpen) {
                SessionOpenResult.REFUSED
            } else {
                runCatching { session.openSession(listen.mode, listen.windowMs) }
                    .onFailure { error -> Log.w(TAG, "open answer session failed", error) }
                    .getOrDefault(SessionOpenResult.REFUSED)
            }
            when (result) {
                SessionOpenResult.OPENED -> markAnswerSessionOpened(session, epoch)
                SessionOpenResult.WARMING_UP -> if (closeArrivedDuringOpen(session, epoch)) {
                    closeAnswerSession(session)
                }
                SessionOpenResult.REFUSED -> onAnswerOpenRefused(
                    session,
                    listen,
                    outputNumber,
                    fallbackWhenOpen,
                    epoch,
                )
            }
        }
    }

    /**
     * Handles a refused answer-session open: a direct window ([fallbackWhenOpen]) is applied to
     * an already-open session in its requested mode when no newer listening output replaced it;
     * otherwise the Stage's window is dropped only when no microphone is open, so it does not
     * stay "open" without a session and the Stage reports the dropped question as `no_listen`.
     */
    private fun onAnswerOpenRefused(
        session: VoiceSessionPort,
        listen: ListeningOutput.Listen,
        outputNumber: Long,
        fallbackWhenOpen: Boolean,
        epoch: Long,
    ) {
        val sessionOpen = session.isSessionOpen
        synchronized(listeningOutputLock) {
            if (listeningOutputCount.get() != outputNumber) return
            if (!sessionOpen) {
                stage.dropListeningWindow()
                return
            }
            if (!fallbackWhenOpen) return
        }
        synchronized(portLock) {
            if (port !== session || closeEpoch.get() != epoch) return
            listeningOpen = true
        }
        runCatching { session.applyListening(listen) }
            .onFailure { error -> Log.w(TAG, "apply direct window to open session failed", error) }
    }

    /**
     * Records an open answer session as the listening bridge, or closes it again when a close
     * arrived while it was opening (CLL-04: the session was still starting during a call).
     */
    private fun markAnswerSessionOpened(session: VoiceSessionPort, epoch: Long) {
        val closedMeanwhile = synchronized(portLock) {
            if (port === session && closeEpoch.get() == epoch) {
                listeningOpen = true
                false
            } else {
                true
            }
        }
        if (closedMeanwhile) closeAnswerSession(session)
    }

    /** True when the port detached or a close arrived while the answer session was opening. */
    private fun closeArrivedDuringOpen(session: VoiceSessionPort, epoch: Long): Boolean =
        synchronized(portLock) { port !== session || closeEpoch.get() != epoch }

    private fun closeAnswerSession(session: VoiceSessionPort) {
        runCatching { session.applyListening(ListeningOutput.Close) }
            .onFailure { error -> Log.w(TAG, "close opened session failed", error) }
    }

    /**
     * Observes the Stage's card transitions (Sections 4.10, 4.11): records entity/list
     * presentations in the presentation log captured for the turn, marks a confirmation
     * proposal shown when its card appears, and settles the gate when a confirmation card
     * expires, is replaced, is dropped, is dismissed by the driver or closes with the session
     * end. Only [SurfaceEvent.Shown] marks a proposal shown or records a presentation: a card
     * the surface refused arrives as [SurfaceEvent.Dropped] with
     * [SurfaceDropReason.NOT_SHOWN] and leaves a confirmation proposal staged for the
     * spoken-question voice fallback (Section 4.9).
     *
     * Called on the Stage thread while the Stage lock is held: never blocks, never calls back
     * into the Stage and never touches [ConversationStore] (lock-order contract: the store
     * calls the Stage's `ScreenState` under its monitor).
     */
    fun onSurfaceEvent(event: SurfaceEvent) {
        when (event) {
            is SurfaceEvent.Shown -> onShown(event)
            is SurfaceEvent.Hidden -> onHidden(event)
            is SurfaceEvent.Dropped -> onDropped(event)
        }
    }

    /**
     * Finishes the spoken questions of the last forwarded turn when the Stage reports the
     * listening window its speech drain opened (D-5). Each pending v3 proposal becomes presented
     * ([ProposalRegistry.onQuestionPresented], the sole supersession point: the question has now
     * been asked) and receives the speech-drain instant as its question-finished time
     * ([ProposalRegistry.onQuestionFinished]), which starts the answer window even with cards
     * off. While cards are on, the card's [onShown] marks the proposal presented earlier; a
     * repeated presentation changes nothing. Called on the Stage thread under its lock, and on a
     * voice barge-in or a new spoken turn ([interruptStage]) so a question cut short still has
     * its answer window; never calls back into the Stage and never touches [ConversationStore].
     * Returns the questions it finished.
     */
    private fun finishPendingQuestions(): List<PendingQuestion> {
        val questions = synchronized(surfaceLock) {
            val pending = pendingQuestions
            pendingQuestions = emptyList()
            pending
        }
        questions.forEach { question ->
            val atMs = question.gate.nowMs()
            question.gate.registry.onQuestionPresented(question.ref, atMs)
            question.gate.registry.onQuestionFinished(question.ref, atMs, questionAnswerWindowMs())
        }
        return questions
    }

    /**
     * Keeps the proposals the new listening window can answer: the [asked] questions, the v3
     * proposals of the bound confirmation cards and a delivered SYSTEM proposal.
     */
    private fun trackWindowQuestions(asked: List<PendingQuestion>) {
        val system = synchronized(systemAnchorLock) {
            pendingSystemAnchor?.let { PendingQuestion(it.gate, it.ref) }
        }
        synchronized(surfaceLock) {
            val onCards = confirmations.values
                .filter { it.card.action.isV3Write }
                .mapNotNull { binding -> binding.proposal.ref?.let { PendingQuestion(binding.gate, it) } }
            windowQuestions = asked + onCards + listOfNotNull(system)
        }
    }

    /**
     * Lets the proposals of the open listening window be answered for [windowMs] from now: the
     * Stage opened that window, or restarted it after driver speech or noise. Called on the Stage
     * thread under its lock; never calls back into the Stage.
     */
    private fun extendWindowQuestions(windowMs: Long) {
        val questions = synchronized(surfaceLock) { windowQuestions }
        questions.forEach { question ->
            question.gate.registry.extendAnswerWindow(question.ref, question.gate.nowMs(), windowMs)
        }
    }

    /** How long a spoken question waits for its answer under the current setting. */
    private fun questionAnswerWindowMs(): Long =
        AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, settings.questionLongWait())

    /** Drops the pending question list without finishing anything (interrupted or unopened). */
    private fun clearPendingQuestions() {
        synchronized(surfaceLock) { pendingQuestions = emptyList() }
    }

    /**
     * Collects the v3 proposals of a completed driver turn whose question the coming speech asks
     * (D-5), including with cards off (no card surface is involved there).
     */
    private fun pendingQuestionsFor(output: TurnOutput): List<PendingQuestion> {
        if (output.outcome != TurnOutcome.COMPLETED) return emptyList()
        val gate = output.capabilityScope?.gate ?: return emptyList()
        val questions = ArrayList<PendingQuestion>()
        output.confirmationProposals.forEach { proposal ->
            val ref = proposal.ref
            if (proposal.action.isV3Write && ref != null && proposal.state == ProposalState.SHOWN) {
                questions += PendingQuestion(gate, ref)
            }
        }
        return questions
    }

    /**
     * Arms the speech-end anchor of the v3 write proposal [ref] that the SYSTEM turn
     * [presentedTurnId] delivers (Section 4.8.5, AV-17 (d)): the deliverer calls this after
     * anchoring the proposal to the delivered turn and before forwarding the turn output, so the
     * Stage's speech-end [ListeningOutput.Listen] extends the proposal's listening window to the
     * planned microphone window. A previous pending anchor that never received its window is
     * abandoned first, because its speech was replaced without a question window.
     */
    fun awaitSystemProposalWindow(gate: SensitiveActionGate, ref: String, presentedTurnId: Long) {
        val previous = synchronized(systemAnchorLock) {
            val old = pendingSystemAnchor
            pendingSystemAnchor = PendingSystemAnchor(gate, ref, presentedTurnId)
            old
        }
        if (previous != null && !previous.windowAnchored) previous.gate.registry.abandonShown(previous.ref)
    }

    /**
     * Releases the pending SYSTEM proposal anchor because a new SYSTEM turn replaced the speech
     * that carried it: a proposal whose question window never opened is abandoned (AV-17 (d)).
     */
    fun onSystemTurnStarting() {
        releaseSystemProposalAnchor()
    }

    /**
     * Drops the pending anchor of [ref] and abandons its proposal when the Stage refused the
     * delivered turn output, so no listening window opens and a later `confirm` cannot pass
     * (AV-17 (d)). Called by the SYSTEM deliverer.
     */
    fun discardSystemProposal(gate: SensitiveActionGate, ref: String) {
        synchronized(systemAnchorLock) {
            val current = pendingSystemAnchor
            if (current != null && current.gate === gate && current.ref == ref) pendingSystemAnchor = null
        }
        gate.registry.abandonShown(ref)
    }

    /**
     * Extends the listening window of the app-created proposal delivered as a SYSTEM turn to the
     * microphone window the Stage planned at speech end (AV-17 (d)): the proposal is anchored at
     * delivery with its presentation recorded (max-extending the provisional window to the
     * delivery instant), and this speech-end [Listen] extends it by the planned microphone
     * window. A repeated [Listen] leaves the anchored window unchanged. Never blocks and never
     * touches [ConversationStore] (called on the Stage thread under its lock).
     */
    private fun anchorSystemProposalWindow(listen: ListeningOutput.Listen) {
        val pending = synchronized(systemAnchorLock) {
            val current = pendingSystemAnchor ?: return
            if (current.windowAnchored) return
            current.windowAnchored = true
            current
        }
        val atMs = pending.gate.nowMs()
        // The question was just asked (its speech drained): supersede older unresolved
        // proposals (and disarm older v2 confirmations for an app offer, HAR-16), anchor to the
        // delivered SYSTEM turn and start the answer window at the speech-drain instant (D-5).
        pending.gate.registry.onQuestionPresented(pending.ref, atMs)
        pending.gate.anchorSystemProposal(pending.ref, pending.presentedTurnId, atMs + listen.windowMs, atMs)
        pending.gate.registry.onQuestionFinished(pending.ref, atMs, questionAnswerWindowMs())
    }

    /**
     * A SYSTEM turn asked the driver a question without a write proposal: older open v2
     * confirmations are disarmed so a later "ja" cannot answer the wrong question (HAR-16), and
     * an older unresolved v3 proposal is superseded. Called by the SYSTEM deliverer when it
     * delivers a question; not on Stage's thread and never under the Stage lock.
     */
    fun onSystemQuestionPresented() {
        val gate = store.current()?.gate ?: return
        val atMs = gate.nowMs()
        gate.registry.onSystemQuestionPresented(atMs)
    }

    /**
     * The Stage reported an output that opens no listening window (or cancelled the window): a
     * pending SYSTEM proposal whose question window never opened is abandoned so a later
     * `confirm` cannot pass (AV-17 (d)); an already anchored proposal keeps its window.
     */
    private fun onListeningNotOpen() {
        val pending = synchronized(systemAnchorLock) {
            pendingSystemAnchor.also { pendingSystemAnchor = null }
        } ?: return
        if (!pending.windowAnchored) pending.gate.registry.abandonShown(pending.ref)
    }

    /**
     * Drops the pending SYSTEM proposal anchor when its turn is replaced, interrupted or the
     * session ends: an unanchored proposal is abandoned (its question window never opened). Only
     * the proposal registry is touched; never called on the Stage thread under its lock.
     */
    private fun releaseSystemProposalAnchor() {
        val pending = synchronized(systemAnchorLock) {
            pendingSystemAnchor.also { pendingSystemAnchor = null }
        } ?: return
        if (!pending.windowAnchored) pending.gate.registry.abandonShown(pending.ref)
    }

    /**
     * The Stage dropped a QUESTION listening window because the voice layer could not open a
     * session (`no_listen`, Section 4.8.5): the app-created proposal delivered with it can no
     * longer be answered, so it is abandoned and a later `confirm` fails with `cancelled`
     * (AV-17 (d)). Called on the Stage thread under its lock; never touches the Stage or
     * [ConversationStore].
     */
    private fun onQuestionWindowUnavailable() {
        val pending = synchronized(systemAnchorLock) {
            pendingSystemAnchor.also { pendingSystemAnchor = null }
        } ?: return
        pending.gate.registry.abandonShown(pending.ref)
    }

    /**
     * The Stage's turn reply reached the driver: its audio started, or the turn was displayed
     * only (TTS off or a typed turn; Section 4.8, AV-04). Records each `found` lookup of that turn
     * whose name [ReplyPresentation.text] mentions as `SPOKEN_SINGLE`, and — with cards off — each
     * `multiple` option it names as `LIST_ITEM`, so a follow-up `call` or other sensitive action
     * is allowed by voice presentation. A presentation of another turn (a token or turn id that
     * does not match the last forwarded output) is ignored.
     *
     * Called on the Stage thread while the Stage lock is held: never blocks, never touches
     * [ConversationStore] and never calls back into the Stage.
     */
    fun onReplyPresented(event: ReplyPresentation) {
        val lookups = replyLookups ?: return
        if (lookups.turnToken != event.turnToken || lookups.turnId != event.turnId) return
        lookups.found.forEach { found -> lookups.log.recordReply(found, event.text, lookups.turnId) }
        if (lookups.cardsOff) lookups.log.recordReplyListItems(lookups.matches, event.text, lookups.turnId)
    }

    /**
     * The gate/entity binding of the confirmation card [cardId] while it is on screen, or null
     * when the card is not one of this bridge's confirmation cards.
     */
    fun confirmationBinding(cardId: String): ConfirmationBinding? =
        synchronized(surfaceLock) { confirmations[cardId] }

    /** Installs the local call-answer handler consulted on final utterances (Section 4.7.3). */
    fun setCallAnswerHandler(handler: CallAnswerHandler) {
        callAnswerHandler = handler
    }

    /** True while a turn of the driver runs, also one without a voice session. Lock-free. */
    val isTurnRunning: Boolean
        get() = activeTurn?.let { !it.discardOutput && it.job?.isActive != false } == true

    /**
     * Stops a message question whose chat is gone, with its listening window and the voice
     * session it holds open. Does nothing while the driver speaks or a turn runs: the session
     * then belongs to them.
     */
    fun withdrawMessageQuestion() {
        val isDriverSpeaking = synchronized(portLock) { port }?.driverSpeaking?.value == true
        if (isDriverSpeaking || isTurnRunning) return
        interruptStage()
        closeVoiceSession()
    }

    /** Installs the taker of answers to the message queue's questions. */
    fun setMessageAnswers(answers: MessageAnswerPort) {
        messageAnswers = answers
        answers.attachBridgeLock { Thread.holdsLock(turnLock) }
        answers.attachSession {
            voiceSessionToken()?.let { token ->
                val close = {
                    val mayClose = !isTurnRunning
                    if (mayClose) closeVoiceSession(token)
                    mayClose
                }
                close
            }
        }
    }

    /**
     * True while the phone rings and the ringing answer path owns utterance routing (plan
     * CLL-02/D-16): the voice controller then skips its local command resolvers so a ringing
     * prompt cannot execute music, volume, navigation or vehicle commands. False with calls off,
     * where no ringing prompt runs and local commands keep working.
     */
    fun isRingingCall(): Boolean = callAnswerHandler.isRinging()

    /**
     * True when the attached voice port can really open the microphone now (plan CLL-09): the
     * ringing-call answer window is offered only then. False when no port is attached or the port
     * reports [VoiceSessionPort.canListen] false.
     */
    fun canOpenMicrophone(): Boolean {
        val session = synchronized(portLock) { port } ?: return false
        return runCatching { session.canListen() }.getOrDefault(false)
    }

    /**
     * One voice utterance: the call-answer handler gets the first refusal (Section 4.7.3);
     * otherwise interrupts speech or a running turn and starts a VOICE turn. While the phone
     * rings (D-16) only its ringing vocabulary reaches the handler and every other utterance is
     * ignored without starting a turn (plan CLL-02). Short "be quiet" words are matched only
     * while a Stage prompt is active (SET-07, CLL-18). A yes or no to an open question of the
     * message queue is applied by the app and starts no turn either.
     */
    private fun onUtterance(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val language = settings.voiceLanguage()
        if (callAnswerHandler.isRinging()) {
            answerMatcher.matchRinging(language, trimmed)?.let { callAnswerHandler.handle(it) }
            return
        }
        // Short "be quiet" words are taken only while an assistant prompt is active (SET-07,
        // CLL-18); idle single media words such as "stil" or "mute" reach the agent as a turn.
        val intent = answerMatcher.match(language, trimmed, duringPrompt = stage.isPromptActive())
        if (intent != null && callAnswerHandler.handle(intent)) return
        if (takeMessageAnswer(intent, trimmed)) return
        val voiceGate = armedVoiceGate()
        val startedAtElapsedMs = utteranceStartedAt()
        submitTurn(
            TurnInput.voice(trimmed, startedAtElapsedMs = startedAtElapsedMs, speaker = utteranceSpeaker()),
            userLine = trimmed,
            voiceConfirmationGate = voiceGate,
        )
    }

    /**
     * Applies [text] as the answer to a message question: stops the question and its window
     * without arming any confirmation. A "no" also closes the session, so that the next step of
     * the queue does not wait for the window to run out. Returns false when [text] answers no
     * such question.
     */
    private fun takeMessageAnswer(intent: AnswerIntent?, text: String): Boolean {
        val isYes = when {
            intent?.isAffirmative == true -> true
            intent?.isNegative == true -> false
            else -> null
        }
        val apply = messageAnswers?.claimAnswer(isYes) ?: return false
        sessionActivity.incrementAndGet()
        interruptStage()
        stage.onUserUtterance(text)
        apply()
        if (isYes == false) closeVoiceSession()
        return true
    }

    /**
     * Monotonic instant at which the attached voice port reported the driver's utterance
     * started (D-5: the answer window judges when the answer started, not when `confirm` runs).
     * Null when no port is attached or the port does not know; the turn then falls back to its
     * own start.
     */
    private fun utteranceStartedAt(): Long? {
        val session = synchronized(portLock) { port } ?: return null
        return runCatching { session.utteranceStartedAtElapsedMs() }.getOrNull()
    }

    /** The front seat the attached voice port heard the utterance from; null when unknown. */
    private fun utteranceSpeaker(): SpeakerSeat? {
        val session = synchronized(portLock) { port } ?: return null
        return runCatching { session.utteranceSpeaker() }.getOrNull()
    }

    /**
     * The conversation's gate when an open confirmation proposal from the turn whose
     * post-question listening window is still open belongs to this conversation (Section 4.9);
     * null otherwise, so a stray answer — or an answer given in a window opened by another
     * turn — never confirms anything. The gate is armed for one VOICE turn only.
     */
    private fun armedVoiceGate(): SensitiveActionGate? {
        val gate = store.current()?.gate ?: return null
        val windowTurnId = lastForwardedTurnId ?: return null
        val fromWindowTurn = gate.proposals().any { it.isOpen && it.turnId == windowTurnId }
        if (!fromWindowTurn) return null
        return if (stage.isListeningWindowOpen()) gate else null
    }

    /**
     * A card tap interrupted speech or a running turn (Section 4.10: a tap stops TTS, cancels
     * the turn and drops staged surfaces). Keeps an open listening window
     * (`retainListening = true`) so the tapped card's own close-on-card-hide rule runs while the
     * window it protects is still open: closing or cancelling the card closes a card-linked
     * microphone, while a pick or a confirm cancels the window before starting the turn that
     * replaces it. Idempotent and starts no turn itself.
     */
    fun interruptForTap() {
        interruptStage(retainListening = true)
    }

    /**
     * Ringing stops assistant speech and cancels a running turn the way a barge-in does
     * (Section 4.7.4); starts no turn and cancels any open listening window.
     */
    fun interruptForCall() {
        interruptStage(forCall = true)
    }

    /**
     * A strip Play interrupts the running turn or speech before the message read-out starts
     * (MSG-03): stops Stage speech and staged surfaces, cancels the active voice turn and the
     * engine round, then starts no turn itself. The Play read-out follows on the Stage.
     */
    fun interruptForMessagePlay() {
        interruptStage()
        engine.cancel()
    }

    /**
     * Cancels the bridge's active turn — discarding its output, cancelling its job and the
     * engine turn and disarming its voice confirmation — then interrupts the Stage timeline.
     * [retainListening] keeps an open Stage listening window (a card tap; see [interruptForTap]);
     * false cancels it and reports [ListeningOutput.Cancel] (a barge-in or a new turn).
     * [finishQuestions] treats a question still being spoken as finished at this instant (D-5):
     * a driver barge-in or a new spoken answer counts like the speech-drain Listen, so the
     * answer window exists before the utterance is evaluated. A card tap or a call interrupt
     * drops the pending questions without finishing them. [forCall] keeps a protected app phrase
     * for after the call.
     */
    private fun interruptStage(
        retainListening: Boolean = false,
        finishQuestions: Boolean = false,
        forCall: Boolean = false,
    ) {
        synchronized(turnLock) {
            revokeDirectWindow()
            cancelActiveTurn()
            if (finishQuestions) finishPendingQuestions() else clearPendingQuestions()
            releaseSystemProposalAnchor()
            stage.interrupt(retainListening = retainListening, forCall = forCall)
            replyLookups = null
        }
    }

    /**
     * Push-to-talk while the assistant speaks or thinks: interrupts the Stage and cancels the
     * turn. Unlike a card tap this cancels an open listening window (reported as
     * [ListeningOutput.Cancel]); the voice controller also resets its own window on the
     * barge-in, and the utterance's new turn opens the next window. A question that was still
     * being spoken is treated as finished (D-5), so a barge-in answer such as "ja" can confirm it.
     */
    private fun onBargeIn() {
        sessionActivity.incrementAndGet()
        val interrupt = { interruptStage(finishQuestions = true) }
        messageAnswers?.duringBargeIn(interrupt) ?: interrupt()
    }

    /**
     * The voice session ended: cancels the running turn, clears the window bookkeeping (turn id
     * and [listeningOpen], so a later session's close is not deduplicated against this one), ends
     * the answer windows of shown proposals, so a "yes" in a next session cannot confirm them,
     * and lets the Stage close its cards and cancel its listening window.
     */
    private fun onSessionEnded() {
        sessionActivity.incrementAndGet()
        revokeDirectWindow()
        synchronized(turnLock) {
            cancelActiveTurn()
            clearPendingQuestions()
            releaseSystemProposalAnchor()
            lastForwardedTurnId = null
            synchronized(portLock) { listeningOpen = null }
            synchronized(surfaceLock) { windowQuestions = emptyList() }
            store.current()?.gate?.registry?.closeAnswerWindows()
            stage.onSessionEnded()
            replyLookups = null
        }
    }

    private fun onDriverSpeaking(active: Boolean) {
        if (active) sessionActivity.incrementAndGet()
        stage.onDriverSpeaking(active)
    }

    /**
     * Interrupts the current speech or turn and starts [input] as the next turn. The Stage is
     * interrupted before the turn starts so a barge-in records the interrupted reply; the Stage
     * token is allocated before the turn launches and identifies its output. When
     * [voiceConfirmationGate] is set the gesture disarms any previous arm and arms the gate
     * for this turn only.
     */
    internal fun submitTurn(
        input: TurnInput,
        userLine: String?,
        voiceConfirmationGate: SensitiveActionGate? = null,
    ) {
        sessionActivity.incrementAndGet()
        synchronized(turnLock) {
            // A spoken barge-in over a question that is still being asked finishes the question
            // at this instant (D-5), so the answer window is anchored before the turn evaluates.
            interruptStage(finishQuestions = input.origin == TurnOrigin.VOICE)
            voiceConfirmationGate?.armVoiceConfirmation(true)
            if (userLine != null) stage.onUserUtterance(userLine)
            val token = stage.onTurnStarted(input.origin)
            val turn = ActiveTurn(token, voiceConfirmationGate)
            activeTurn = turn
            turn.job = scope.launch { runTurn(input, turn) }
        }
    }

    private fun cancelActiveTurn() {
        val current = activeTurn ?: return
        current.discardOutput = true
        current.job?.cancel()
        current.voiceGate?.armVoiceConfirmation(false)
        engine.cancel()
    }

    @Suppress("TooGenericExceptionCaught") // turn boundary: an engine failure becomes a failed turn output
    private suspend fun runTurn(input: TurnInput, turn: ActiveTurn) {
        // An input interrupted before the engine started this turn never reaches the model.
        if (turn.discardOutput) return
        val output = try {
            engine.startTurn(input)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "turn failed unexpectedly", error)
            TurnOutput.failed(input.origin, AssistantFailure.INTERNAL_ERROR)
        }
        omitJournalLinkContent(input, output, turn.startedAtMs)
        // No Stage lock is held here; the observers read these references instead of the store.
        val conversation = store.current()
        conversation?.presentationLog?.let { presentationLog = it }
        recordPick(conversation?.presentationLog, input, output.turnId)
        val lookups = conversation?.let {
            turnReplyLookupsFor(it.presentationLog, output, turn.token, cardsOff = !settings.cardsEnabled())
        }
        synchronized(turnLock) {
            if (turn.discardOutput) {
                turn.voiceGate?.armVoiceConfirmation(false)
                return
            }
            closeVoiceConfirmedCards()
            val questions = pendingQuestionsFor(output)
            val registered = synchronized(surfaceLock) {
                pendingQuestions = questions
                registerConfirmationCards(output)
            }
            val previousWindowTurnId = lastForwardedTurnId
            lastForwardedTurnId = output.turnId
            // In place before the Stage starts speech: a synchronous speech double can report the
            // reply from inside onTurnOutput.
            replyLookups = lookups
            val accepted = stage.onTurnOutput(output, registered.surfaces, turn.token)
            if (!accepted) {
                lastForwardedTurnId = previousWindowTurnId
                replyLookups = null
                clearPendingQuestions()
                rollbackBindings(registered.bindings)
            }
            turn.voiceGate?.armVoiceConfirmation(false)
            if (activeTurn === turn) activeTurn = null
        }
    }

    /**
     * A turn that touched link content replaces the agent's voice-journal entry text with the
     * content-free marker (Section 4.10, item 18, AV-16). The entry was stamped when the voice
     * layer handed the utterance to the assistant, just before the turn started, so a short
     * slack covers the hand-off.
     */
    private fun omitJournalLinkContent(input: TurnInput, output: TurnOutput, startedAtMs: Long) {
        if (!PhoneContentPolicy.turnTouchedLinkContent(input, output)) return
        runCatching { journal.omitLinkContent(startedAtMs - JOURNAL_HANDOFF_SLACK_MS) }
            .onFailure { error -> Log.w(TAG, "voice journal link-content omission failed", error) }
    }

    /** Records the ref of a tapped list row in the pick's own `CARD_TAP` turn. */
    private fun recordPick(log: PresentationLog?, input: TurnInput, turnId: Long?) {
        val ref = (input as? TurnInput.Pick)?.ref ?: return
        if (log == null || turnId == null) return
        log.recordPick(ref, turnId)
    }

    /**
     * Closes the visible confirmation cards whose proposals the turn just confirmed through the
     * gate (a voice confirmation or an allowed retry; Section 4.9): the binding is marked
     * confirmed and the card closes as confirmed with no card event line before the turn's
     * output is applied. Called under [turnLock] outside the Stage lock.
     */
    private fun closeVoiceConfirmedCards() {
        val confirmed = ArrayList<ConfirmationBinding>()
        synchronized(surfaceLock) {
            for (binding in confirmations.values) {
                if (binding.confirmed || !isConfirmed(binding)) continue
                binding.confirmed = true
                confirmed += binding
            }
        }
        confirmed.forEach { binding ->
            val hidden = stage.closeConfirmed(binding.card.id)
            if (!hidden) synchronized(surfaceLock) { confirmations.remove(binding.card.id) }
        }
    }

    /**
     * True when the proposal of [binding] is past the driver's confirmation, whatever happened
     * next (HAR-06): accepted (`SENDING`), confirmed, finished (`DONE`), failed (`FAILED`) or
     * awaiting a retry (`UNKNOWN`). The card closes for every such state instead of staying with
     * its button.
     */
    private fun isConfirmed(binding: ConfirmationBinding): Boolean = when (
        binding.gate.proposals().lastOrNull { it.id == binding.proposal.id }?.state
    ) {
        ProposalState.CONFIRMED, ProposalState.SENDING, ProposalState.DONE,
        ProposalState.FAILED, ProposalState.UNKNOWN -> true
        ProposalState.STAGED, ProposalState.SHOWN, ProposalState.CANCELLED,
        ProposalState.EXPIRED, ProposalState.SUPERSEDED, null -> false
    }

    /**
     * Closes the confirmation card bound to [proposalId] if it is still on screen and unmarks
     * its binding so the Stage's hidden event settles nothing further (D-6, HAR-06). Called by
     * the write runner's background job once a confirmed write is handing over or has settled;
     * a card already closed (tap or voice path) makes this a no-op. Proposal ids restart per
     * conversation, so [opKey] keeps a late write from closing a newer conversation's card. Not
     * called on the Stage thread under its lock; takes [surfaceLock] before touching [Stage].
     */
    fun closeProposalCard(proposalId: String, opKey: String? = null) {
        val closed = ArrayList<ConfirmationBinding>()
        synchronized(surfaceLock) {
            val iterator = confirmations.values.iterator()
            while (iterator.hasNext()) {
                val binding = iterator.next()
                val boundKey = binding.proposal.opKey
                val isOtherWrite = opKey != null && boundKey != null && boundKey != opKey
                if (binding.proposal.id != proposalId || isOtherWrite) continue
                binding.confirmed = true
                closed += binding
                iterator.remove()
            }
        }
        closed.forEach { binding ->
            runCatching { stage.closeConfirmed(binding.card.id) }
                .onFailure { error -> Log.w(TAG, "close proposal card failed", error) }
        }
    }

    /**
     * Builds and binds the confirmation cards of [output] (Section 4.9): one
     * [ConfirmationCard] per [TurnOutput.confirmationProposals] entry, anchored to the next
     * spoken message (`NEXT_MESSAGE`) as extra surfaces of the turn. With cards off no card is
     * built and the proposal stays STAGED for the voice confirmation path. Called under
     * [surfaceLock]; never calls the Stage. A proposal whose card cannot be built or validated
     * is cancelled in the gate instead of staying staged.
     */
    private fun registerConfirmationCards(output: TurnOutput): RegisteredBindings {
        if (output.outcome != TurnOutcome.COMPLETED || !settings.cardsEnabled()) {
            return EMPTY_BINDINGS
        }
        val proposals = output.confirmationProposals
        if (proposals.isEmpty()) return EMPTY_BINDINGS
        val capability = output.capabilityScope ?: return EMPTY_BINDINGS
        val stager = output.cardStager ?: return EMPTY_BINDINGS
        val surfaces = ArrayList<SurfaceRequest>(proposals.size)
        val bindings = ArrayList<ConfirmationBinding>(proposals.size)
        for (proposal in proposals) {
            val card = confirmationCards.card(stager.nextCardId(), proposal, capability.entities)
            if (card == null) {
                capability.gate.cancel(proposal.action, proposal.target, proposalId = proposal.id)
                continue
            }
            val binding = ConfirmationBinding(
                card = card,
                proposal = proposal,
                gate = capability.gate,
                entities = capability.entities,
                name = confirmationCards.nameFor(proposal, capability.entities),
                actionLabel = confirmationCards.actionLabel(proposal),
            )
            confirmations[card.id] = binding
            bindings += binding
            surfaces += SurfaceRequest.Show(card, SurfaceAnchor.NEXT_MESSAGE)
        }
        return RegisteredBindings(surfaces, bindings)
    }

    /**
     * The Stage ignored the output as stale, so its surfaces were never taken over: unbinds the
     * cards registered for it and cancels their never-shown proposals so no staged state leaks.
     */
    private fun rollbackBindings(bindings: List<ConfirmationBinding>) {
        if (bindings.isEmpty()) return
        synchronized(surfaceLock) {
            bindings.forEach { confirmations.remove(it.card.id) }
        }
        bindings.forEach { binding ->
            if (!binding.confirmed) cancelProposal(binding)
        }
    }

    /**
     * A card became visible on the surface (the Stage emits [SurfaceEvent.Shown] only after the
     * card surface accepted it): a confirmation card's proposal is marked shown in the gate, and
     * an entity or list card's presentation is recorded in the captured presentation log. A card
     * that never rendered arrives through [onDropped] instead and is never recorded here.
     */
    private fun onShown(event: SurfaceEvent.Shown) {
        val card = event.card
        if (card is ConfirmationCard) {
            val binding = synchronized(surfaceLock) { confirmations[card.id] } ?: return
            binding.gate.markShown(card.action, card.target, proposalId = binding.proposal.id)
            return
        }
        val turnId = event.turnId ?: return
        val log = presentationLog ?: return
        when (card) {
            is EntityCard -> log.recordCard(card.ref, turnId)
            is ListCard -> log.recordListItems(
                card.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref },
                turnId,
            )
            is InfoCard, is ConfirmationCard, is MessageCard -> Unit
        }
    }

    private fun onHidden(event: SurfaceEvent.Hidden) {
        val card = event.card as? ConfirmationCard ?: return
        val binding = synchronized(surfaceLock) { confirmations.remove(card.id) } ?: return
        settleHidden(binding, event.reason)
    }

    /**
     * A staged card was dropped or the surface refused it. A confirmation proposal whose card
     * never rendered ([SurfaceDropReason.NOT_SHOWN]) stays staged: the driver heard the spoken
     * question, so the spoken-question fallback (a "yes" inside the listening window, Section 4.9)
     * can still confirm it. Any other drop happens before the card became visible with nothing to
     * confirm, so the proposal is cancelled.
     */
    private fun onDropped(event: SurfaceEvent.Dropped) {
        val card = event.card as? ConfirmationCard ?: return
        val binding = synchronized(surfaceLock) { confirmations.remove(card.id) } ?: return
        if (event.reason == SurfaceDropReason.NOT_SHOWN) return
        if (!binding.confirmed) cancelProposal(binding)
    }

    /**
     * Settles the gate proposal when its card disappears. A confirmed card is already
     * CONFIRMED (the tap handler or the voice-confirmation close set [ConfirmationBinding.confirmed])
     * and settles nothing further; a replaced, picked, session-ended or surface-dismissed card
     * cancels silently — only an expired card emits `confirmation for <action> <name> expired`
     * and only a driver dismissal emits `confirmation for <action> <name> cancelled` (a card the
     * surface dismissed because no room was left is not a driver action). A dropped card is
     * settled by [onDropped]. Settles only the card's own proposal: a corrected message or
     * appointment replaces the old card while a newer proposal for the same target is waiting.
     */
    private fun settleHidden(binding: ConfirmationBinding, reason: CardHideReason) {
        if (binding.confirmed) return
        when (reason) {
            CardHideReason.EXPIRED -> {
                val expired = binding.gate.expire(
                    binding.card.action,
                    binding.card.target,
                    proposalId = binding.proposal.id,
                )
                if (expired) emitConfirmation(binding, expired = true)
            }
            CardHideReason.CLOSED_BY_DRIVER -> {
                cancelProposal(binding)
                emitConfirmation(binding, expired = false)
            }
            CardHideReason.CLOSED, CardHideReason.ACTION, CardHideReason.PICKED, CardHideReason.REPLACED,
            CardHideReason.SESSION_ENDED, CardHideReason.SURFACE_DISMISSED ->
                cancelProposal(binding)
        }
    }

    private fun cancelProposal(binding: ConfirmationBinding) {
        binding.gate.cancel(binding.card.action, binding.card.target, proposalId = binding.proposal.id)
    }

    /**
     * Records the legacy v2 `confirmation for … cancelled|expired` line. A v3 write proposal is
     * skipped: the gate's proposal event sink emits its own Appendix B line
     * (`proposal xN (<summary>) …`), so the conversation never carries both.
     */
    private fun emitConfirmation(binding: ConfirmationBinding, expired: Boolean) {
        if (binding.card.action.isV3Write) return
        val line = ConversationEvents.confirmationClosed(binding.actionLabel, binding.name, expired)
        engine.recordEvent(line)
    }

    private fun <T> collectFrom(
        session: VoiceSessionPort,
        name: String,
        stream: (VoiceSessionPort) -> Flow<T>,
        handler: (T) -> Unit,
    ): Job = scope.launch {
        stream(session)
            .catch { error -> Log.w(TAG, "voice session $name stream failed", error) }
            .collect { value ->
                runCatching { handler(value) }.onFailure { error ->
                    Log.w(TAG, "voice session $name handler failed", error)
                }
            }
    }

    private companion object {
        const val TAG = "AssistantVoiceBridge"
        const val MILLIS_PER_SECOND = 1_000L

        /** Slack before a turn's start that still matches its voice-journal entry (hand-off time). */
        const val JOURNAL_HANDOFF_SLACK_MS = 5_000L
        val EMPTY_BINDINGS = RegisteredBindings(emptyList(), emptyList())
    }
}
