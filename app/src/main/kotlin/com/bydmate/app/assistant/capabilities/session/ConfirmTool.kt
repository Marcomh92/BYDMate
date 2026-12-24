package com.bydmate.app.assistant.capabilities.session

import android.util.Log
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.safety.ConfirmDecision
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.ProposalOutcome
import com.bydmate.app.assistant.safety.ProposalRefusal
import com.bydmate.app.assistant.safety.ProposalRegistry
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/** Wire statuses of `confirm` (AV-17, Appendix A, Section 4.10 item 2). */
enum class ConfirmStatus {
    /** The proposal ran and completed; the turn ends and the app speaks. */
    DONE,

    /** The proposal had already completed (a repeated `confirm` or a replayed write). */
    ALREADY_DONE,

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

    /** The write failed or no handler is installed for its kind. */
    FAILED,
}

/**
 * `confirm`: carries out the v3 write proposal (`x<n>`) the driver just said yes to (AV-17,
 * Section 4.10 item 2, Appendix A).
 *
 * The tool runs the proposal through the [ProposalHandler] of its kind after
 * [ProposalRegistry.beginConfirm] accepted it and moved it to `CONFIRMED` atomically: only a
 * VOICE or TYPED turn, untainted, on the latest unresolved proposal presented in the immediately
 * preceding turn inside the listening window, not cancelled or expired. A completed write returns
 * `done` with `endsTurn = true` (the turn ends and the handler speaks the confirmation); a
 * replayed write returns `already_done`; a timeout returns `outcome_unknown` with the hint to
 * check the phone. The other statuses are the failures `not_presented`, `superseded`, `tainted`,
 * `expired`, `cancelled` and `failed`.
 *
 * The tool is SENSITIVE and EXCLUSIVE with an 8-second budget, denied in automation turns and
 * never offered to SYSTEM turns; it is offered only when a write capability is available.
 */
class ConfirmTool @Inject constructor(
    private val handlers: ProposalHandlers,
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
        val decision = registry.beginConfirm(
            ref = ref,
            origin = ctx.origin.toActionOrigin(),
            currentTurnId = scope.turnId,
            tainted = ctx.isTainted,
        )
        return when (decision) {
            is ConfirmDecision.AlreadyDone -> ToolResult.ok(ConfirmStatus.ALREADY_DONE, PROPOSAL_KEY to ref)
            is ConfirmDecision.Refused -> refused(decision.reason, ref)
            is ConfirmDecision.Ready -> run(decision.proposal, registry, ref)
        }
    }

    @Suppress("TooGenericExceptionCaught") // a handler failure becomes a failed write, never a crash
    private suspend fun run(proposal: Proposal, registry: ProposalRegistry, ref: String): ToolResult {
        val handler = handlers.handlerFor(proposal.action)
        if (handler == null) {
            // No handler is installed for this kind: the proposal can never run, so close it.
            registry.abandon(proposal.id)
            return ToolResult.fail(ConfirmStatus.FAILED, PROPOSAL_KEY to ref, hint = FAILED_HINT)
        }
        val execution = try {
            handler.execute(proposal)
        } catch (cancelled: CancellationException) {
            // Cancelled mid-write: the write may have reached the phone; retry with the same op_key.
            registry.settle(proposal.id, ProposalOutcome.OUTCOME_UNKNOWN)
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "proposal handler failed for ${proposal.action.wire}", error)
            ProposalExecutionResult.failed()
        } catch (error: Throwable) {
            // A Throwable mid-write may have reached the phone: settle as unknown so the in-flight
            // marker is released and a retry reuses the op_key.
            registry.settle(proposal.id, ProposalOutcome.OUTCOME_UNKNOWN)
            throw error
        }
        registry.settle(proposal.id, execution.outcome)
        return when (execution.outcome) {
            ProposalOutcome.DONE ->
                ToolResult.ok(ConfirmStatus.DONE, PROPOSAL_KEY to ref, hint = execution.hint, endsTurn = true)
            ProposalOutcome.ALREADY_DONE -> ToolResult.ok(ConfirmStatus.ALREADY_DONE, PROPOSAL_KEY to ref)
            ProposalOutcome.OUTCOME_UNKNOWN -> ToolResult.fail(
                ConfirmStatus.OUTCOME_UNKNOWN,
                PROPOSAL_KEY to ref,
                hint = execution.hint ?: OUTCOME_UNKNOWN_HINT,
            )
            ProposalOutcome.FAILED -> ToolResult.fail(
                ConfirmStatus.FAILED,
                PROPOSAL_KEY to ref,
                hint = execution.hint ?: FAILED_HINT,
            )
        }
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
    }

    private companion object {
        const val TAG = "ConfirmTool"
        const val PROPOSAL_KEY = "proposal"
        const val NOT_PRESENTED_HINT =
            "That proposal is not open from the turn just before this one. Ask the driver again and make a " +
                "new proposal if they still want it."
        const val SUPERSEDED_HINT = "A newer proposal replaced that one. Confirm only the latest proposal."
        const val TAINTED_HINT = "Not confirmed: this turn contains untrusted text. Ask the driver again."
        const val EXPIRED_HINT = "That proposal has expired. Ask the driver again."
        const val CANCELLED_HINT = "That proposal was cancelled. Ask the driver again."
        const val FAILED_HINT = "The proposal could not be carried out. Nothing was changed; tell the driver."
        const val OUTCOME_UNKNOWN_HINT =
            "The phone didn't answer in time; it may have been sent. Tell the driver to check the phone; don't send again."
    }
}
