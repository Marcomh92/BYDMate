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
 * The framework timeout is enforced with [withTimeoutOrNull]. A [TimeoutCancellationException]
 * escaping from inside the tool is a tool-internal timeout, not turn cancellation: cancellation
 * propagates only when the caller's coroutine is actually cancelled.
 */
internal class ToolAttemptRunner(private val clock: ToolClock) {

    /**
     * Executes [tool] with [args]; on a transient failure it retries once when [ToolPolicy.retryOnTimeout]
     * is set and at least 3 s of [ToolPolicy.timeoutMs] remain after the first attempt.
     */
    suspend fun run(tool: Tool, args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val startedAt = clock.nowMs()
        val first = attempt(tool, args, ctx, tool.policy.timeoutMs)
        if (!shouldRetry(tool, first)) return toResult(first)
        val elapsedMs = clock.nowMs() - startedAt
        val remainingMs = tool.policy.timeoutMs - elapsedMs
        if (remainingMs < MIN_RETRY_REMAINING_MS) return toResult(first)
        return toResult(attempt(tool, args, ctx, remainingMs))
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException") // boundary: any failure becomes internal_error; cancellation is rethrown
    private suspend fun attempt(tool: Tool, args: ValidatedArgs, ctx: ToolContext, budgetMs: Long): Attempt {
        return try {
            val result = withTimeoutOrNull(budgetMs) { tool.execute(args, ctx) }
            if (result == null) Attempt.TimedOut else Attempt.Completed(result)
        } catch (ignored: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Attempt.TimedOut
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "Tool ${tool.name} threw", error)
            Attempt.Failed
        }
    }

    private fun toResult(attempt: Attempt): ToolResult = when (attempt) {
        is Attempt.Completed -> attempt.result
        Attempt.TimedOut -> ToolResult.timeout()
        Attempt.Failed -> ToolResult.internalError()
    }

    private fun shouldRetry(tool: Tool, attempt: Attempt): Boolean {
        if (!tool.policy.retryOnTimeout) return false
        return when (attempt) {
            Attempt.TimedOut, Attempt.Failed -> true
            is Attempt.Completed -> !attempt.result.ok && attempt.result.status == TRANSIENT_TIMEOUT
        }
    }

    private sealed class Attempt {
        data class Completed(val result: ToolResult) : Attempt()
        object TimedOut : Attempt()
        object Failed : Attempt()
    }

    private companion object {
        const val MIN_RETRY_REMAINING_MS = 3_000L

        /** A tool-returned failure with this status is transient and may be retried once. */
        const val TRANSIENT_TIMEOUT = "timeout"
        const val TAG = "ToolAttemptRunner"
    }
}
