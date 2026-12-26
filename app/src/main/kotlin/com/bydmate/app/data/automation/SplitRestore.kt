package com.bydmate.app.data.automation

import com.bydmate.app.R
import com.bydmate.app.split.SplitPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bound on the best-effort split start when [NavigateSplitFlow.Config.deadlineMs] is spent. */
private const val RESTORE_KICK_MS = 1L

/**
 * Puts the split pair back for a [NavigateSplitFlow] run.
 *
 * With a [restorer] the restore, its settle delay included, is a [SplitRestorer.Duty]: an
 * abandoned run does not wait for it, one still running at the bound counts as under way, not
 * as failed, and one the restorer dropped counts as done. Without one an await that runs out is
 * reported as a failed restore, while a split start that runs in its own scope may still pop the
 * pair back up late.
 */
internal class SplitRestore(
    private val env: NavigateSplitFlow.Env,
    private val cfg: NavigateSplitFlow.Config,
    private val restorer: SplitRestorer?,
) {

    /** The pair this run has to put back; set by [claim]. */
    var pair: SplitPair? = null
        private set

    private var duty: SplitRestorer.Duty? = null
    private var isSent = false

    /**
     * Takes on the pair to restore, one an earlier run still owes included; false when an
     * earlier split start is still under way at the bound.
     */
    suspend fun claim(): Boolean {
        if (restorer == null) {
            pair = env.activeSplitPair()
            return true
        }
        val waitMs = (remainingMs() ?: cfg.restoreAwaitMs).coerceAtMost(cfg.restoreAwaitMs)
        val claim = if (restorer.isRestoring) {
            env.timed("restore_wait") { restorer.claim(env::activeSplitPair, waitMs) }
        } else {
            restorer.claim(env::activeSplitPair, waitMs)
        }
        if (claim !is SplitRestorer.Claim.Free) return false
        duty = claim.duty
        pair = claim.duty?.pair
        return true
    }

    /** Call once split screen has been left. */
    fun onSplitLeft() {
        duty?.onSplitLeft()
    }

    /** Call once the launch was accepted. */
    fun onSent() {
        isSent = true
        duty?.onSent()
    }

    /**
     * Puts the pair back [settleMs] from now and returns the reason it did not come back, or
     * null when it did or, with a [restorer], is still under way at the bound.
     *
     * The await lasts at most [NavigateSplitFlow.Config.restoreAwaitMs] and the time left before
     * [NavigateSplitFlow.Config.deadlineMs]. When that budget is already spent the restore is
     * still started and awaited for a [RESTORE_KICK_MS] kick, so a restore that answers within
     * its bound (including synchronously inside the kick) reports its own result. A parent
     * cancellation propagates instead of being reported as a timeout.
     */
    suspend fun await(pair: SplitPair, settleMs: Long = 0L): String? {
        val running = duty?.let { start(it, pair, settleMs) }
        if (running == null) settleWithinDeadline(settleMs)
        val remainingMs = remainingMs() ?: cfg.restoreAwaitMs
        val waitMs = remainingMs.coerceAtMost(cfg.restoreAwaitMs).coerceAtLeast(RESTORE_KICK_MS)
        val outcome = withTimeoutOrNull(waitMs) {
            Outcome(if (running != null) running.await() else restoreNow(pair))
        }
        if (outcome != null) return outcome.failure
        if (running != null) {
            env.log("navigate split: restore=pending after ${waitMs}ms")
            return null
        }
        env.log("navigate split: restore=timeout after ${waitMs}ms")
        return env.text(R.string.dispatch_navigate_split_restore_timeout, waitMs)
    }

    /** Puts the pair back after a cancelled or failed run, without waiting when there is a [restorer]. */
    suspend fun abandon(pair: SplitPair) {
        val owed = duty
        if (owed == null) {
            withContext(NonCancellable) { await(pair) }
            return
        }
        // A route already sent still has to settle, or the returning split loses it.
        start(owed, pair, if (isSent) cfg.restoreDelayMs else 0L)
    }

    @Suppress("TooGenericExceptionCaught") // nobody may be awaiting: a failing restore is its own result
    private suspend fun start(duty: SplitRestorer.Duty, pair: SplitPair, settleMs: Long): Deferred<String?> =
        duty.restore(
            settle = { if (settleMs > 0L) env.wait(settleMs) },
            start = {
                try {
                    restoreNow(pair)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    env.log("navigate split: restore threw ${error.javaClass.simpleName}")
                    error.javaClass.simpleName
                }
            },
            log = env::log,
        )

    private suspend fun restoreNow(pair: SplitPair): String? {
        val failure = env.timed("split_restore") { env.restoreSplit(pair) }
        env.log("navigate split: restore=${failure?.let { "fail $it" } ?: "ok"}")
        return failure
    }

    private suspend fun settleWithinDeadline(settleMs: Long) {
        val allowedMs = minOf(settleMs, remainingMs() ?: settleMs)
        if (allowedMs > 0L) env.wait(allowedMs)
    }

    /** Time left before the run's deadline, never negative; null without a deadline. */
    private fun remainingMs(): Long? = cfg.deadlineMs?.let { (it - env.nowMs()).coerceAtLeast(0L) }

    /** Distinguishes a [withTimeoutOrNull] timeout (null) from an awaited restore's null failure. */
    private data class Outcome(val failure: String?)
}

/** Runs [block] and logs how long it took, also when it is cancelled. */
internal suspend fun <T> NavigateSplitFlow.Env.timed(step: String, block: suspend () -> T): T {
    val startedAtMs = nowMs()
    try {
        return block()
    } finally {
        log("navigate step: $step=${nowMs() - startedAtMs}ms")
    }
}
