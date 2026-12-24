package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.AssistantBudgets
import java.security.SecureRandom
import java.util.Base64

/** Refusal reasons of `confirm` (AV-17, Appendix A, Section 4.10 item 2). */
enum class ProposalRefusal(val wire: String) {
    /** No registered proposal has the ref, the turn is not a driver turn, or it was not presented in the preceding turn inside the listening window. */
    NOT_PRESENTED("not_presented"),

    /** A newer proposal was presented, so this one can no longer be confirmed (AV-17 (c)). */
    SUPERSEDED("superseded"),

    /** The confirming turn contains untrusted text (AV-17 (b), S69). */
    TAINTED("tainted"),

    /** The proposal is older than its 5-minute expiry or was expired with its card (AV-17 (e)). */
    EXPIRED("expired"),

    /** The driver cancelled the proposal. */
    CANCELLED("cancelled"),

    /** The write failed or no handler is installed for its kind. */
    FAILED("failed"),
}

/** Result of checking whether `confirm{proposal}` may run (AV-17). */
sealed interface ConfirmDecision {
    /** AV-17 (a)-(e) hold: the proposal may run now. */
    data class Ready(val proposal: Proposal) : ConfirmDecision

    /** The proposal already completed (or its write was replayed): the result is `already_done`. */
    data class AlreadyDone(val proposal: Proposal) : ConfirmDecision

    /** The proposal cannot run; [reason] is the wire failure status. */
    data class Refused(val reason: ProposalRefusal) : ConfirmDecision
}

/** Outcome of running a confirmed v3 write proposal's handler (Section 4.10 item 2). */
enum class ProposalOutcome(val wire: String) {
    DONE("done"),
    ALREADY_DONE("already_done"),
    OUTCOME_UNKNOWN("outcome_unknown"),
    FAILED("failed"),
}

/**
 * Result of one [ProposalHandler.execute]. [hint] is the model-facing hint of a failed or
 * uncertain write; null uses the default hint of the outcome.
 */
data class ProposalExecutionResult(val outcome: ProposalOutcome, val hint: String? = null) {
    companion object {
        /** A write that completed. */
        fun done(hint: String? = null): ProposalExecutionResult = ProposalExecutionResult(ProposalOutcome.DONE, hint)

        /** A write the phone reported as already applied for the same `op_key` (S74). */
        fun alreadyDone(hint: String? = null): ProposalExecutionResult =
            ProposalExecutionResult(ProposalOutcome.ALREADY_DONE, hint)

        /** A write whose outcome is unknown (a timeout): the proposal stays retryable with its `op_key`. */
        fun outcomeUnknown(hint: String? = null): ProposalExecutionResult =
            ProposalExecutionResult(ProposalOutcome.OUTCOME_UNKNOWN, hint)

        /** A write that did not happen. */
        fun failed(hint: String? = null): ProposalExecutionResult = ProposalExecutionResult(ProposalOutcome.FAILED, hint)
    }
}

/**
 * Executes one confirmed v3 write proposal (Section 4.10 item 2). Each write capability
 * (`calendar_change`, `reminders`, `send_message`) contributes a handler for its kind to the
 * Hilt `Set<ProposalHandler>` multibinding. The handler sends the write with
 * [Proposal.opKey] as its idempotency key and [Proposal.normalizedArguments] as its parameters;
 * a timeout returns [ProposalExecutionResult.outcomeUnknown], a replayed write
 * [ProposalExecutionResult.alreadyDone].
 *
 * On [ProposalOutcome.DONE] the `confirm` call ends the turn with no model reply, so the handler
 * must speak the confirmation itself through the Stage's app-phrase path (AV-14, Section 4.10
 * item 9); on [ProposalOutcome.OUTCOME_UNKNOWN] and [ProposalOutcome.FAILED] the model explains
 * using the returned [ProposalExecutionResult.hint].
 */
interface ProposalHandler {
    /** The v3 write kind this handler executes. */
    val kind: SensitiveActionKind

    /** Runs the write; a failed write returns [ProposalExecutionResult.failed] instead of throwing. */
    suspend fun execute(proposal: Proposal): ProposalExecutionResult
}

/** The installed [ProposalHandler]s of the confirmed v3 write proposals, looked up by kind. */
class ProposalHandlers(private val handlers: Set<@JvmSuppressWildcards ProposalHandler> = emptySet()) {
    /** The handler for [kind], or null when no write capability is installed for it. */
    fun handlerFor(kind: SensitiveActionKind): ProposalHandler? = handlers.firstOrNull { it.kind == kind }

