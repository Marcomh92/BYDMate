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
 * earlier memory write in an ordered batch is refused); this pre-taint and the parallel-batch
 * decision read the tool's static [Tool.policy]. After validation every read uses
 * [Tool.policyFor]: the automation and UI denials, the per-call timeout and retry, and the
 * post-run taint. Later calls in an ordered batch therefore observe the taint, and a parallel
 * batch starts with [ctx] already tainted before its calls run. A call whose policy has
 * [ToolPolicy.untrustedOutput] or whose [ToolResult.untrusted] is set also marks [ctx] when it
 * returns (idempotent), and any taint observer runs on the first transition. An unknown or
 * unoffered call does not pre-taint, while an offered untrusted call that later fails validation
 * or is skipped still taints the turn (conservative).
 *
 * [ToolContext] is per turn: it owns the loop guard (the third identical call in a turn returns
 * `repeated_call`; two strikes set [ToolContext.isLoopLimitReached]) and the taint mark.
 *
 * Tool failures and errors are reported to an optional failure callback (`(call, result, durationMs)`):
 * [execute] takes an optional per-batch `onFailure` (for example the session transcript recorder
 * bound to the turn's session id) that falls back to the defaulted [onToolFailure] constructor
 * callback. It is invoked for every failed result the executor produces, including failures
 * captured by [ToolAttemptRunner] per attempt, except deliberate non-error answers such as
 * `contacts_loading`; a throwing callback never changes the executor's results. Callbacks may
 * run on several coroutines for a parallel batch and must be thread-safe, non-blocking and must
 * not call back into the executor.
 */
class ToolExecutor(
    private val registry: ToolRegistry,
    private val checks: List<ToolCallCheck> = emptyList(),
    private val clock: ToolClock = ToolClock.System,
    private val onToolFailure: (ToolCall, ToolResult, Long) -> Unit = { _, _, _ -> },
) {
    private val attempts = ToolAttemptRunner(clock)

    /**
     * Executes [calls] and returns one outcome per call in input order. [onOutcome] is invoked in
     * call order as outcomes become final: in ordered batches each call reports as it finishes;
     * a parallel batch reports after all its read-only calls complete, or on cancellation the
     * calls that finished before it, in input order (AV-07). [onOutcome] stays the last parameter
     * so existing trailing-lambda callers keep binding to it. [onFailure] receives every failed
     * tool result (or the executor's defaulted failure callback when null) except deliberate
     * non-error answers such as `contacts_loading`; successful results are never reported to it.
     */
    suspend fun execute(
        calls: List<ToolCall>,
        ctx: ToolContext,
        onFailure: ((ToolCall, ToolResult, Long) -> Unit)? = null,
        onOutcome: (ToolCallOutcome) -> Unit = {},
    ): List<ToolCallOutcome> {
        if (calls.isEmpty()) return emptyList()
        val report: ToolFailureReporter = onFailure ?: onToolFailure
        val offer = registry.offer(ctx.selection)
        val preTaint = calls.any { call ->
            val tool = registry.find(call.name)
            tool != null && offer.offers(tool.name) && tool.policy.untrustedOutput
        }
        // Pre-taint so a memory write ordered before an untrusted tool in the same batch is
        // refused too (AV-09); the observer marks the live turn's guard before execution.
        if (preTaint) ctx.markTainted()
        return if (isParallel(calls, offer)) {
            runParallel(calls, ctx, offer, onOutcome, report)
        } else {
            runInOrder(calls, ctx, offer, onOutcome, report)
        }
    }

    private fun isParallel(calls: List<ToolCall>, offer: ToolOffer): Boolean = calls.all { call ->
        val tool = registry.find(call.name)
        // Before validation, so the static policy's most restrictive concurrency decides.
        tool != null && offer.offers(tool.name) && tool.policy.concurrency == ToolConcurrency.READ_ONLY
    }

    private suspend fun runParallel(
        calls: List<ToolCall>,
        ctx: ToolContext,
        offer: ToolOffer,
        onOutcome: (ToolCallOutcome) -> Unit,
        report: ToolFailureReporter,
    ): List<ToolCallOutcome> {
        // Register every call with the loop guard in input order before dispatching, so the
        // third identical call is rejected deterministically.
        val planned = calls.map { call -> call to ctx.recordCall(call.loopKey()) }
        val finished = AtomicReferenceArray<ToolCallOutcome?>(planned.size)
        val outcomes = try {
            runPlanned(planned, finished, ctx, offer, report)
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
        report: ToolFailureReporter,
    ): List<ToolCallOutcome> = coroutineScope {
        planned.mapIndexed { index, (call, allowed) ->
            async {
                val outcome = if (allowed) {
                    executeOne(call, ctx, offer, report)
                } else {
                    ToolCallOutcome(call, ToolResult.repeatedCall()).also { reportFailedOutcome(report, it) }
                }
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
        report: ToolFailureReporter,
    ): List<ToolCallOutcome> {
        val outcomes = ArrayList<ToolCallOutcome>(calls.size)
        var stopped = false
        for (call in calls) {
            val outcome = when {
                stopped -> ToolCallOutcome(call, ToolResult.skipped()).also { reportFailedOutcome(report, it) }
                !ctx.recordCall(call.loopKey()) ->
                    ToolCallOutcome(call, ToolResult.repeatedCall()).also { reportFailedOutcome(report, it) }
                else -> executeOne(call, ctx, offer, report)
            }
            if (!outcome.ok || outcome.result.endsTurn) stopped = true
            outcomes += outcome
            onOutcome(outcome)
        }
        return outcomes
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException") // call boundary: any failure becomes internal_error; cancellation is rethrown
    private suspend fun executeOne(
        call: ToolCall,
        ctx: ToolContext,
        offer: ToolOffer,
        report: ToolFailureReporter,
    ): ToolCallOutcome {
        val startedAt = clock.nowMs()
        return try {
            executeCall(call, ctx, offer, startedAt, report)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "Tool ${call.name} failed", error)
            outcome(call, ToolResult.internalError(), startedAt, report)
        }
    }

    private suspend fun executeCall(
        call: ToolCall,
        ctx: ToolContext,
        offer: ToolOffer,
        startedAt: Long,
        report: ToolFailureReporter,
    ): ToolCallOutcome {
        val tool = registry.find(call.name)
            ?: return outcome(call, ToolResult.unknownTool(call.name), startedAt, report)
        val args = when (val validation = ToolValidator.validate(tool.schema, call.argumentsJson)) {
            is ValidationResult.Invalid -> return outcome(call, ToolResult.invalidArgs(validation.hint), startedAt, report)
            is ValidationResult.Valid -> validation.args
        }
        val policy = tool.policyFor(args)
        policyFailure(tool, policy, ctx, offer)?.let { return outcome(call, it, startedAt, report) }
        runChecks(tool, args, ctx)?.let { return outcome(call, it, startedAt, report) }
        val result = attempts.run(call, tool, args, ctx) { attempt ->
            reportAttemptFailure(report, attempt)
        }
        if (policy.untrustedOutput || result.untrusted) ctx.markTainted()
        // Each failed attempt was reported by the capture above; avoid reporting the final result twice.
        return outcome(call, result, startedAt, report = null)
    }

    private fun policyFailure(tool: Tool, policy: ToolPolicy, ctx: ToolContext, offer: ToolOffer): ToolResult? {
        val automationDenied = ctx.isAutomation && policy.automation != ToolAutomation.ALLOWED
        val cardsDenied = policy.risk == ToolRisk.UI && !ctx.cardsEnabled
        // A tool offered by its static policy can still be denied for this action's policy.
        if (offer.offers(tool.name) && !automationDenied && !cardsDenied) return null
        val hint = when {
            automationDenied -> "The tool \"${tool.name}\" is not available in automation turns."
            cardsDenied -> "The tool \"${tool.name}\" is not available because cards are off."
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

    private fun outcome(
        call: ToolCall,
        result: ToolResult,
        startedAt: Long,
        report: ToolFailureReporter?,
    ): ToolCallOutcome {
        val outcome = ToolCallOutcome(call, result, durationMs = clock.nowMs() - startedAt)
        if (!outcome.ok && report != null) {
            reportToolFailure(report, call, result, outcome.durationMs)
        }
        return outcome
    }
}

private const val TAG = "ToolExecutor"

/** Failure callback of [ToolExecutor.execute]: failed call, its result and its duration. */
private typealias ToolFailureReporter = (ToolCall, ToolResult, Long) -> Unit

// D1.4: the phonebook still loading is returned as a deliberate non-terminal answer, not an error.
private const val STATUS_CONTACTS_LOADING = "contacts_loading"

private fun reportAttemptFailure(report: ToolFailureReporter, capture: ToolAttemptCapture) {
    reportToolFailure(report, capture.call, capture.result, capture.durationMs)
}

private fun reportToolFailure(report: ToolFailureReporter, call: ToolCall, result: ToolResult, durationMs: Long) {
    if (result.ok || result.status == STATUS_CONTACTS_LOADING) return
    runCatching { report(call, result, durationMs) }
        .onFailure { error -> Log.w(TAG, "failure callback failed: ${error.javaClass.simpleName}") }
}

private fun reportFailedOutcome(report: ToolFailureReporter, outcome: ToolCallOutcome) {
    reportToolFailure(report, outcome.call, outcome.result, outcome.durationMs)
}
