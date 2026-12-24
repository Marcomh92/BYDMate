package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * Delivers an initiative as a SYSTEM turn in the live conversation, or in a new one
 * (Section 4.8.5):
 *
 * - an optional chime (`proactive_chime`) plays first for P2 items once delivery is anchored
 *   and about to be spoken (never before an unanchored-proposal drop);
 * - the turn is the [Initiative.toTurnInput] SYSTEM trigger (with [Initiative.lateText] as the
 *   spoken/recorded phrase for a late delivery), recorded as `<system_trigger ...>` followed by
 *   the assistant text exactly as spoken (template or composed round in the TurnRunner);
 * - the optional card is shown through the Stage at the turn end (or silently already when it
 *   was a held P1 reminder);
 * - a question opens the Stage's QUESTION listening window after its audio (the turn carries
 *   `asksQuestion` from [Initiative.asksQuestion], and the Stage/bridge opens
 *   `openSession(QUESTION, QUESTION_LISTEN_MS)` or drops the window, which the engine records
 *   as `no_listen`);
 * - an app-created write proposal carried by the initiative (the running-late offer, Section
 *   4.9.3) is anchored to the delivered SYSTEM turn in the conversation's gate (AV-17 (d)),
 *   with its listening window closed until the Stage reports the speech-end question window
 *   through the [voiceBridge]; a turn that is refused or replaced before that window opens
 *   abandons the proposal;
 * - when that proposal cannot be anchored in the delivered conversation's gate — the `x<n>` ref
 *   is per conversation, so a replaced, compacted or expired conversation, a superseded or
 *   expired proposal, or a retry after a refused speech no longer holds it — the offer question
 *   is never spoken: the delivery settles as dropped with reason [UNANCHORED_PROPOSAL_REASON]
 *   and a reachable provisional proposal is abandoned, so the driver is not asked a question
 *   whose `confirm` could never pass;
 * - a turn that does not complete ([TurnOutcome.COMPLETED]) releases any pending question
 *   window anchor and abandons the initiative's provisional proposal before it reaches the Stage.
 *
 * A delivery counts only when the turn completed with [TurnOutcome.COMPLETED] and the Stage
 * accepted it; a failed or still-running turn never reaches the Stage (so no failure phrase is
 * spoken per retry) and is retried or dropped by the engine's bounded failure policy.
 */