    companion object {
        /** No handlers: used by detached harnesses and before any write capability is installed. */
        val EMPTY: ProposalHandlers = ProposalHandlers()
    }
}

/** Outcomes of the Appendix B proposal event lines: `proposal xN (<summary>) <outcome>`. */
enum class ProposalEventOutcome(val wire: String) {
    CONFIRMED_BY_TAP("confirmed by tap"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    SUPERSEDED("superseded"),
}

/**
 * Formats the Appendix B event line of a registered proposal:
 * `proposal xN (<summary>) confirmed by tap | cancelled | expired | superseded`. A proposal
 * without a summary omits the parenthesised part.
 */
fun proposalEventLine(proposal: Proposal, outcome: ProposalEventOutcome): String {
    val ref = proposal.ref ?: proposal.id
    val summary = proposal.summary?.trim().orEmpty()
    return if (summary.isEmpty()) {
        "proposal $ref ${outcome.wire}"
    } else {
        "proposal $ref ($summary) ${outcome.wire}"
    }
}

/** Creates the 128-bit idempotency key of a write: base64url without padding (LP.6). */
internal fun generateOpKey(): String {
    val bytes = ByteArray(OP_KEY_BYTES)
    OP_KEY_RANDOM.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Per-conversation index of the `x<n>` proposal refs over [SensitiveActionGate]'s records
 * (AV-17, Section 4.10 item 2). It is not a second store: every lifecycle change writes the
 * proposal back into the gate's record list, so [SensitiveActionGate.proposals] stays the single
 * source of truth and a new conversation (a fresh gate or [clear]) starts its refs at `x1`.
 *
 * Lifecycle of a v3 write proposal:
 * 1. the write tool calls [SensitiveActionGate.check] (VOICE, TYPED or CARD_ACTION turn), which
 *    stages the proposal with a fresh `op_key`;
 * 2. the tool calls [register], which assigns the ref `x<n>`, stores the summary and normalized
 *    arguments, marks the proposal presented in its turn (the listening window starts now and a
 *    provisional 5-minute expiry is set) and supersedes every older unresolved v3 proposal
 *    (state `SUPERSEDED`); an app-created proposal registered before its SYSTEM turn exists is
 *    re-anchored to the delivered turn and its speech-end window with [anchorPresentation],
 *    which also refreshes the expiry from that first presentation (Section 4.8.5);
 * 3. the driver answers: `confirm{proposal}` runs [beginConfirm] (AV-17 (a)-(e) and the move to
 *    `CONFIRMED` in one gate-monitor block) and then the handler; a tap on the card runs
 *    [confirmByTap] and then the handler;
 * 4. [settle] records the handler's outcome: `DONE`, `UNKNOWN` (retry reuses the `op_key`) or
 *    remains `CONFIRMED` on failure (retryable only while it is the latest unresolved proposal
 *    and inside its expiry); a cancellation or expiry of the card calls
 *    [SensitiveActionGate.cancel] / [expire].
 *
 * Appendix B event lines (`confirmed by tap`, `cancelled`, `expired`, `superseded`) go to the
 * gate's proposal event sink ([SensitiveActionGate.setProposalEventSink]); every method collects
 * them under the gate monitor and emits them after releasing it.
 */
@Suppress("TooManyFunctions") // the proposal lifecycle: register, evaluate, confirm, settle, cancel
class ProposalRegistry internal constructor(private val gate: SensitiveActionGate) {
    private val refs = LinkedHashMap<String, String>()
    private var nextRef = 1

    /** Ids of proposals whose handler is running right now (a `confirm` or a card tap). */
    private val inFlight = HashSet<String>()

    /** Ids of v3 proposals whose `presentedTurnId` was anchored to their delivered SYSTEM turn. */
    private val anchoredPresentations = HashSet<String>()

    /**
     * Registers a staged v3 write [proposal] for presentation in its own turn: assigns the ref
     * `x<n>` (stable once assigned), stores [summary] and the normalized [arguments], marks it
     * `SHOWN` and presented in its turn, supersedes every older unresolved v3 proposal and sets
     * a provisional 5-minute expiry from [atMs]. An app-created proposal is anchored to its
     * delivered turn with [anchorPresentation], which refreshes that expiry from the first
     * presentation (AV-17 (e)). The listening window ends at [listeningWindowEndMs] when given
     * (the anchor of the question's speech), otherwise [AssistantBudgets.QUESTION_LISTEN_MS]
     * after [atMs]. The `op_key` was created when the gate staged the proposal and is kept as
     * is. Returns the updated proposal, or null when [proposal] is no longer a record of the
     * gate.
     */
    fun register(
        proposal: Proposal,
        summary: String,
        arguments: String,
        atMs: Long = gate.nowMs(),
        listeningWindowEndMs: Long? = null,
    ): Proposal? {
        val lines = ArrayList<String>()
        val request = RegistrationRequest(proposal, summary, arguments, atMs, listeningWindowEndMs)
        val updated = synchronized(gate) {
            registerLocked(request, lines)
        } ?: return null
        lines.forEach { gate.emitProposalEvent(it) }
        return updated
    }

    /**
     * Anchors the presentation of the latest unresolved `SHOWN` v3 proposal [ref] to the turn
     * that actually delivered it (Section 4.8.5, AV-17 (d)): an app-created proposal is
     * registered before its SYSTEM turn exists, so its provisional turn id and listening window
     * are replaced by the delivered turn's. The first call overwrites `presentedTurnId` with
     * [presentedTurnId], sets `shownAtMs` to [atMs] and refreshes the 5-minute expiry from [atMs]
     * (never shortened, AV-17 (e)); later calls keep the anchored turn id and only extend the
     * listening window. The window only ever grows (`max(current, listeningWindowEndMs)`); the
     * state is unchanged and no Appendix B line is emitted, so [evaluateConfirm] still applies
     * every AV-17 rule.
     *
     * Returns the updated proposal, or null when [ref] is unknown, is not `SHOWN`, is no longer
     * the latest unresolved v3 proposal, or already expired at [atMs].
     */
    fun anchorPresentation(
        ref: String,
        presentedTurnId: Long,
        listeningWindowEndMs: Long,
        atMs: Long = gate.nowMs(),
    ): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref) ?: return@synchronized null
        if (proposal.state != ProposalState.SHOWN) return@synchronized null
        if (latestUnresolvedLocked()?.id != proposal.id) return@synchronized null
        val expiresAt = proposal.expiresAtMs
        if (expiresAt != null && atMs > expiresAt) return@synchronized null
        val firstAnchor = anchoredPresentations.add(proposal.id)
        val anchored = proposal.copy(
            presentedTurnId = if (firstAnchor) presentedTurnId else proposal.presentedTurnId,
            shownAtMs = proposal.shownAtMs ?: atMs,
            listeningWindowEndMs = maxOf(proposal.listeningWindowEndMs ?: Long.MIN_VALUE, listeningWindowEndMs),
            expiresAtMs = if (firstAnchor) {
                maxOf(proposal.expiresAtMs ?: Long.MIN_VALUE, atMs + PROPOSAL_TTL_MS)
            } else {
                proposal.expiresAtMs
            },
        )
        if (anchored == proposal) proposal else replaceLocked(anchored)
    }

