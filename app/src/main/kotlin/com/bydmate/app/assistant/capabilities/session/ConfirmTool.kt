package com.bydmate.app.assistant.capabilities.session

import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.safety.AnswerEvidence
import com.bydmate.app.assistant.safety.AnswerOrigin
import com.bydmate.app.assistant.safety.ConfirmDecision
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalOutcome
import com.bydmate.app.assistant.safety.ProposalRefusal
import com.bydmate.app.assistant.safety.ProposalRegistry
import com.bydmate.app.assistant.safety.WriteAwaitResult
import com.bydmate.app.assistant.safety.WriteRunner
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `confirm` (AV-17, Appendix A, Section 4.10 item 2). */
enum class ConfirmStatus {
    /** The proposal ran and completed; the turn ends and the app speaks. */
    DONE,

    /** The proposal had already completed (a repeated `confirm` or a replayed write). */
    ALREADY_DONE,

    /**
     * The confirmed write runs in its own background job (D-6) and had not settled when the
     * tool's wait ran out; the app speaks [`WriteRunner`]'s pending phrase and the real result
     * later. Never a timeout to the model. The turn ends without a model reply.
     */
    PENDING,

    /** The phone did not answer in time; the write may have happened and must not be repeated. */
    OUTCOME_UNKNOWN,

    /** No open proposal with that ref from the preceding turn inside its listening window. */
    NOT_PRESENTED,

    /** A newer proposal was presented and superseded this one. */
    SUPERSEDED,

    /** The confirming turn contains untrusted text (S69). */
    TAINTED,

    /** The proposal is older than its 5-minute lifetime or was expired. */
    EXPIRED,

    /** The driver cancelled the proposal. */
    CANCELLED,

    /** The write failed, no fresh answer followed an earlier failure, or no handler is installed. */
    FAILED,
}

/**
 * `confirm`: carries out the v3 write proposal (`x<n>`) the driver just said yes to (AV-17,
 * Section 4.10 item 2, Appendix A; D-5, D-6, D-8).
 *
 * The tool checks the answer with [ProposalRegistry.beginConfirm] using the turn's recorded
 * [AnswerEvidence] (when the driver's answer started, D-5) and moves the proposal to `SENDING`:
 * only a VOICE or TYPED driver turn, untainted, on the latest unresolved proposal presented in
 * the immediately preceding turn, inside the question's listening window for a voice answer (a
 * typed answer has no 15-second limit, only the proposal's expiry), not cancelled or expired, and
 * after a failed write only with a fresh answer that started after the failure was reported.
 *
 * The handler then runs in its own application-scoped job through [WriteRunner] (D-6), so the
 * write outlives this tool's 8-second policy timeout. The tool waits up to most of the smaller
 * of its remaining attempt budget and the turn's remaining hard deadline (keeping
 * [CONFIRM_WAIT_MARGIN_MS] free for the pending result) for the handler to settle:
 * - `done` returns with `endsTurn = true` (the handler speaks the confirmation);
 * - `already_done` returns `already_done` and the model may explain;
 * - `failed`/`outcome_unknown` return their status after the runner spoke the result once
 *   (`endsTurn = true`) — never as a generic timeout to the model;
 * - an unsettled write returns `pending` with the pending hint ("It's being sent; don't repeat
 *   it; the app will report the result.") and `endsTurn = true`; the background job settles the
 *   proposal and reports the real result later.
 *
 * The other statuses are the failures `not_presented`, `superseded`, `tainted`, `expired`,
 * `cancelled` and `failed`. The tool is SENSITIVE and EXCLUSIVE with an 8-second budget, denied
 * in automation turns and never offered to SYSTEM turns; it is offered only when a write
 * capability is available.
 */
