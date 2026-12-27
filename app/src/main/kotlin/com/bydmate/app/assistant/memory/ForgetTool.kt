package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `forget` (Section 4.7, Section 4.12, Appendix A). */
enum class ForgetStatus {
    FORGOTTEN,
    NEEDS_CONFIRMATION,
    BLOCKED_UNTRUSTED,
    NOT_FOUND,
    NOT_IN_AUTOMATION,
    UNAVAILABLE,
    FAILED,
}

/**
 * `forget`: removes one fact by `id`, or erases all memory with `all:true` (Section 4.12,
 * Appendix A).
 *
 * The `MemoryWriteGuard` runs before any write (`blocked_untrusted`, automation deny); erasing
 * everything additionally passes the `SensitiveActionGate` (FORGET_ALL), so a first call stages
 * a confirmation card and returns `needs_confirmation` until the driver confirms. A successful
 * `forgotten` result is terminal for the final-when-ok rule; `needs_confirmation` and
 * `blocked_untrusted` keep the turn going so the model can ask or explain.
 */
class ForgetTool @Inject constructor(
    private val memory: MemoryPort,
) : Tool {
    override val name: String = "forget"

    override val description: String =
        "Remove a fact or name from driver memory by id, when the driver asks or it is wrong or outdated. " +
            "To erase all driver memory, call forget with all:true — call it without a spoken sentence, " +
            "then ask. It returns needs_confirmation and the app shows a confirmation card: ask the " +
            "driver and wait; after a yes, call forget with all:true again."

    override val schema: ToolSchema = ToolSchema {
        string("id")
        boolean("all")
        exactlyOneOf("id", "all:true")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        timeoutMs = 10_000L,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        when (scope.memoryGuard.check(ctx.origin.toActionOrigin())) {
            MemoryWriteDecision.BLOCKED_UNTRUSTED ->
                return ToolResult.fail(ForgetStatus.BLOCKED_UNTRUSTED, hint = BLOCKED_UNTRUSTED_HINT)
            MemoryWriteDecision.DENIED_AUTOMATION ->
                return ToolResult.fail(ForgetStatus.NOT_IN_AUTOMATION, hint = NOT_IN_AUTOMATION_HINT)
            MemoryWriteDecision.ALLOWED -> Unit
        }
        if (args.boolean("all") == true) return forgetAll(scope, ctx)
        val id = args.string("id")?.trim().orEmpty()
        if (id.isEmpty()) return ToolResult.invalidArgs("Parameter \"id\" must not be blank.")
        return when (val outcome = memory.forgetFact(id)) {
            ForgetOutcome.Forgotten -> ToolResult.ok(ForgetStatus.FORGOTTEN, "id" to id)
            ForgetOutcome.NotFound -> ToolResult.fail(ForgetStatus.NOT_FOUND, hint = FACT_NOT_FOUND_HINT)
            is ForgetOutcome.Failure -> failure(outcome.reason)
        }
    }

    private suspend fun forgetAll(scope: CapabilityScope, ctx: ToolContext): ToolResult {
        val gateCtx = GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = false,
            tappedCard = scope.tappedCard,
        )
        return when (val decision = scope.gate.check(SensitiveActionKind.FORGET_ALL, ActionTarget.ForgetAll, gateCtx)) {
            is GateDecision.Denied -> when (decision.reason) {
                GateDenyReason.NOT_IN_AUTOMATION ->
                    ToolResult.fail(ForgetStatus.NOT_IN_AUTOMATION, hint = NOT_IN_AUTOMATION_HINT)
                GateDenyReason.CONFIRMATION_VISIBLE -> ToolResult.fail(
                    ForgetStatus.FAILED,
                    hint = "Another confirmation is already open. Ask the driver to answer it first; memory was not erased.",
                )
                else -> ToolResult.fail(ForgetStatus.FAILED)
            }
            is GateDecision.ConfirmationRequired ->
                ToolResult.ok(
                    ForgetStatus.NEEDS_CONFIRMATION,
                    hint = if (ctx.cardsEnabled) FORGET_ALL_HINT else FORGET_ALL_VOICE_HINT,
                )
            GateDecision.Allowed -> when (val outcome = memory.forgetAll()) {
                ForgetOutcome.Forgotten, ForgetOutcome.NotFound -> ToolResult.ok(ForgetStatus.FORGOTTEN)
                is ForgetOutcome.Failure -> failure(outcome.reason)
            }
        }
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(ForgetStatus.NOT_FOUND, hint = FACT_NOT_FOUND_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(ForgetStatus.UNAVAILABLE)
        else -> ToolResult.fail(ForgetStatus.FAILED)
    }

    private companion object {
        const val BLOCKED_UNTRUSTED_HINT =
            "Nothing was saved: memory can't be changed in this turn or the next after web results."
        const val NOT_IN_AUTOMATION_HINT = "Memory tools are not available in automation turns."
        const val FACT_NOT_FOUND_HINT = "No fact has this id. Use an id from the memory block."
        /** Erase-all confirmation hint: cards on name the card tap; cards off only the voice answer. */
        const val FORGET_ALL_HINT = "Ask the driver to confirm erasing all memory; a yes or a tap confirms."
        const val FORGET_ALL_VOICE_HINT = "Ask the driver to confirm erasing all memory; a yes confirms."
    }
}
