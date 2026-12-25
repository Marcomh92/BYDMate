package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.SystemConfirmationSurfaces
import com.bydmate.app.assistant.entities.PresentationLog
import kotlinx.coroutines.CancellationException

/** Status returned to the model when the gate stages a confirmation (Section 4.9). */
enum class ConfirmationStatus(val wire: String) {
    /** A yes/no confirmation card: ask "Call <name>?" and wait. */
    NEEDS_CONFIRMATION("needs_confirmation"),

    /** A number-choice confirmation card: ask which number. */
    CHOOSE_NUMBER("choose_number"),
}

/** Why the gate refused an action outright. */
enum class GateDenyReason(val wire: String) {
    NOT_IN_AUTOMATION("not_in_automation"),

    /** The action and target do not form a routed pair, e.g. a call to a non-callable entity. */
    INVALID_TARGET("invalid_target"),

    /**
     * A system confirmation surface (the automation-rule confirmation overlay in
     * `ConfirmOverlayManager`) is accepted or visible; no sensitive action may run under it.
     */
    CONFIRMATION_VISIBLE("confirmation_visible"),
}

/** Everything the gate needs about the turn and the call site for one decision. */
data class GateContext(
    val origin: ActionOrigin,
    val turnId: Long,
    /** The "Always confirm calls" setting: skips the presentation rule for `call`. */
    val confirmAllCalls: Boolean = false,
    /** The harness card whose button the driver tapped; only present for [ActionOrigin.CARD_ACTION]. */
    val tappedCard: TappedCardAction? = null,
    /**
     * True when the target has several numbers and the driver has not chosen one yet: a call
     * then always stages a [ConfirmationStatus.CHOOSE_NUMBER] card so it carries one button per
     * number, instead of taking the presentation or proposal shortcuts.
     */
    val chooseNumber: Boolean = false,
)

/** Result of [SensitiveActionGate.check]. */
sealed interface GateDecision {
    /** The action may run now. */
    data object Allowed : GateDecision

    /**
     * The driver must confirm first. The gate staged the confirmation card
     * `ConfirmCard(action, target)` and recorded [proposal]; [status] is the wire status the tool
     * returns to the model.
     */
    data class ConfirmationRequired(
        val proposal: Proposal,
        val status: ConfirmationStatus,
    ) : GateDecision

    /** The action is refused outright; [reason] names the wire reason. */
    data class Denied(val reason: GateDenyReason) : GateDecision
}

/**
 * The harness gate for sensitive actions (AV-04, AV-17, Section 4.9).
 *
 * Decision order for [check]:
 * 1. an AUTOMATION or SYSTEM turn is denied with `not_in_automation`; so is a v3 write kind
 *    (`CALENDAR_WRITE`, `MESSAGE_WRITE`, `REMINDER_WRITE`) outside a driver or card-action turn
 *    (AV-17: only VOICE, TYPED and CARD_ACTION turns, or app code delivering an initiative,
 *    create proposals);
 * 2. an invalid action/target pair is denied with `invalid_target`;
 * 3. while a system confirmation surface is accepted or visible ([SystemConfirmationSurfaces]),
 *    every sensitive action is denied with `confirmation_visible`, so no new action runs under
 *    the pending confirmation;
 * 4. a CARD_ACTION turn whose tapped harness card carries this action and target is allowed (the
 *    tap confirms), and any open proposal for the pair is marked confirmed;
 * 5. a call is allowed when its entity target was presented in an earlier turn within 10 minutes
 *    ([PresentationLog]), unless "Always confirm calls" skips that rule for calls;
 * 6. a VOICE retry while the harness has armed voice confirmation ([armVoiceConfirmation], the
 *    answer arrived inside the post-question listening window) that repeats a pair with an open
 *    proposal from an earlier turn confirms that proposal and is allowed; a TYPED retry in a
 *    later turn confirms an open proposal for the same pair staged or shown in the immediately
 *    preceding turn within the 10-minute window (a typed answer has no 15-second window, D-5);
 * 7. otherwise a proposal for (action, target) that was confirmed (a tap, or a voice or typed
 *    confirmation without a shown card) in an earlier turn within 10 minutes, or a still-open
 *    SHOWN card staged in the immediately preceding turn, allows the action, so a chosen number
 *    completes the confirmation — and any open proposal for the pair is marked CONFIRMED so its
 *    state reflects the accepted confirmation;
 * 8. otherwise the gate stages `ConfirmCard(action, target)`, records the proposal (with a fresh
 *    idempotency `op_key`) and returns [ConfirmationStatus.NEEDS_CONFIRMATION] or
 *    [ConfirmationStatus.CHOOSE_NUMBER].
 *
 * Steps 5-7 apply to the v2 kinds only. The v3 write kinds never pass the presentation rule, the
 * voice-confirmation rule or the allowing-proposal rule: [check] always stages them, and they run
 * through `confirm{proposal}` under AV-17 or on a card tap ([ProposalRegistry]).
 *
 * Steps 5-7 are skipped for a call that still needs a number choice ([GateContext.chooseNumber]):
 * the number buttons exist only on a confirmation card, so a `CHOOSE_NUMBER` proposal and card
 * are always staged until the driver names or taps a number.
 *
 * The gate is per conversation, like its [PresentationLog]: entity refs restart with a new
 * conversation, so a new conversation gets a fresh gate and a fresh [registry] of `x<n>` refs.
 *
 * The default [systemConfirmationVisible] probe reads the process-wide
 * [SystemConfirmationSurfaces] registry, so any code in this process that leaves a registered
 * confirmation also denies sensitive actions here. The probe is fail-closed: an exception from a
 * supplied probe is logged and treated as visible for that check. `ConfirmOverlayManager`
 * releases the registration on every terminal outcome, including a failed render, so a broken
 * overlay cannot keep the gate closed until restart.
 */