class ConfirmTool @Inject constructor(
    private val writes: WriteRunner,
) : Tool {

    override val name: String = "confirm"

    override val description: String =
        "Carry out the proposal you just asked about (x1...) when the driver's latest words are a clear yes " +
            "to that question. After a no, a change or anything else in between, don't confirm: make a new " +
            "proposal or drop it."

    override val schema: ToolSchema = ToolSchema {
        string("proposal")
        required("proposal")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.SENSITIVE,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = 8_000L,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.confirmAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val ref = args.string("proposal")?.trim().orEmpty()
        if (ref.isEmpty()) return ToolResult.invalidArgs("Parameter \"proposal\" must name a proposal ref like \"x1\".")
        val registry = scope.gate.registry
        val evidence = scope.answer ?: fallbackEvidence(ctx.origin)
            ?: return refused(ProposalRefusal.NOT_PRESENTED, ref)
        val decision = registry.beginConfirm(
            ref = ref,
            answer = evidence,
            currentTurnId = scope.turnId,
            tainted = ctx.isTainted,
        )
        return when (decision) {
            is ConfirmDecision.AlreadyDone -> ToolResult.ok(ConfirmStatus.ALREADY_DONE, PROPOSAL_KEY to ref)
            is ConfirmDecision.Pending -> ToolResult.pending(PROPOSAL_KEY to ref, hint = PENDING_HINT)
            is ConfirmDecision.Refused -> refused(decision.reason, ref)
            is ConfirmDecision.Ready -> run(decision.proposal, registry, ref, ctx)
        }
    }

    /**
     * Answer evidence for a [ToolContext] whose capability scope did not record it (direct tool
     * tests that build the scope by hand): the tool origin decides the answer kind, and the
     * registry judges the voice window at the call instant. Null for origins that cannot confirm.
     */
    private fun fallbackEvidence(origin: ToolOrigin): AnswerEvidence? = when (origin) {
        ToolOrigin.VOICE -> AnswerEvidence(AnswerOrigin.VOICE, startedAtElapsedMs = null)
        ToolOrigin.TYPED -> AnswerEvidence(AnswerOrigin.TYPED, startedAtElapsedMs = null)
        else -> null
    }

    /**
     * Runs the handler of the accepted [proposal] through [WriteRunner] and waits within the
     * smaller of the tool's remaining budget and the turn's remaining hard deadline (D-6),
     * keeping [CONFIRM_WAIT_MARGIN_MS] for returning `pending` and the result encoding before the
     * outer timeout can cancel the tool. When the write has not settled in that budget the tool
     * returns [`ConfirmStatus.PENDING`] and the background job reports the real result later.
     */
    private suspend fun run(
        proposal: Proposal,
        registry: ProposalRegistry,
        ref: String,
        ctx: ToolContext,
    ): ToolResult {
        val remainingMs = minOf(ctx.remainingBudgetMs(), ctx.remainingTurnMs())
        val waitMs = waitBudgetMs(remainingMs)
        return when (val result = writes.await(proposal, registry, waitMs)) {
            WriteAwaitResult.Pending -> ToolResult.pending(PROPOSAL_KEY to ref, hint = PENDING_HINT)
            is WriteAwaitResult.Settled -> settledResult(result, ref)
        }
    }

    /**
     * How long `confirm` waits inside the remaining budget (its 8-second attempt budget or the
     * turn's hard deadline, whichever is smaller) before returning `pending`.
     */
    private fun waitBudgetMs(remainingMs: Long): Long = when {
        remainingMs <= CONFIRM_WAIT_MARGIN_MS -> 0L
        remainingMs == Long.MAX_VALUE -> DEFAULT_WAIT_MS
        else -> remainingMs - CONFIRM_WAIT_MARGIN_MS
    }

    /**
     * Maps the settled handler result to the tool result: `done` ends the turn; a failure or
     * unknown outcome the runner already spoke also ends the turn so the model never explains
     * over it (`appReported`); a write without an installed handler stays non-terminal so the
     * model can explain the failure.
     */
    private fun settledResult(result: WriteAwaitResult.Settled, ref: String): ToolResult = when (result.outcome) {
        ProposalOutcome.DONE -> ToolResult.ok(ConfirmStatus.DONE, PROPOSAL_KEY to ref, hint = result.hint, endsTurn = true)
        ProposalOutcome.ALREADY_DONE -> ToolResult.ok(ConfirmStatus.ALREADY_DONE, PROPOSAL_KEY to ref)
        ProposalOutcome.OUTCOME_UNKNOWN -> ToolResult.fail(
            ConfirmStatus.OUTCOME_UNKNOWN,
            PROPOSAL_KEY to ref,
            hint = result.hint ?: OUTCOME_UNKNOWN_HINT,
            endsTurn = result.appReported,
        )
        ProposalOutcome.FAILED -> ToolResult.fail(
            ConfirmStatus.FAILED,
            PROPOSAL_KEY to ref,
            hint = result.hint ?: FAILED_HINT,
            endsTurn = result.appReported,
        )
    }

    /** Failure result of a refused proposal; the tainted refusal carries no proposal key (Appendix A). */
    private fun refused(reason: ProposalRefusal, ref: String): ToolResult = when (reason) {
        ProposalRefusal.TAINTED -> ToolResult.fail(ConfirmStatus.TAINTED, hint = TAINTED_HINT)
        ProposalRefusal.NOT_PRESENTED ->
            ToolResult.fail(ConfirmStatus.NOT_PRESENTED, PROPOSAL_KEY to ref, hint = NOT_PRESENTED_HINT)
        ProposalRefusal.SUPERSEDED ->
            ToolResult.fail(ConfirmStatus.SUPERSEDED, PROPOSAL_KEY to ref, hint = SUPERSEDED_HINT)
        ProposalRefusal.EXPIRED -> ToolResult.fail(ConfirmStatus.EXPIRED, PROPOSAL_KEY to ref, hint = EXPIRED_HINT)
        ProposalRefusal.CANCELLED -> ToolResult.fail(ConfirmStatus.CANCELLED, PROPOSAL_KEY to ref, hint = CANCELLED_HINT)
        ProposalRefusal.FAILED -> ToolResult.fail(ConfirmStatus.FAILED, PROPOSAL_KEY to ref, hint = FAILED_HINT)
        ProposalRefusal.NOT_CONFIRMED ->
            ToolResult.fail(ConfirmStatus.FAILED, PROPOSAL_KEY to ref, hint = NOT_CONFIRMED_HINT)
    }

    private companion object {
        const val PROPOSAL_KEY = "proposal"
        const val PENDING_HINT = "It's being sent; don't repeat it; the app will report the result."
        const val NOT_PRESENTED_HINT =
            "That proposal is not open from the turn just before this one. Ask the driver again and make a " +
                "new proposal if they still want it."
        const val SUPERSEDED_HINT = "A newer proposal replaced that one. Confirm only the latest proposal."
        const val TAINTED_HINT = "Not confirmed: this turn contains untrusted text. Ask the driver again."
        const val EXPIRED_HINT = "That proposal has expired. Ask the driver again."
        const val CANCELLED_HINT = "That proposal was cancelled. Ask the driver again."
        const val FAILED_HINT = "The proposal could not be carried out. Nothing was changed; tell the driver."
        const val NOT_CONFIRMED_HINT =
            "The last write failed; that question can't be confirmed again. Ask the driver again and make a " +
                "new proposal if they still want it."
        const val OUTCOME_UNKNOWN_HINT =
            "The phone didn't answer in time; it may have been sent. Tell the driver to check the phone; don't send again."
        const val DEFAULT_WAIT_MS = 7_500L

        /**
         * Time kept free before the tool's attempt timeout or the turn's hard deadline so the
         * pending phrase, card close and result encoding finish before either cancels the tool
         * (D-6: a write never reaches the model as a generic timeout).
         */
        const val CONFIRM_WAIT_MARGIN_MS = 500L
    }
}
