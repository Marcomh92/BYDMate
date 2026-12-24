package com.bydmate.app.assistant.tools

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one tool call under its policy budget and applies the single READ retry (Section 4.6).
 *
 * The framework timeout is enforced with [withTimeoutOrNull], and the attempt's deadline is
 * exposed on [ToolContext.remainingBudgetMs] measured on the injected monotonic [ToolClock] (so
 * elapsed time counts) so a tool can size its own port deadline inside it. A
 * [TimeoutCancellationException] escaping from inside the tool is a tool-internal timeout, not
 * turn cancellation: cancellation propagates only when the caller's coroutine is actually
 * cancelled. A framework timeout, a tool exception or the transient `timeout` status is retried
 * once when the policy allows it and 3 s of budget remain, so a deliberate non-terminal answer
 * such as `contacts_loading` is returned as it is.
 *
 * Every [run] reports each attempt (input [ToolCall], mapped [ToolResult], [ToolAttemptCapture.errorKind]
 * and attempt duration) to an optional/defaulted observer, so a failed attempt or tool error can
 * reach the session transcript; the observer never alters the attempt's result.
 */
internal class ToolAttemptRunner(private val clock: ToolClock) {

    /**
     * Executes [call] of [tool] with [args]; on a transient failure it retries once when
     * [ToolPolicy.retryOnTimeout] is set and at least 3 s of [ToolPolicy.timeoutMs] remain after
     * the first attempt. The policy of this call comes from [Tool.policyFor] with [args].
     * [onAttempt] receives each attempt's [ToolAttemptCapture] and must not block or alter the
     * result; a throwing observer is logged and ignored.
     */
    suspend fun run(
        call: ToolCall,
        tool: Tool,
        args: ValidatedArgs,
        ctx: ToolContext,
        onAttempt: (ToolAttemptCapture) -> Unit = {},
    ): ToolResult {
        val startedAt = clock.nowMs()
        val policy = tool.policyFor(args)
        val first = measuredAttempt(call, FIRST_ATTEMPT, onAttempt) { attempt(tool, args, ctx, policy.timeoutMs) }
        if (!shouldRetry(policy, first)) return first.result
        val elapsedMs = clock.nowMs() - startedAt
        val remainingMs = policy.timeoutMs - elapsedMs
        if (remainingMs < MIN_RETRY_REMAINING_MS) return first.result
        return measuredAttempt(call, RETRY_ATTEMPT, onAttempt) { attempt(tool, args, ctx, remainingMs) }.result
    }

    /** Times one [attempt] and reports its capture; returns the attempt unchanged. */
    private suspend fun measuredAttempt(
        call: ToolCall,
        attemptNumber: Int,
        onAttempt: (ToolAttemptCapture) -> Unit,
        block: suspend () -> Attempt,
    ): Attempt {
        val startedAt = clock.nowMs()
        val outcome = block()
        val durationMs = (clock.nowMs() - startedAt).coerceAtLeast(0L)
        notifyAttempt(onAttempt, ToolAttemptCapture(call, attemptNumber, outcome.result, outcome.errorKind, durationMs))
        return outcome
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException") // boundary: any failure becomes internal_error; cancellation is rethrown
    private suspend fun attempt(tool: Tool, args: ValidatedArgs, ctx: ToolContext, budgetMs: Long): Attempt {
        return try {
            val result = withTimeoutOrNull(budgetMs) {
                ctx.withAttemptBudget(budgetMs, clock::nowMs) { tool.execute(args, ctx) }
            }
            if (result == null) Attempt.TimedOut else Attempt.Completed(result)
        } catch (ignored: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Attempt.TimedOut
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "Tool ${tool.name} threw", error)
            Attempt.Failed(error.javaClass.simpleName)
        }
    }

    private fun shouldRetry(policy: ToolPolicy, attempt: Attempt): Boolean {
        if (!policy.retryOnTimeout) return false
        return when (attempt) {
            Attempt.TimedOut, is Attempt.Failed -> true
            is Attempt.Completed -> !attempt.result.ok && attempt.result.status == TRANSIENT_TIMEOUT
        }
    }

    private fun notifyAttempt(onAttempt: (ToolAttemptCapture) -> Unit, capture: ToolAttemptCapture) {
        runCatching { onAttempt(capture) }
            .onFailure { error -> Log.w(TAG, "attempt observer failed: ${error.javaClass.simpleName}") }
    }

    private sealed class Attempt(val result: ToolResult, val errorKind: String?) {
        class Completed(result: ToolResult) : Attempt(result, null)
        object TimedOut : Attempt(ToolResult.timeout(), TIMEOUT_ERROR_KIND)
        class Failed(kind: String) : Attempt(ToolResult.internalError(), kind)
    }

    private companion object {
        const val MIN_RETRY_REMAINING_MS = 3_000L
        const val FIRST_ATTEMPT = 1
        const val RETRY_ATTEMPT = 2

        /**
         * A failed tool result with this status is the only transient tool-returned failure, so
         * it is retried once; a deliberate non-terminal answer such as `contacts_loading` is not.
         */
        const val TRANSIENT_TIMEOUT = "timeout"
        const val TAG = "ToolAttemptRunner"
    }
}

/**
 * One attempt of a tool call: the input [call], its one-based [attempt] number, the mapped
 * [result] (the tool's result, `timeout` or `internal_error`), the failure [errorKind] (exception
 * simple class name, `timeout` or null for a completed attempt) and its [durationMs].
 */
internal data class ToolAttemptCapture(
    val call: ToolCall,
    val attempt: Int,
    val result: ToolResult,
    val errorKind: String?,
    val durationMs: Long,
)

private const val TIMEOUT_ERROR_KIND = "timeout"
