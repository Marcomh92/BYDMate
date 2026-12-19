package com.bydmate.app.assistant.tools

import android.util.Log
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Executes the tool calls of one model response (Section 4.3, 4.6).
 *
 * For each call: loop guard, schema validation, static policy, [ToolCallCheck] hooks, then the
 * tool under its timeout budget (a READ tool retries once on a transient failure while at least
 * 3 s of its budget remain). An all-[ToolConcurrency.READ_ONLY] batch runs in parallel; any other
 * batch runs in call order and stops after the first failed call or after a successful result with
 * [ToolResult.endsTurn] (a started call ends the turn, Section 4.3), returning `skipped` for the
 * rest. A parallel batch has no remaining call to skip: every call is already in flight when the
 * first result arrives, so an `endsTurn` result there only ends the turn after the batch reports.
 * An unexpected exception while validating, checking or running a call becomes `internal_error`
 * logged with [Log]; cancellation is rethrown. A batch that contains an offered
 * [ToolPolicy.untrustedOutput] call marks the turn tainted on [ctx] before dispatch (so an
 * earlier memory write in an ordered batch is refused); later calls in an ordered batch
 * therefore observe the taint, and a parallel batch starts with [ctx] already tainted before
 * its calls run. An untrusted tool also marks [ctx] when it returns (idempotent), and any taint
 * observer runs on the first transition. An unknown or unoffered call does not pre-taint, while
 * an offered untrusted call that later fails validation or is skipped still taints the turn
 * (conservative).
 *
 * [ToolContext] is per turn: it owns the loop guard (the third identical call in a turn returns
 * `repeated_call`; two strikes set [ToolContext.isLoopLimitReached]) and the taint mark.
 */
