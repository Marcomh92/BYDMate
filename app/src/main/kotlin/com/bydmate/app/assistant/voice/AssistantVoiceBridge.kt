package com.bydmate.app.assistant.voice

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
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
import com.bydmate.app.di.AssistantApplicationScope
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
 * is applied, so no expired/unanswered or session-ended lines follow a confirmed action. The
 * proposal state — not the card — is the source of truth for a late tap: a tap whose proposal
 * is no longer open is ignored.
 *
 * The voice layer is attached later with [attachSession]: the production wiring calls it with
 * the `VoiceController` (P4-U2), P2-T1 with a fake port, so the Hilt graph does not depend on
 * the voice implementation.
 */
@Suppress("TooManyFunctions", "LongParameterList") // bridge inputs, turn lifecycle, surface observer and confirmation binding helpers; ports are the constructor
@Singleton
class AssistantVoiceBridge @Inject constructor(
    private val engine: AssistantEngine,
    private val stage: Stage,
    private val store: ConversationStore,
    private val confirmationCards: ConfirmationCardFactory,
    private val settings: AssistantSettings,
    @AssistantApplicationScope private val scope: CoroutineScope,
) {

    private val turnLock = Any()
    private val surfaceLock = Any()
    private val portLock = Any()

    private var activeTurn: ActiveTurn? = null
    private var port: VoiceSessionPort? = null
    private var portJobs: List<Job> = emptyList()
    private val confirmations = HashMap<String, ConfirmationBinding>()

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
     */
    private val listeningOutputCount = AtomicLong()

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

    private class ActiveTurn(val token: Long, val voiceGate: SensitiveActionGate?) {
        @Volatile
        var discardOutput: Boolean = false
        var job: Job? = null
    }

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
     * when one ends ([onSessionEnded]), so the next session's close is never skipped.
     */
    fun closeVoiceSession() {
        val session = synchronized(portLock) { port } ?: return
        synchronized(portLock) {
            if (listeningOpen == false) return
            listeningOpen = false
        }
        runCatching { session.applyListening(ListeningOutput.Close) }
            .onFailure { error -> Log.w(TAG, "close voice session failed", error) }
    }

    /**
     * Applies the Stage's microphone guidance (Section 4.10) to the attached voice session;
     * ignored while no session is attached. Called on the Stage's thread under its lock, so
     * the port must not block. [ListeningOutput.Cancel] is forwarded like the others but leaves
     * [listeningOpen] as it is: it resets the controller's window timer without closing the
     * session. A [ListeningOutput.Close] while no session is open does not mark the flag, so it
     * cannot make the next session's [closeVoiceSession] skip.
     *
     * A [ListeningOutput.Listen] while no voice session is open (a card tap after the session
     * closed) goes through [openAnswerSession] instead; [listeningOpen] then stays null unless a
     * session was opened.
     */
    fun applyListening(output: ListeningOutput) {
        val session = synchronized(portLock) { port } ?: return
        val outputNumber = listeningOutputCount.incrementAndGet()
        if (output is ListeningOutput.Listen && !session.isSessionOpen) {
            openAnswerSession(session, output, outputNumber)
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
     * [ListeningOutput.Listen.canOpenSession] opens the microphone, for the Stage window
     * [ListeningOutput.Listen.windowMs] so the session lasts as long as the card it serves (the
     * controller caps it); a follow-up setting of 0 seconds keeps the microphone closed. A
     * statement or a typed turn never opens it. The port opens the session on the bridge scope so
     * the Stage thread never blocks; when no session ends up open, the Stage's window is dropped
     * (unless a newer listening output, [outputNumber], replaced it) so it does not stay "open"
     * without a microphone.
     */
    private fun openAnswerSession(session: VoiceSessionPort, listen: ListeningOutput.Listen, outputNumber: Long) {
        synchronized(portLock) { listeningOpen = null }
        val isQuestion = listen.mode == ListeningMode.QUESTION || listen.mode == ListeningMode.CARD
        val followUpMs = settings.followUpSeconds() * MILLIS_PER_SECOND
        val mayOpen = listen.canOpenSession && isQuestion && followUpMs > 0L
        scope.launch {
            val opened = mayOpen && runCatching { session.openSession(listen.mode, listen.windowMs) }
                .onFailure { error -> Log.w(TAG, "open answer session failed", error) }
                .getOrDefault(false)
            if (opened) {
                synchronized(portLock) { if (port === session) listeningOpen = true }
            } else if (!session.isSessionOpen && listeningOutputCount.get() == outputNumber) {
                stage.dropListeningWindow()
            }
        }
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

    /** One voice utterance: interrupts speech or a running turn and starts a VOICE turn. */
    private fun onUtterance(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val voiceGate = armedVoiceGate()
        submitTurn(TurnInput.voice(trimmed), userLine = trimmed, voiceConfirmationGate = voiceGate)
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
     * Cancels the bridge's active turn — discarding its output, cancelling its job and the
     * engine turn and disarming its voice confirmation — then interrupts the Stage timeline.
     * [retainListening] keeps an open Stage listening window (a card tap; see [interruptForTap]);
     * false cancels it and reports [ListeningOutput.Cancel] (a barge-in or a new turn).
     */
    private fun interruptStage(retainListening: Boolean = false) {
        synchronized(turnLock) {
            cancelActiveTurn()
            stage.interrupt(retainListening = retainListening)
            replyLookups = null
        }
    }

    /**
     * Push-to-talk while the assistant speaks or thinks: interrupts the Stage and cancels the
     * turn. Unlike a card tap this cancels an open listening window (reported as
     * [ListeningOutput.Cancel]); the voice controller also resets its own window on the
     * barge-in, and the utterance's new turn opens the next window.
     */
    private fun onBargeIn() {
        interruptStage()
    }

    /**
     * The voice session ended: cancels the running turn, clears the window bookkeeping (turn id
     * and [listeningOpen], so a later session's close is not deduplicated against this one) and
     * lets the Stage close its cards and cancel its listening window.
     */
    private fun onSessionEnded() {
        synchronized(turnLock) {
            cancelActiveTurn()
            lastForwardedTurnId = null
            synchronized(portLock) { listeningOpen = null }
            stage.onSessionEnded()
            replyLookups = null
        }
    }

    private fun onDriverSpeaking(active: Boolean) {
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
        synchronized(turnLock) {
            interruptStage()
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
            val registered = synchronized(surfaceLock) { registerConfirmationCards(output) }
            val previousWindowTurnId = lastForwardedTurnId
            lastForwardedTurnId = output.turnId
            // In place before the Stage starts speech: a synchronous speech double can report the
            // reply from inside onTurnOutput.
            replyLookups = lookups
            val accepted = stage.onTurnOutput(output, registered.surfaces, turn.token)
            if (!accepted) {
                lastForwardedTurnId = previousWindowTurnId
                replyLookups = null
                rollbackBindings(registered.bindings)
            }
            turn.voiceGate?.armVoiceConfirmation(false)
            if (activeTurn === turn) activeTurn = null
        }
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

    private fun isConfirmed(binding: ConfirmationBinding): Boolean =
        binding.gate.proposals().lastOrNull { it.id == binding.proposal.id }?.state == ProposalState.CONFIRMED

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
                capability.gate.cancel(proposal.action, proposal.target)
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
            if (!binding.confirmed) binding.gate.cancel(binding.card.action, binding.card.target)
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
            binding.gate.markShown(card.action, card.target)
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
            is InfoCard, is ConfirmationCard -> Unit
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
        if (!binding.confirmed) binding.gate.cancel(card.action, card.target)
    }

    /**
     * Settles the gate proposal when its card disappears. A confirmed card is already
     * CONFIRMED (the tap handler or the voice-confirmation close set [ConfirmationBinding.confirmed])
     * and settles nothing further; a replaced, picked, session-ended or surface-dismissed card
     * cancels silently — only an expired card emits `confirmation for <action> <name> expired`
     * and only a driver dismissal emits `confirmation for <action> <name> cancelled` (a card the
     * surface dismissed because no room was left is not a driver action). A dropped card is
     * settled by [onDropped].
     */
    private fun settleHidden(binding: ConfirmationBinding, reason: CardHideReason) {
        val action = binding.card.action
        val target = binding.card.target
        val gate = binding.gate
        if (binding.confirmed) return
        when (reason) {
            CardHideReason.EXPIRED -> if (gate.expire(action, target)) emitConfirmation(binding, expired = true)
            CardHideReason.CLOSED_BY_DRIVER -> {
                gate.cancel(action, target)
                emitConfirmation(binding, expired = false)
            }
            CardHideReason.CLOSED, CardHideReason.PICKED, CardHideReason.REPLACED,
            CardHideReason.SESSION_ENDED, CardHideReason.SURFACE_DISMISSED ->
                gate.cancel(action, target)
        }
    }

    private fun emitConfirmation(binding: ConfirmationBinding, expired: Boolean) {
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
        val EMPTY_BINDINGS = RegisteredBindings(emptyList(), emptyList())
    }
}