class SystemTurnDeliverer(
    private val engine: AssistantEngine,
    private val stage: Stage,
    private val chimeEnabled: () -> Boolean = { false },
    private val playChime: () -> Unit = {},
    private val voiceBridge: AssistantVoiceBridge? = null,
) : InitiativeDeliverer {

    private val shownHeldCardIds = ConcurrentHashMap.newKeySet<String>()

    override suspend fun deliver(
        initiative: Initiative,
        trace: TurnTrace,
        options: InitiativeDeliveryOptions,
    ): InitiativeDeliveryResult {
        val effective = if (options.late && !initiative.lateText.isNullOrBlank()) {
            initiative.copy(text = initiative.lateText.orEmpty())
        } else {
            initiative
        }
        initiative.readOut?.let { readOut -> return deliverReadOut(readOut, options) }
        if (!options.speak) {
            val card = effective.card
            if (card != null && showSilentCard(effective, card, trace)) {
                return InitiativeDeliveryResult(delivered = true, late = options.late)
            }
            // No card could be shown (cards off or no card): fall through and speak the reminder.
        }
        val input = effective.toTurnInput()
        val card = initiative.card
        val cardAlreadyShown = card != null && shownHeldCardIds.remove(initiative.id)
        val surfaces = if (card != null && !cardAlreadyShown) {
            listOf(SurfaceRequest.Show(card, SurfaceAnchor.TURN_END))
        } else {
            emptyList()
        }
        val output = try {
            engine.startTurn(input)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TurnOutput.failed(TurnOrigin.SYSTEM, AssistantFailure.INTERNAL_ERROR)
        }
        // A failed/cancelled SYSTEM turn must not reach the Stage: onTurnOutput would stage and
        // speak the failure phrase for every retry. Its provisional proposal is abandoned first
        // (no speech means no question window); the engine keeps the initiative pending and
        // applies its bounded retry/drop policy.
        if (output.outcome != TurnOutcome.COMPLETED) {
            abandonForUnfinishedTurn(effective, output)
            return InitiativeDeliveryResult(delivered = false, late = options.late)
        }
        return forwardTurn(effective, output, surfaces, options)
    }

    /**
     * Forwards a completed SYSTEM [output] to the Stage under a fresh turn token, anchoring the
     * initiative's app-created proposal to the delivered turn first (Section 4.8.5, AV-17 (d)),
     * then playing the optional P2 chime before speech starts. When the proposal cannot be
     * anchored in the delivered conversation's gate, the proposal-bearing question is not
     * spoken, the chime does not play: the delivery settles as dropped with
     * [UNANCHORED_PROPOSAL_REASON] instead of asking a question `confirm` could never pass. A
     * Stage refusal abandons the anchored proposal because no speech, and so no question
     * window, follows.
     *
     * `engine.startTurn` has already recorded the `<system_trigger>` and assistant text in the
     * conversation before anchoring is decided, so an unanchored drop leaves the same unspoken
     * exchange in history as a Stage refusal does (the P8-U1 run-then-forward structure).
     */
    private fun forwardTurn(
        effective: Initiative,
        output: TurnOutput,
        surfaces: List<SurfaceRequest>,
        options: InitiativeDeliveryOptions,
    ): InitiativeDeliveryResult {
        val gate = output.capabilityScope?.gate
        val proposalRef = effective.proposalRef ?: effective.offer?.proposalRef
        val turnId = output.turnId
        val anchored = anchorProposal(gate, proposalRef, turnId)
        if (proposalRef != null && !anchored) {
            discardSystemProposal(gate, proposalRef)
            return InitiativeDeliveryResult(
                delivered = true,
                late = options.late,
                skippedReason = UNANCHORED_PROPOSAL_REASON,
            )
        }
        if (shouldChime(effective, options)) runCatching { playChime() }
        voiceBridge?.onSystemTurnStarting()
        if (anchored) armWindowAnchor(gate, proposalRef, turnId)
        val token = stage.onTurnStarted(TurnOrigin.SYSTEM)
        val accepted = stage.onTurnOutput(output, surfaces, token)
        if (!accepted && anchored) discardSystemProposal(gate, proposalRef)
        return InitiativeDeliveryResult(delivered = accepted, late = options.late)
    }

    /**
     * Anchors the app-created write proposal [proposalRef] of the delivered initiative to the
     * SYSTEM turn [turnId] in the delivered conversation's [gate] (Section 4.8.5, AV-17 (d)).
     * The `x<n>` ref is per conversation, so anchoring only succeeds when that gate holds the
     * proposal as its latest unresolved `SHOWN` proposal; the listening window is max-extended
     * to at least the delivery instant so a hold that outlasted the provisional window still
     * leaves the proposal anchored to the delivered turn. The Stage's speech-end question window
     * then extends it through [AssistantVoiceBridge.awaitSystemProposalWindow]. Returns true
     * when the proposal was anchored; the bridge's pending window anchor is armed separately,
     * and only when a voice bridge is injected.
     */
    private fun anchorProposal(gate: SensitiveActionGate?, proposalRef: String?, turnId: Long?): Boolean {
        if (gate == null || proposalRef == null || turnId == null) return false
        val anchorAt = gate.nowMs()
        return gate.anchorSystemProposal(proposalRef, turnId, listeningWindowEndMs = anchorAt, atMs = anchorAt) != null
    }

    /** Arms the bridge's speech-end window anchor for the anchored proposal of this turn. */
    private fun armWindowAnchor(gate: SensitiveActionGate?, proposalRef: String?, turnId: Long?) {
        if (gate == null || proposalRef == null || turnId == null) return
        voiceBridge?.awaitSystemProposalWindow(gate, proposalRef, turnId)
    }

    /**
     * Abandons the initiative's provisional proposal when its SYSTEM turn did not complete: the
     * offer was never spoken, so a later `confirm` must not pass inside the provisional window
     * (AV-17 (d)). A previous turn's unanchored pending window anchor is released too, because
     * the newer SYSTEM turn replaced its speech. The failed turn's fallback output carries no
     * capability scope, so a proposal of that path stays provisional until its expiry.
     */
    private fun abandonForUnfinishedTurn(effective: Initiative, output: TurnOutput) {
        voiceBridge?.onSystemTurnStarting()
        val gate = output.capabilityScope?.gate
        val proposalRef = effective.proposalRef ?: effective.offer?.proposalRef
        if (gate != null && proposalRef != null) discardSystemProposal(gate, proposalRef)
    }

    /** Abandons the anchored proposal of a refused turn output: no speech, so no question window. */
    private fun discardSystemProposal(gate: SensitiveActionGate?, proposalRef: String?) {
        if (gate == null || proposalRef == null) return
        val bridge = voiceBridge
        if (bridge != null) bridge.discardSystemProposal(gate, proposalRef) else gate.registry.abandonShown(proposalRef)
    }

    /**
     * Delivers a message read-out (Section 4.6.4): an app phrase with a displayed placeholder
     * (AV-18), never a model turn. A cleared inbox (AV-16) is skipped without speaking and
     * traced `dropped` (`stale_read_out`); under "be quiet" the read-out is handled silently
     * through `onDelivered(true)` (no failure retry); otherwise delivery counts only when the
     * Stage accepted the speech.
     */
    private fun deliverReadOut(
        readOut: InitiativeReadOut,
        options: InitiativeDeliveryOptions,
    ): InitiativeDeliveryResult {
        if (readOut.isStillValid?.invoke() == false) {
            return InitiativeDeliveryResult(
                delivered = true,
                late = options.late,
                skippedReason = STALE_READ_OUT_REASON,
            )
        }
        if (!options.speak) {
            readOut.onDelivered?.invoke(true)
            return InitiativeDeliveryResult(delivered = true, late = options.late)
        }
        val accepted = stage.announceMessageReadOut(readOut.spoken, readOut.displayed)
        if (accepted) readOut.onDelivered?.invoke(false)
        return InitiativeDeliveryResult(delivered = accepted, late = options.late)
    }

    /** True on the first attempt of a P2 item while the proactive chime setting is on. */
    private fun shouldChime(initiative: Initiative, options: InitiativeDeliveryOptions): Boolean =
        initiative.priority == InitiativePriority.P2 && options.firstAttempt && chimeEnabled()

    /**
     * Makes [card] visible without speech and starts its countdown, or returns false when the
     * cards are off or the Stage refused the card. A held card counts as visible only while the
     * Stage still accepts its countdown, so a card replaced during the hold is shown again.
     */
    private fun showSilentCard(initiative: Initiative, card: CardSpec, trace: TurnTrace): Boolean {
        val wasHeld = shownHeldCardIds.remove(initiative.id)
        val stillVisible = wasHeld && stage.startHeldCardCountdown(card.id)
        if (stillVisible) return true
        return stage.showHeldCard(card, trace) && stage.startHeldCardCountdown(card.id)
    }

    override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) {
        val card = initiative.card ?: return
        if (stage.showHeldCard(card, trace)) shownHeldCardIds += initiative.id
    }

    private companion object {
        const val STALE_READ_OUT_REASON = "stale_read_out"

        /** Trace reason of a proposal-bearing offer whose ref could not be anchored in its conversation. */
        const val UNANCHORED_PROPOSAL_REASON = "unanchored_proposal"
    }
}