    /**
     * Closes the `SHOWN` v3 proposal [ref] as `CANCELLED` without an Appendix B event line: used
     * when an app-created proposal's question window never opened, so a later `confirm` can no
     * longer pass (AV-17 (d)). A proposal already confirmed, done or otherwise settled is left
     * unchanged. Returns the updated proposal, or null when [ref] is unknown or not `SHOWN`.
     */
    fun abandonShown(ref: String, atMs: Long = gate.nowMs()): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref)?.takeIf { it.state == ProposalState.SHOWN } ?: return@synchronized null
        anchoredPresentations -= proposal.id
        replaceLocked(proposal.copy(state = ProposalState.CANCELLED, closedAtMs = atMs))
    }

    /** The proposal indexed under [ref], or null when no proposal of this conversation has it. */
    fun byRef(ref: String): Proposal? = synchronized(gate) { byRefLocked(ref) }

    /**
     * The latest unresolved presented v3 write proposal: registered and open, waiting for a
     * retry after `outcome_unknown`, or `CONFIRMED` after a failed write awaiting a retry.
     */
    fun latestUnresolved(): Proposal? = synchronized(gate) { latestUnresolvedLocked() }

    /**
     * Cancels the registered proposal [ref] (the driver cancelled or the card was dismissed):
     * marks it `CANCELLED`, emits its Appendix B `cancelled` line and returns the updated
     * proposal, or null when no open proposal has that ref.
     */
    fun cancel(ref: String, atMs: Long = gate.nowMs()): Proposal? {
        val lines = ArrayList<String>()
        val cancelled = synchronized(gate) {
            val proposal = byRefLocked(ref)?.takeIf { it.isOpen } ?: return null
            val updated = replaceLocked(proposal.copy(state = ProposalState.CANCELLED, closedAtMs = atMs))
            lines += proposalEventLine(updated, ProposalEventOutcome.CANCELLED)
            updated
        }
        lines.forEach { gate.emitProposalEvent(it) }
        return cancelled
    }

    /**
     * Emits one Appendix B proposal event [line] to the conversation's event sink; returns true
     * when a sink consumed it. A caller with its own event log (the card tap handler) records the
     * line there when this returns false.
     */
    fun emitEvent(line: String): Boolean = gate.emitProposalEvent(line)

    /**
     * Checks AV-17 (a)-(e) for `confirm{[ref]}` in a turn of [origin] with numeric id
     * [currentTurnId] without confirming the proposal (a dry run; [beginConfirm] is the path
     * `confirm` uses). An expired proposal is still marked `EXPIRED` with its Appendix B line:
     * (a) only a VOICE or TYPED turn confirms; (b) a tainted turn is refused with `tainted`;
     * (e) a cancelled, superseded or expired (over 5 minutes) proposal is refused with its
     * status; (c) the proposal must be the latest unresolved presented proposal; (d) it must have
     * been presented in the immediately preceding turn ([currentTurnId] - 1) and [atMs] must be
     * inside the listening window that followed it. A proposal waiting for a retry after
     * `outcome_unknown`, or after a failed write, is ready again with the same `op_key` while it
     * is the latest unresolved proposal. A proposal whose handler is already running is refused
     * with `not_presented`. A completed proposal answers [ConfirmDecision.AlreadyDone].
     */
    fun evaluateConfirm(
        ref: String,
        origin: ActionOrigin,
        currentTurnId: Long,
        tainted: Boolean,
        atMs: Long = gate.nowMs(),
    ): ConfirmDecision {
        val lines = ArrayList<String>()
        val request = ConfirmRequest(ref, origin, currentTurnId, tainted, atMs)
        val decision = synchronized(gate) {
            evaluateLocked(request, lines)
        }
        lines.forEach { gate.emitProposalEvent(it) }
        return decision
    }

    /**
     * Atomically applies AV-17 (a)-(e) to `confirm{[ref]}` and, when the proposal may run, marks
     * it `CONFIRMED` before the gate monitor is released, so a concurrent cancel, expiry,
     * supersede or card tap can no longer take the proposal away from the handler that is about
     * to run. An `outcome_unknown` or failed-write retry keeps its state and becomes ready again
     * with its `op_key`. Use this instead of [evaluateConfirm] before running a handler.
     */
    fun beginConfirm(
        ref: String,
        origin: ActionOrigin,
        currentTurnId: Long,
        tainted: Boolean,
        atMs: Long = gate.nowMs(),
    ): ConfirmDecision {
        val lines = ArrayList<String>()
        val request = ConfirmRequest(ref, origin, currentTurnId, tainted, atMs)
        val decision = synchronized(gate) {
            val result = evaluateLocked(request, lines)
            val ready = if (result is ConfirmDecision.Ready && result.proposal.isOpen) {
                ConfirmDecision.Ready(replaceLocked(result.proposal.copy(state = ProposalState.CONFIRMED, closedAtMs = atMs)))
            } else {
                result
            }
            if (ready is ConfirmDecision.Ready) inFlight += ready.proposal.id
            ready
        }
        lines.forEach { gate.emitProposalEvent(it) }
        return decision
    }

    /**
     * Confirms the open proposal [proposalId] on a tap of its confirmation card's primary button
     * (AV-17, CARD_ACTION): marks it `CONFIRMED` and returns it, or null when the gate has no
     * open proposal with that id. The tap reuses the staged `op_key`; it bypasses the
     * listening-window and preceding-turn rules because the driver tapped this card.
     */
    fun confirmByTap(proposalId: String, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            val index = gate.records.indexOfFirst { it.id == proposalId && it.isOpen }
            if (index < 0) return null
            val confirmed = gate.records[index].copy(state = ProposalState.CONFIRMED, closedAtMs = atMs)
            gate.records[index] = confirmed
            inFlight += confirmed.id
            return confirmed
        }
    }

    /**
     * Records the handler [outcome] of the confirmed proposal [proposalId]: `DONE` and
     * `ALREADY_DONE` close it as `DONE`; `OUTCOME_UNKNOWN` moves it to `UNKNOWN` so a retry
     * reuses its `op_key`; `FAILED` leaves it `CONFIRMED` for a retry while it is the latest
     * unresolved proposal. A proposal superseded while its handler ran stays `SUPERSEDED` for
     * `OUTCOME_UNKNOWN` and `FAILED`, so it can never become confirmable again (AV-17 (c)).
     * Releases the in-flight marker. Returns the updated proposal, or null when it is unknown.
     */
    fun settle(proposalId: String, outcome: ProposalOutcome, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            inFlight -= proposalId
            val index = gate.records.indexOfFirst { it.id == proposalId }
            if (index < 0) return null
            // A superseded write stays superseded when a newer proposal was presented while it ran.
            val keepSuperseded = outcome == ProposalOutcome.FAILED || outcome == ProposalOutcome.OUTCOME_UNKNOWN
            if (keepSuperseded && gate.records[index].state == ProposalState.SUPERSEDED) {
                return gate.records[index]
            }
            val state = when (outcome) {
                ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> ProposalState.DONE
                ProposalOutcome.OUTCOME_UNKNOWN -> ProposalState.UNKNOWN
                ProposalOutcome.FAILED -> ProposalState.CONFIRMED
            }
            val closed = if (state == ProposalState.CONFIRMED) gate.records[index].closedAtMs else atMs
            val settled = gate.records[index].copy(state = state, closedAtMs = closed)
            gate.records[index] = settled
            return settled
        }
    }

    /**
     * Closes the proposal [proposalId] as `CANCELLED` without an Appendix B event line: used
     * when a tap or `confirm` accepted it but it cannot run (no live conversation or no
     * installed handler for its kind), so it is never confirmable again. Releases the in-flight
     * marker. Returns the updated proposal, or null when it is unknown.
     */
    fun abandon(proposalId: String, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            inFlight -= proposalId
            val index = gate.records.indexOfFirst { it.id == proposalId }
            if (index < 0) return null
            val current = gate.records[index]
            if (!current.isOpen && current.state != ProposalState.CONFIRMED) return current
            val closed = current.copy(state = ProposalState.CANCELLED, closedAtMs = atMs)
            gate.records[index] = closed
            return closed
        }
    }

    /** Drops every ref; called by [SensitiveActionGate.clear] when the conversation ends. */
    internal fun clear() {
        synchronized(gate) {
            refs.clear()
            nextRef = 1
            inFlight.clear()
            anchoredPresentations.clear()
        }
    }

    /** The inputs of one [register] call, grouped for [registerLocked]. */
    private data class RegistrationRequest(
        val proposal: Proposal,
        val summary: String,
        val arguments: String,
        val atMs: Long,
        val listeningWindowEndMs: Long?,
    )

    private fun registerLocked(request: RegistrationRequest, lines: MutableList<String>): Proposal? {
        val index = gate.records.indexOfFirst { it.id == request.proposal.id }
        if (index < 0) return null
        val current = gate.records[index]
        if (!current.isOpen && current.state != ProposalState.UNKNOWN) return null
        val ref = refs.entries.firstOrNull { it.value == request.proposal.id }?.key ?: "x${nextRef++}"
        refs[ref] = request.proposal.id
        anchoredPresentations -= request.proposal.id
        val registered = current.copy(
            ref = ref,
            summary = request.summary,
            normalizedArguments = request.arguments,
            opKey = current.opKey,
            state = ProposalState.SHOWN,
            presentedTurnId = current.presentedTurnId ?: current.turnId,
            listeningWindowEndMs = current.listeningWindowEndMs
                ?: request.listeningWindowEndMs
                ?: (request.atMs + AssistantBudgets.QUESTION_LISTEN_MS),
            expiresAtMs = current.expiresAtMs ?: (request.atMs + PROPOSAL_TTL_MS),
        )
        gate.records[index] = registered
        gate.supersedeUnresolvedV3Locked(keepId = registered.id, atMs = request.atMs)
            .forEach { if (it.ref != null) lines += proposalEventLine(it, ProposalEventOutcome.SUPERSEDED) }
        return registered
    }

    /** The AV-17 inputs of one `confirm` check, grouped for [evaluateLocked]. */
    private data class ConfirmRequest(
        val ref: String,
        val origin: ActionOrigin,
        val currentTurnId: Long,
        val tainted: Boolean,
        val atMs: Long,
    )

    private fun evaluateLocked(request: ConfirmRequest, lines: MutableList<String>): ConfirmDecision {
        val proposal = byRefLocked(request.ref) ?: return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        // (a) only a driver's voice or typed turn confirms; AUTOMATION and SYSTEM never do.
        if (!request.origin.canConfirmProposal) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        // (b) untrusted text in the turn blocks the confirmation (S69).
        if (request.tainted) return ConfirmDecision.Refused(ProposalRefusal.TAINTED)
        settledRefusal(proposal)?.let { return it }
        // (e) a proposal over its 5-minute expiry can no longer run.
        if (expiryRefusal(proposal, request.atMs, lines)) return ConfirmDecision.Refused(ProposalRefusal.EXPIRED)
        // A handler that is already running (a concurrent confirm or card tap) must not run twice.
        if (proposal.id in inFlight) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        // A retry after `outcome_unknown` (S74) or after a failed write reruns with the same
        // op_key, but only while it is still the latest unresolved proposal (AV-17 (c)).
        if (proposal.state == ProposalState.UNKNOWN || proposal.state == ProposalState.CONFIRMED) {
            val latest = latestUnresolvedLocked()
            if (latest == null || latest.id != proposal.id) return ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
            return ConfirmDecision.Ready(proposal)
        }
        return presentationDecisionLocked(proposal, request.currentTurnId, request.atMs)
    }

    /** The refusal of a proposal that already reached a terminal state, or null while it can still run. */
    private fun settledRefusal(proposal: Proposal): ConfirmDecision? = when (proposal.state) {
        ProposalState.SUPERSEDED -> ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        ProposalState.CANCELLED -> ConfirmDecision.Refused(ProposalRefusal.CANCELLED)
        ProposalState.EXPIRED -> ConfirmDecision.Refused(ProposalRefusal.EXPIRED)
        ProposalState.DONE -> ConfirmDecision.AlreadyDone(proposal)
        ProposalState.STAGED, ProposalState.SHOWN, ProposalState.CONFIRMED, ProposalState.UNKNOWN -> null
    }

    /** Marks [proposal] expired and records its Appendix B event when [atMs] passed its expiry. */
    private fun expiryRefusal(proposal: Proposal, atMs: Long, lines: MutableList<String>): Boolean {
        val expiresAt = proposal.expiresAtMs ?: return false
        if (atMs <= expiresAt) return false
        val expired = replaceLocked(proposal.copy(state = ProposalState.EXPIRED, closedAtMs = atMs))
        lines += proposalEventLine(expired, ProposalEventOutcome.EXPIRED)
        return true
    }

    /**
     * Rules (c) and (d): [proposal] must be the latest unresolved presented proposal, presented in
     * the immediately preceding turn ([currentTurnId] - 1) and still inside its listening window.
     */
    private fun presentationDecisionLocked(proposal: Proposal, currentTurnId: Long, atMs: Long): ConfirmDecision {
        val latest = latestUnresolvedLocked()
        if (latest == null || latest.id != proposal.id) return ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        val presentedTurn = proposal.presentedTurnId
        if (presentedTurn == null || presentedTurn != currentTurnId - 1) {
            return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        }
        val windowEnd = proposal.listeningWindowEndMs
        if (windowEnd == null || atMs > windowEnd) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        return ConfirmDecision.Ready(proposal)
    }

    private fun byRefLocked(ref: String): Proposal? =
        refs[ref]?.let { id -> gate.records.firstOrNull { it.id == id } }

    private fun latestUnresolvedLocked(): Proposal? =
        gate.records.lastOrNull { it.action.isV3Write && it.ref != null && isUnresolved(it) }

    private fun replaceLocked(updated: Proposal): Proposal {
        val index = gate.records.indexOfFirst { it.id == updated.id }
        if (index >= 0) gate.records[index] = updated
        return updated
    }

    /** Open, waiting for an `outcome_unknown` retry, or a failed `CONFIRMED` awaiting a retry. */
    private fun isUnresolved(proposal: Proposal): Boolean =
        proposal.isOpen || proposal.state == ProposalState.UNKNOWN || proposal.state == ProposalState.CONFIRMED

    companion object {
        /** Lifetime of a presented v3 proposal (AV-17 (e)): 5 minutes. */
        const val PROPOSAL_TTL_MS = 300_000L
    }
}

/** Random bytes of an `op_key`: 128 bits (Section 4.3.4, LP.6). */
private const val OP_KEY_BYTES = 16

private val OP_KEY_RANDOM = SecureRandom()