class ToolExecutor(
    private val registry: ToolRegistry,
    private val checks: List<ToolCallCheck> = emptyList(),
    private val clock: ToolClock = ToolClock.System,
) {
    private val attempts = ToolAttemptRunner(clock)

    /**
     * Executes [calls] and returns one outcome per call in input order. [onOutcome] is invoked in
     * call order as outcomes become final: in ordered batches each call reports as it finishes;
     * a parallel batch reports after all its read-only calls complete, or on cancellation the
     * calls that finished before it, in input order (AV-07).
     */
    suspend fun execute(
        calls: List<ToolCall>,
        ctx: ToolContext,
        onOutcome: (ToolCallOutcome) -> Unit = {},
    ): List<ToolCallOutcome> {
        if (calls.isEmpty()) return emptyList()
        val offer = registry.offer(ctx.selection)
        val preTaint = calls.any { call ->
            val tool = registry.find(call.name)
            tool != null && offer.offers(tool.name) && tool.policy.untrustedOutput
        }
        // Pre-taint so a memory write ordered before an untrusted tool in the same batch is
        // refused too (AV-09); the observer marks the live turn's guard before execution.
        if (preTaint) ctx.markTainted()
        return if (isParallel(calls, offer)) {
            runParallel(calls, ctx, offer, onOutcome)
        } else {
            runInOrder(calls, ctx, offer, onOutcome)
        }
    }

    private fun isParallel(calls: List<ToolCall>, offer: ToolOffer): Boolean = calls.all { call ->
        val tool = registry.find(call.name)
        tool != null && offer.offers(tool.name) && tool.policy.concurrency == ToolConcurrency.READ_ONLY
    }

    private suspend fun runParallel(
        calls: List<ToolCall>,
        ctx: ToolContext,
        offer: ToolOffer,
        onOutcome: (ToolCallOutcome) -> Unit,
    ): List<ToolCallOutcome> {
        // Register every call with the loop guard in input order before dispatching, so the
        // third identical call is rejected deterministically.
        val planned = calls.map { call -> call to ctx.recordCall(call.loopKey()) }
        val finished = AtomicReferenceArray<ToolCallOutcome?>(planned.size)
        val outcomes = try {
            runPlanned(planned, finished, ctx, offer)
        } catch (cancelled: CancellationException) {
            // AV-07: calls that finished before the cancellation keep their outcomes.
            for (index in 0 until finished.length()) {
                val outcome = finished.get(index)
                if (outcome != null) onOutcome(outcome)
            }
            throw cancelled
        }
        outcomes.forEach(onOutcome)
        return outcomes
    }

    private suspend fun runPlanned(
        planned: List<Pair<ToolCall, Boolean>>,
        finished: AtomicReferenceArray<ToolCallOutcome?>,
        ctx: ToolContext,
        offer: ToolOffer,
    ): List<ToolCallOutcome> = coroutineScope {
        planned.mapIndexed { index, (call, allowed) ->
            async {
                val outcome = if (allowed) executeOne(call, ctx, offer) else ToolCallOutcome(call, ToolResult.repeatedCall())
                finished.set(index, outcome)
                outcome
            }
        }.awaitAll()
    }

    private suspend fun runInOrder(
        calls: List<ToolCall>,
        ctx: ToolContext,
        offer: ToolOffer,
        onOutcome: (ToolCallOutcome) -> Unit,
    ): List<ToolCallOutcome> {
        val outcomes = ArrayList<ToolCallOutcome>(calls.size)
        var stopped = false
        for (call in calls) {
            val outcome = when {
                stopped -> ToolCallOutcome(call, ToolResult.skipped())
                !ctx.recordCall(call.loopKey()) -> ToolCallOutcome(call, ToolResult.repeatedCall())
                else -> executeOne(call, ctx, offer)
            }
            if (!outcome.ok || outcome.result.endsTurn) stopped = true
            outcomes += outcome
            onOutcome(outcome)
        }
        return outcomes
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException") // call boundary: any failure becomes internal_error; cancellation is rethrown
    private suspend fun executeOne(call: ToolCall, ctx: ToolContext, offer: ToolOffer): ToolCallOutcome {
        val startedAt = clock.nowMs()
        return try {
            executeCall(call, ctx, offer, startedAt)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "Tool ${call.name} failed", error)
            outcome(call, ToolResult.internalError(), startedAt)
        }
    }

    private suspend fun executeCall(
        call: ToolCall,
        ctx: ToolContext,
        offer: ToolOffer,
        startedAt: Long,
    ): ToolCallOutcome {
        val tool = registry.find(call.name)
            ?: return outcome(call, ToolResult.unknownTool(call.name), startedAt)
        val args = when (val validation = ToolValidator.validate(tool.schema, call.argumentsJson)) {
            is ValidationResult.Invalid -> return outcome(call, ToolResult.invalidArgs(validation.hint), startedAt)
            is ValidationResult.Valid -> validation.args
        }
        policyFailure(tool, ctx, offer)?.let { return outcome(call, it, startedAt) }
        runChecks(tool, args, ctx)?.let { return outcome(call, it, startedAt) }
        val result = attempts.run(tool, args, ctx)
        if (tool.policy.untrustedOutput) ctx.markTainted()
        return outcome(call, result, startedAt)
    }

    private fun policyFailure(tool: Tool, ctx: ToolContext, offer: ToolOffer): ToolResult? {
        if (offer.offers(tool.name)) return null
        val hint = when {
            ctx.isAutomation && tool.policy.automation != ToolAutomation.ALLOWED ->
                "The tool \"${tool.name}\" is not available in automation turns."
            tool.policy.risk == ToolRisk.UI && !ctx.cardsEnabled ->
                "The tool \"${tool.name}\" is not available because cards are off."
            else -> "The tool \"${tool.name}\" is not available right now."
        }
        return ToolResult.notAllowed(hint)
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException") // gate/guard boundary: any failure becomes internal_error; cancellation is rethrown
    private suspend fun runChecks(tool: Tool, args: ValidatedArgs, ctx: ToolContext): ToolResult? {
        for (check in checks) {
            val result = try {
                check.check(tool, args, ctx)
            } catch (expired: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Check for tool ${tool.name} timed out", expired)
                return ToolResult.timeout()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "Check for tool ${tool.name} threw", error)
                return ToolResult.internalError()
            }
            if (result != null) return result
        }
        return null
    }

    private fun outcome(call: ToolCall, result: ToolResult, startedAt: Long): ToolCallOutcome =
        ToolCallOutcome(call, result, durationMs = clock.nowMs() - startedAt)

    private companion object {
        const val TAG = "ToolExecutor"
    }
}