@Suppress("TooManyFunctions") // decision table plus the proposal lifecycle API
class SensitiveActionGate(
    private val presentations: PresentationLog,
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    /**
     * True while a system confirmation surface outside the gate is accepted or visible.
     * Defaults to the process-wide [SystemConfirmationSurfaces] registry; tests that drive the
     * real overlay without a terminal outcome must release it or inject `{ false }`.
     */
    private val systemConfirmationVisible: () -> Boolean = { SystemConfirmationSurfaces.isVisible() },
) {
    /**
     * The gate's recorded proposals, oldest first. [ProposalRegistry] indexes the v3 write
     * proposals in place (it is not a second store); both mutate this list only under the
     * gate's monitor.
     */
    internal val records = mutableListOf<Proposal>()
    private var nextProposalId = 1
    private var voiceConfirmationArmed = false
    private var proposalEventSink: ((String) -> Unit)? = null
    private var proposalEventSinkWithOrigin: ((String, ContentOrigin) -> Unit)? = null

    /** The per-conversation index of `x<n>` refs over this gate's records (AV-17, Section 4.10 item 2). */
    val registry: ProposalRegistry = ProposalRegistry(this)

    /** Runs the Section 4.9 decision table for [action] on [target] in [ctx]. */
    @Synchronized
    fun check(action: SensitiveActionKind, target: ActionTarget, ctx: GateContext): GateDecision {
        denialReason(action, target, ctx)?.let { return GateDecision.Denied(it) }
        val now = clock()
        if (ctx.origin == ActionOrigin.CARD_ACTION && ctx.tappedCard == TappedCardAction(action, target)) {
            closeLocked(openProposalIndex(action, target), ProposalState.CONFIRMED, now, ArrayList<ProposalEvent>())
            return GateDecision.Allowed
        }
        if (!action.isV3Write && allowedByPresentationOrConfirmation(action, target, ctx, now)) {
            return GateDecision.Allowed
        }
        val proposal = stage(action, target, ctx.turnId, now)
        val status = if (ctx.chooseNumber) ConfirmationStatus.CHOOSE_NUMBER else ConfirmationStatus.NEEDS_CONFIRMATION
        return GateDecision.ConfirmationRequired(proposal, status)
    }

    /**
     * The non-staging allow rules of the decision table: an earlier presentation, the armed
     * voice confirmation (Section 4.9), or an earlier confirmed/open proposal. An open proposal
     * for the pair is marked CONFIRMED whenever one of them allows the action. The v3 write kinds
     * never take any of these shortcuts (AV-17).
     */
    private fun allowedByPresentationOrConfirmation(
        action: SensitiveActionKind,
        target: ActionTarget,
        ctx: GateContext,
        now: Long,
    ): Boolean {
        if (action.isV3Write) return false
        val skipPresentation = action == SensitiveActionKind.CALL && ctx.confirmAllCalls
        // A pending number choice always needs a card: the number buttons exist only there.
        val chooseNumberPending = action == SensitiveActionKind.CALL && ctx.chooseNumber
        val presentationRuleActive = !skipPresentation && !chooseNumberPending
        val entityTarget = target as? ActionTarget.Entity
        val targetWasPresented = presentationRuleActive && entityTarget != null &&
            presentations.wasPresented(
                entityTarget.ref,
                ctx.turnId,
                now,
                PresentationLog.PRESENTED_WINDOW_MS,
            )
        // A VOICE answer accepted while the post-question listening window was open: the harness
        // armed this turn from the window (the bridge owns the window), and the retry itself is
        // the confirmation of an earlier open proposal for the same pair.
        val voiceConfirmed = isVoiceConfirmation(action, target, ctx, chooseNumberPending, now)
        val typedConfirmed = isTypedConfirmation(action, target, ctx, chooseNumberPending, now)
        if (targetWasPresented || voiceConfirmed || typedConfirmed) {
            confirmOpenEarlierProposal(action, target, ctx.turnId, now)
            return true
        }
        if (!chooseNumberPending && hasAllowingProposal(action, target, ctx.turnId, now)) {
            confirmOpenEarlierProposal(action, target, ctx.turnId, now)
            return true
        }
        return false
    }

    private fun isVoiceConfirmation(
        action: SensitiveActionKind,
        target: ActionTarget,
        ctx: GateContext,
        chooseNumberPending: Boolean,
        now: Long,
    ): Boolean = ctx.origin == ActionOrigin.VOICE &&
        voiceConfirmationArmed &&
        !chooseNumberPending &&
        confirmOpenEarlierProposal(action, target, ctx.turnId, now)

    private fun isTypedConfirmation(
        action: SensitiveActionKind,
        target: ActionTarget,
        ctx: GateContext,
        chooseNumberPending: Boolean,
        now: Long,
    ): Boolean = ctx.origin == ActionOrigin.TYPED &&
        !chooseNumberPending &&
        typedConfirmsEarlierProposal(action, target, ctx.turnId, now)

    /**
     * Whether a TYPED turn in [currentTurnId] answers an open v2 proposal for (action, target)
     * staged or shown in the immediately preceding turn within the 10-minute presentation window.
     * A typed answer has no 15-second listening limit (D-5), so it is bounded by the proposal's
     * window instead; with cards off the proposal was never marked shown, so staging counts.
     * AUTOMATION and SYSTEM turns are denied before this rule and v3 writes never reach it.
     */
    private fun typedConfirmsEarlierProposal(
        action: SensitiveActionKind,
        target: ActionTarget,
        currentTurnId: Long,
        now: Long,
    ): Boolean = records.any { proposal ->
        proposal.action == action &&
            proposal.target == target &&
            proposal.isOpen &&
            proposal.turnId == currentTurnId - 1 &&
            (now - (proposal.shownAtMs ?: proposal.stagedAtMs)) in 0..PresentationLog.PRESENTED_WINDOW_MS
    }

    /**
     * Arms or clears the voice-confirmation acceptance for the VOICE turn the harness is about to
     * run (Section 4.9): set by the bridge only when the driver's answer arrives inside the
     * post-question listening window, and cleared when the turn ends. While armed, a `check` that
     * retries a pair with an open proposal from an earlier turn confirms that proposal and
     * allows the action; a retry outside the window is not armed and stages a new proposal.
     */
    @Synchronized
    fun armVoiceConfirmation(armed: Boolean) {
        voiceConfirmationArmed = armed
    }

    /**
     * Installs the conversation's event sink for Appendix B proposal lines
     * (`proposal xN (<summary>) cancelled|expired|superseded`); the conversation store wires it to
     * its event log. Null disables the lines (the default, and detached harnesses).
     */
    @Synchronized
    fun setProposalEventSink(sink: ((String) -> Unit)?) {
        proposalEventSink = sink
    }

    /**
     * Installs a conversation's origin-aware proposal event sink: [sink] receives each
     * Appendix B proposal line together with the proposal's content origin (D-9), so the
     * conversation can record phone or third-party lines with their mark. When installed it
     * takes precedence over the legacy [setProposalEventSink] sink.
     */
    @Synchronized
    fun setProposalEventSinkWithOrigin(sink: ((String, ContentOrigin) -> Unit)?) {
        proposalEventSinkWithOrigin = sink
    }

    /**
     * Emits one model-facing proposal event [line] with its content [origin] and optional
     * [phoneKind] to the installed sink; returns true when a sink consumed it. Phone-content
     * lines are marked as sensitive TTS phrases for [phoneKind] (or generically when unknown)
     * before dispatch so their speech bypasses the phrase cache (HAR-15). Callers with their
     * own event log (the card tap handler) record the line there when this returns false.
     */
    internal fun emitProposalEvent(
        line: String,
        origin: ContentOrigin = ContentOrigin.CAR,
        phoneKind: PhoneContentKind? = null,
    ): Boolean {
        if (origin.isPhoneContent) {
            if (phoneKind != null) {
                PhoneContentPolicy.markSensitivePhrase(line, phoneKind)
            } else {
                PhoneContentPolicy.markSensitivePhrase(line)
            }
        }
        val (originSink, legacySink) = synchronized(this) {
            proposalEventSinkWithOrigin to proposalEventSink
        }
        if (originSink != null) {
            originSink(line, origin)
            return true
        }
        val sink = legacySink ?: return false
        sink(line)
        return true
    }

    /** Gate clock in milliseconds; the registry stamps presentations, windows and expiry with it. */
    internal fun nowMs(): Long = clock()

    /** The first outright denial of the decision table (steps 1-3), or null to continue. */
    private fun denialReason(
        action: SensitiveActionKind,
        target: ActionTarget,
        ctx: GateContext,
    ): GateDenyReason? = when {
        ctx.origin == ActionOrigin.AUTOMATION || ctx.origin == ActionOrigin.SYSTEM -> GateDenyReason.NOT_IN_AUTOMATION
        action.isV3Write && !ctx.origin.canCreateProposal -> GateDenyReason.NOT_IN_AUTOMATION
        !isRoutedPair(action, target) -> GateDenyReason.INVALID_TARGET
        confirmationVisible() -> GateDenyReason.CONFIRMATION_VISIBLE
        else -> null
    }

    /**
     * Whether a system confirmation surface is visible, fail-closed: a throwing probe is logged
     * (class name only) and treated as visible for this check instead of crashing the gate.
     */
    @Suppress("TooGenericExceptionCaught") // a broken probe must deny, not crash, the safety check
    private fun confirmationVisible(): Boolean = try {
        systemConfirmationVisible()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        android.util.Log.w(GATE_TAG, "confirmation-surface probe failed: ${error.javaClass.simpleName}")
        true
    }

    /**
     * Marks the open proposal for (action, target) as shown: its confirmation card just became
     * visible. An entity target is also recorded as a `CONFIRM_CARD` presentation for the
     * proposal's turn (AV-04 (a)), stamped by the log's own clock. For a v3 write proposal the
     * first visibility starts the 5-minute expiry and records its presentation turn, then
     * [ProposalRegistry.onQuestionPresented] supersedes every older presented unresolved v3
     * proposal (AV-17 (c), (e); D-8: supersession happens only when a question is presented, and
     * an unpresented proposal such as a queued app offer is left waiting). The
     * answer window is anchored to the question's speech drain ([ProposalRegistry.onQuestionFinished])
     * and to [listeningWindowEndMs] when the caller knows the planned microphone window; no
     * window is derived from [atMs] alone (D-5). A repeated call on a proposal already shown on
     * screen leaves it unchanged. Appendix B lines are emitted after the gate monitor is
     * released. Returns the shown proposal, or null when the pair has no open proposal.
     *
     * A correction stages a second proposal for the same pair while the first card is still on
     * screen, so the pair alone does not say which one a card belongs to: a card passes its own
     * [proposalId] here and to [anchorListeningWindow], [confirm], [cancel] and [expire]. Without
     * an id the latest open proposal of the pair is used.
     */
    fun markShown(
        action: SensitiveActionKind,
        target: ActionTarget,
        atMs: Long = clock(),
        listeningWindowEndMs: Long? = null,
        proposalId: String? = null,
    ): Proposal? {
        val shown = synchronized(this) {
            val index = openProposalIndex(action, target, proposalId) ?: return@synchronized null
            markShownLocked(index, target, atMs, listeningWindowEndMs)
        }
        val presentedV3Ref = shown
            ?.takeIf { it.action.isV3Write && it.state == ProposalState.SHOWN }
            ?.ref
        if (presentedV3Ref != null) {
            registry.onQuestionPresented(presentedV3Ref, atMs)
        }
        return shown
    }

    private fun markShownLocked(
        index: Int,
        target: ActionTarget,
        atMs: Long,
        listeningWindowEndMs: Long?,
    ): Proposal {
        val current = records[index]
        if (current.action.isV3Write) return showV3ProposalLocked(index, current, atMs, listeningWindowEndMs)
        if (current.state == ProposalState.SHOWN) return current
        val shown = current.copy(state = ProposalState.SHOWN, shownAtMs = atMs)
        records[index] = shown
        val entity = target as? ActionTarget.Entity
        if (entity != null) presentations.recordConfirmCard(entity.ref, shown.turnId)
        return shown
    }

    /**
     * First presentation of a v3 write proposal on screen: sets `shownAtMs` and the 5-minute
     * expiry once, and extends the listening window only when [listeningWindowEndMs] is given;
     * a proposal already presented on a card (`shownAtMs` set) is returned unchanged so repeated
     * show callbacks cannot push its deadlines forward (AV-17 (e)). Supersession of older
     * unresolved proposals happens in [ProposalRegistry.onQuestionPresented], called by
     * [markShown].
     */
    private fun showV3ProposalLocked(
        index: Int,
        current: Proposal,
        atMs: Long,
        listeningWindowEndMs: Long?,
    ): Proposal {
        if (current.shownAtMs != null) return current
        val windowEnd = if (listeningWindowEndMs == null) {
            current.listeningWindowEndMs
        } else {
            maxOf(current.listeningWindowEndMs ?: Long.MIN_VALUE, listeningWindowEndMs)
        }
        val shown = current.copy(
            state = ProposalState.SHOWN,
            shownAtMs = atMs,
            presentedTurnId = current.presentedTurnId ?: current.turnId,
            listeningWindowEndMs = windowEnd,
            expiresAtMs = maxOf(current.expiresAtMs ?: Long.MIN_VALUE, atMs + ProposalRegistry.PROPOSAL_TTL_MS),
        )
        records[index] = shown
        return shown
    }

    /**
     * Anchors the listening window end of a v3 write proposal already shown on screen to the
     * microphone window the Stage planned at the end of speech (AV-17 (d)) — the Stage reports
     * that window after the card's show callback, in `CARD` mode while a confirmation card is
     * visible or in `QUESTION` mode after a spoken question — so [markShown] alone would close
     * the window early. Only ever extends the deadline (`max`), so repeated calls and a proposal
     * not yet shown leave it unchanged. Returns the updated proposal, or null when none changed.
     */
    fun anchorListeningWindow(
        action: SensitiveActionKind,
        target: ActionTarget,
        listeningWindowEndMs: Long,
        proposalId: String? = null,
    ): Proposal? {
        if (!action.isV3Write) return null
        return synchronized(this) {
            val index = openProposalIndex(action, target, proposalId) ?: return@synchronized null
            val current = records[index]
            if (current.shownAtMs == null) return@synchronized null
            val windowEnd = maxOf(current.listeningWindowEndMs ?: Long.MIN_VALUE, listeningWindowEndMs)
            if (windowEnd == current.listeningWindowEndMs) return@synchronized null
            val updated = current.copy(listeningWindowEndMs = windowEnd)
            records[index] = updated
            updated
        }
    }

    /**
     * Anchors the presentation of the latest unresolved `SHOWN` v3 write proposal [ref] to the
     * turn and listening window that delivered it (Section 4.8.5, AV-17 (d)); see
     * [ProposalRegistry.anchorPresentation]. The first call replaces the provisional presented
     * turn id, records the presentation and refreshes the 5-minute expiry from [atMs]; later
     * calls keep the turn id and only extend the window. Returns the updated proposal, or null
     * when no proposal of this gate can be anchored.
     */
    fun anchorSystemProposal(
        ref: String,
        presentedTurnId: Long,
        listeningWindowEndMs: Long,
        atMs: Long = clock(),
    ): Proposal? = registry.anchorPresentation(ref, presentedTurnId, listeningWindowEndMs, atMs)

    /**
     * Confirms the open proposal for (action, target): a tap on the confirmation card's Call or
     * number button, and any other harness-accepted confirmation. The voice confirmation retry
     * marks its open proposal CONFIRMED inside [check] when voice confirmation is armed. Returns
     * false when the pair has no open proposal.
     */
    fun confirm(
        action: SensitiveActionKind,
        target: ActionTarget,
        atMs: Long = clock(),
        proposalId: String? = null,
    ): Boolean {
        val lines = ArrayList<ProposalEvent>()
        val closed = synchronized(this) {
            closeLocked(openProposalIndex(action, target, proposalId), ProposalState.CONFIRMED, atMs, lines)
        }
        lines.forEach { emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return closed
    }

    /**
     * Cancels the open proposal when the driver closes the confirmation. Also the transition for
     * a staged card that was dropped or superseded before it became visible. A registered v3
     * proposal emits its Appendix B `cancelled` line, after the gate monitor is released.
     */
    fun cancel(
        action: SensitiveActionKind,
        target: ActionTarget,
        atMs: Long = clock(),
        proposalId: String? = null,
    ): Boolean {
        val lines = ArrayList<ProposalEvent>()
        val closed = synchronized(this) {
            closeLocked(openProposalIndex(action, target, proposalId), ProposalState.CANCELLED, atMs, lines)
        }
        lines.forEach { emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return closed
    }

    /**
     * Expires the shown proposal for (action, target) when its confirmation card times out
     * unanswered. A staged card that never became visible cannot expire: returns false. A
     * registered v3 proposal emits its Appendix B `expired` line, after the gate monitor is
     * released.
     */
    fun expire(
        action: SensitiveActionKind,
        target: ActionTarget,
        atMs: Long = clock(),
        proposalId: String? = null,
    ): Boolean {
        val lines = ArrayList<ProposalEvent>()
        val expired = synchronized(this) {
            val index = records.indexOfLast {
                it.isFor(action, target, proposalId) && it.state == ProposalState.SHOWN
            }
            expireLocked(index, atMs, lines)
        }
        lines.forEach { emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return expired
    }

    private fun expireLocked(index: Int, atMs: Long, lines: MutableList<ProposalEvent>): Boolean {
        if (index < 0) return false
        val expired = records[index].copy(state = ProposalState.EXPIRED, closedAtMs = atMs)
        records[index] = expired
        if (expired.ref != null) lines += proposalEvent(expired, ProposalEventOutcome.EXPIRED)
        return true
    }

    /** The latest open (staged or shown) proposal for (action, target), or null when none is open. */
    @Synchronized
    fun openProposal(action: SensitiveActionKind, target: ActionTarget): Proposal? =
        openProposalIndex(action, target)?.let { records[it] }

    /** True while a confirmation card is visible; the conversation's idle expiry stays suspended. */
    @Synchronized
    fun hasVisibleConfirmation(nowMs: Long = clock()): Boolean = records.any { proposal ->
        proposal.state == ProposalState.SHOWN &&
            proposal.windowStartMs?.let { start ->
                (nowMs - start) in 0..PresentationLog.PRESENTED_WINDOW_MS
            } == true
    }

    /** Snapshot of every proposal recorded in this conversation, oldest first. */
    @Synchronized
    fun proposals(): List<Proposal> = records.toList()

    /** Drops every proposal and resets ids and refs; called when the conversation ends. */
    @Synchronized
    fun clear() {
        records.clear()
        nextProposalId = 1
        registry.clear()
    }

    /**
     * Supersedes every older presented unresolved v3 write proposal except [keepId] (AV-17 (c): a
     * newer presented proposal supersedes older unresolved ones). A proposal counts as presented
     * only once it has a ref; one without a ref (an app offer that
     * [ProposalRegistry.offerFromApp] left queued, or a staged proposal not yet registered) was
     * never asked, so another question leaves it unchanged rather than superseding it (D-8).
     * Unresolved here means open, sending its background write, waiting for an `outcome_unknown`
     * retry, a `CONFIRMED` proposal awaiting a retry, or a `FAILED` write that may still be
     * retried after a fresh yes; a newer presentation therefore also closes those. Callers hold
     * the gate monitor. Returns the superseded proposals (each has a ref); the caller collects and
     * emits their Appendix B lines after releasing the gate monitor.
     */
    internal fun supersedeUnresolvedV3Locked(keepId: String, atMs: Long): List<Proposal> {
        val superseded = ArrayList<Proposal>()
        records.indices.forEach { index ->
            val other = records[index]
            if (other.id == keepId || !other.action.isV3Write || other.ref == null) return@forEach
            if (!other.isUnresolved) return@forEach
            val updated = other.copy(state = ProposalState.SUPERSEDED, closedAtMs = atMs)
            records[index] = updated
            superseded += updated
        }
        return superseded
    }

    /**
     * Disarms every older open v2 confirmation (a card awaiting the driver's answer) when an app
     * offer is presented as a SYSTEM question (HAR-16): a later "ja" can no longer confirm the
     * superseded confirmation. Registered v3 proposals are superseded by
     * [supersedeUnresolvedV3Locked]; v2 cards carry no ref and no Appendix B line. Caller holds
     * the gate monitor.
     */
    internal fun disarmOlderOpenConfirmationsLocked(keepId: String, atMs: Long) {
        records.indices.forEach { index ->
            val other = records[index]
            if (other.id == keepId || other.action.isV3Write || !other.isOpen) return@forEach
            records[index] = other.copy(state = ProposalState.CANCELLED, closedAtMs = atMs)
        }
    }

    private fun closeLocked(
        index: Int?,
        state: ProposalState,
        atMs: Long,
        lines: MutableList<ProposalEvent>,
    ): Boolean {
        if (index == null) return false
        val closed = records[index].copy(state = state, closedAtMs = atMs)
        records[index] = closed
        if (state == ProposalState.CANCELLED && closed.ref != null) {
            lines += proposalEvent(closed, ProposalEventOutcome.CANCELLED)
        }
        return true
    }

    private fun openProposalIndex(action: SensitiveActionKind, target: ActionTarget, proposalId: String? = null): Int? =
        records.indexOfLast { it.isFor(action, target, proposalId) && it.isOpen }.takeIf { it >= 0 }

    private fun Proposal.isFor(action: SensitiveActionKind, target: ActionTarget, proposalId: String?): Boolean =
        this.action == action && this.target == target && (proposalId == null || id == proposalId)

    /**
     * Whether an earlier proposal allows the action. A CONFIRMED proposal allows within the
     * 10-minute window; a SHOWN card that was never answered allows only the immediately
     * following turn, and an EXPIRED proposal never allows (BUG-021 item 3).
     */
    private fun hasAllowingProposal(
        action: SensitiveActionKind,
        target: ActionTarget,
        currentTurnId: Long,
        now: Long,
    ): Boolean = records.any { proposal ->
        proposal.action == action &&
            proposal.target == target &&
            proposal.turnId < currentTurnId &&
            proposal.allowsLater &&
            allowsThisTurn(proposal, currentTurnId) &&
            proposal.windowStartMs?.let { start ->
                (now - start) in 0..PresentationLog.PRESENTED_WINDOW_MS
            } == true
    }

    private fun allowsThisTurn(proposal: Proposal, currentTurnId: Long): Boolean = when (proposal.state) {
        ProposalState.CONFIRMED -> true
        ProposalState.SHOWN -> proposal.turnId == currentTurnId - 1
        else -> false
    }

    /**
     * Marks the open proposal for (action, target) staged in an earlier turn as CONFIRMED: the
     * action is running now through the presentation or voice-confirmation allow rule, so the
     * proposal state reflects reality (Section 4.9). Returns true when such a proposal was
     * closed as confirmed.
     */
    private fun confirmOpenEarlierProposal(
        action: SensitiveActionKind,
        target: ActionTarget,
        currentTurnId: Long,
        now: Long,
    ): Boolean {
        val index = records.indexOfLast {
            it.action == action &&
                it.target == target &&
                it.isOpen &&
                it.turnId < currentTurnId
        }
        if (index < 0) return false
        records[index] = records[index].copy(state = ProposalState.CONFIRMED, closedAtMs = now)
        return true
    }

    private fun stage(action: SensitiveActionKind, target: ActionTarget, turnId: Long, now: Long): Proposal {
        val alreadyStaged = records.lastOrNull {
            it.action == action && it.target == target && it.turnId == turnId && it.state == ProposalState.STAGED
        }
        if (alreadyStaged != null) return alreadyStaged
        records.indices.forEach { index ->
            val previous = records[index]
            if (previous.action == action && previous.target == target && previous.state == ProposalState.STAGED) {
                records[index] = previous.copy(state = ProposalState.CANCELLED, closedAtMs = now)
            }
        }
        val proposal = Proposal(
            id = "pr${nextProposalId++}",
            action = action,
            target = target,
            turnId = turnId,
            stagedAtMs = now,
            opKey = generateOpKey(),
        )
        records += proposal
        return proposal
    }
}

private const val GATE_TAG = "SensitiveActionGate"
private const val NANOS_PER_MS = 1_000_000L
