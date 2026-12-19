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
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.SurfaceEvent
import com.bydmate.app.di.AssistantApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maps the voice session ([VoiceSessionPort]) and the card surface onto the assistant engine
 * and the [Stage] (Sections 4.3, 4.9, 4.10, 4.11).
 *
 * One turn runs at a time on the injected application scope. A new input (utterance, voice
 * pick, tapped card button) cancels the running turn, interrupts the Stage — which stops
 * speech and drops staged surfaces, recording `your reply was interrupted after: "<heard>"`
 * when the driver cut a reply — and starts the next turn with its own Stage token. Turn outputs
 * are forwarded to the Stage together with the confirmation cards built for the turn's
 * [TurnOutput.confirmationProposals] (none when cards are off); the bridge keeps each card's
 * gate/entity binding and settles it as the Stage reports card transitions to [onSurfaceEvent].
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
    private val anchorSink: CardAnchorSink,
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
     * Conversation turn id of the last output forwarded to the Stage (that is, the turn whose
     * listening window is the one currently open): a voice confirmation arms only when an
     * open proposal belongs to this turn (Section 4.9), so a stale proposal left staged while
     * cards are off cannot be confirmed by a window that follows an unrelated turn.
     */
    @Volatile
    private var lastForwardedTurnId: Long? = null

    /**
     * Last listening state reported to the voice session: null before the first output, true
     * while the last output was [ListeningOutput.Listen], false once [ListeningOutput.Close] was
     * sent. De-duplicates [closeVoiceSession] so one call never receives two closes.
     */
    @Volatile
    private var listeningOpen: Boolean? = null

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
     * utterances, voice picks, barge-ins, session end, driver-speaking state and — unless
     * [collectAnchor] is false — card-anchor geometry. Attaching again cancels the previous
     * collectors first. The callbacks are dispatched from the port's flows, so the ring's
     * current [VoiceSessionPort.driverSpeaking] and [VoiceSessionPort.cardAnchor] values are
     * applied as soon as collection starts.
     *
     * Production's card window already follows the voice overlay's geometry (P2-U4 wiring);
     * P4-U2 passes `collectAnchor = false` so the port's [VoiceSessionPort.cardAnchor] is not a
     * second, competing anchor feed.
     */
    fun attachSession(port: VoiceSessionPort, collectAnchor: Boolean = true) {
        val previous: List<Job>
        synchronized(portLock) {
            previous = portJobs
            this.port = port
            listeningOpen = null
            val jobs = mutableListOf(
                collectFrom(port, "utterances", { it.utterances }, ::onUtterance),
                collectFrom(port, "picks", { it.picks }, ::onVoicePick),
                collectFrom(port, "sessionEnded", { it.sessionEnded }, { onSessionEnded() }),
                collectFrom(port, "bargeIns", { it.bargeIns }, { onBargeIn() }),
                collectFrom(port, "driverSpeaking", { it.driverSpeaking }, ::onDriverSpeaking),
            )
            if (collectAnchor) {
                jobs += collectFrom(port, "cardAnchor", { it.cardAnchor }, anchorSink::onAnchor)
            }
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
     * Skips the close when the last listening output was already [ListeningOutput.Close], so
     * one call never closes the port twice.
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
     * the port must not block.
     */
    fun applyListening(output: ListeningOutput) {
        val session = synchronized(portLock) {
            port?.also { listeningOpen = output is ListeningOutput.Listen }
        } ?: return
        runCatching { session.applyListening(output) }
            .onFailure { error -> Log.w(TAG, "apply listening failed", error) }
    }

    /**
     * Observes the Stage's card transitions (Sections 4.10, 4.11): records entity/list
     * presentations in the presentation log captured for the turn, marks a confirmation
     * proposal shown when its card appears, and settles the gate when a confirmation card
     * expires, is replaced, is dropped, is dismissed by the driver or closes with the session
     * end.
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
     * the turn and drops staged surfaces). Cancels the bridge's active turn — discarding its
     * output, cancelling its job and the engine turn and disarming its voice confirmation —
     * then the Stage timeline. Idempotent with [submitTurn] (both are no-ops with no active
     * turn or speech) and starts no turn itself.
     */
    fun interruptForTap() {
        synchronized(turnLock) {
            cancelActiveTurn()
            stage.interrupt()
        }
    }

    /**
     * A list-card choice resolved by the voice layer: hides the picked list card with no card
     * event line and starts a CARD_TAP turn for the row ([VoicePick.ref] for a ref row).
     */
    private fun onVoicePick(pick: VoicePick) {
        stage.closeForPick(pick.cardId)
        submitTurn(TurnInput.pick(pick.cardId, pick.option, pick.label, pick.ref), userLine = null)
    }

    /** Push-to-talk while the assistant speaks or thinks: interrupts the Stage and cancels the turn. */
    private fun onBargeIn() {
        interruptForTap()
    }

    /** The voice session ended: cancels the running turn and lets the Stage close its cards. */
    private fun onSessionEnded() {
        synchronized(turnLock) {
            cancelActiveTurn()
            lastForwardedTurnId = null
            stage.onSessionEnded()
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
            cancelActiveTurn()
            voiceConfirmationGate?.armVoiceConfirmation(true)
            stage.interrupt()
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
        // No Stage lock is held here; the observer reads this reference instead of the store.
        store.current()?.presentationLog?.let { presentationLog = it }
        synchronized(turnLock) {
            if (turn.discardOutput) {
                turn.voiceGate?.armVoiceConfirmation(false)
                return
            }
            closeVoiceConfirmedCards()
            val registered = synchronized(surfaceLock) { registerConfirmationCards(output) }
            val previousWindowTurnId = lastForwardedTurnId
            lastForwardedTurnId = output.turnId
            val accepted = stage.onTurnOutput(output, registered.surfaces, turn.token)
            if (!accepted) {
                lastForwardedTurnId = previousWindowTurnId
                rollbackBindings(registered.bindings)
            }
            turn.voiceGate?.armVoiceConfirmation(false)
            if (activeTurn === turn) activeTurn = null
        }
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

    private fun onDropped(event: SurfaceEvent.Dropped) {
        val card = event.card as? ConfirmationCard ?: return
        val binding = synchronized(surfaceLock) { confirmations.remove(card.id) } ?: return
        if (!binding.confirmed) binding.gate.cancel(card.action, card.target)
    }

    /**
     * Settles the gate proposal when its card disappears. A confirmed card is already
     * CONFIRMED (the tap handler or the voice-confirmation close set [ConfirmationBinding.confirmed]);
     * a replaced, dropped, picked or session-ended card cancels silently — only an expired card
     * emits `confirmation for <action> <name> expired` and only a driver dismissal emits
     * `confirmation for <action> <name> cancelled`.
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
            CardHideReason.CLOSED, CardHideReason.PICKED, CardHideReason.REPLACED, CardHideReason.SESSION_ENDED ->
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
        val EMPTY_BINDINGS = RegisteredBindings(emptyList(), emptyList())
    }
}
