package com.bydmate.app.data.automation

import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.split.SplitPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bound on the best-effort split start when [NavigateSplitFlow.Config.deadlineMs] is spent. */
private const val RESTORE_KICK_MS = 1L

/**
 * One `navigate` dispatch, split-aware and able to press «Поехали» for the driver.
 *
 * Two facts from the car (2026-09-16) shape this:
 *  - the firmware answers ANY activity launch into a task that stands in the split root with
 *    startFullWindow, and the Navigator is recreated twice and loses the route. No intent flag
 *    avoids it. A route built BEFORE the split is switched on, on the other hand, survives.
 *    So the split is ended first, the route is built fullscreen, and the pair is put back.
 *  - «Поехали» is a plain text node in the Navigator's a11y tree, so the route-preview screen
 *    is both the readback that the route was built and the button to start guidance.
 *
 * Everything the flow touches is behind [Env]; the flow itself is pure control logic. When
 * [Config.deadlineMs] is set, every wait is clamped to the remaining flow budget; when a split
 * pair has to be restored, [Config.restoreReserveMs] is kept free before the deadline so the
 * restore delay and [restore] still run before it, and the restore await itself is bounded by
 * the time left before the deadline. A restore whose budget is already spent still starts
 * with a short bounded kick; a timeout is reported as a failed restore while the split start
 * underneath keeps running in its own scope and may pop the pair back up late.
 */
internal class NavigateSplitFlow(
    private val env: Env,
    private val cfg: Config = Config(),
) {

    /**
     * Wall clock [Env] reads to clamp waits to [Config.deadlineMs]. Kept apart from [Env] so
     * the interface stays within the project's per-interface function limit; callers and tests
     * still implement or override [nowMs] on an [Env].
     */
    interface EnvClock {
        /** Wall clock (epoch ms) used to clamp waits to [Config.deadlineMs]; tests override it. */
        fun nowMs(): Long = System.currentTimeMillis()
    }

    interface Env : EnvClock {
        /** The pair of the split session standing right now, or null when there is none. */
        fun activeSplitPair(): SplitPair?
        suspend fun exitSplit(): Boolean
        /**
         * Restarts the split; null = restored, otherwise the reason it did not come back.
         * The flow stops awaiting it when its deadline bound runs out, so the start should
         * keep running in its own scope and still restore the pair late.
         */
        suspend fun restoreSplit(pair: SplitPair): String?
        suspend fun sendIntent(): DispatchResult
        /** The accessibility service is bound — without it nothing can be read or pressed. */
        fun a11yConnected(): Boolean
        fun goButtonVisible(): Boolean
        fun clickGo(): Boolean
        suspend fun wait(ms: Long)
        fun log(line: String)
        /** A reason the driver reads, in the app language. */
        fun text(@StringRes id: Int, vararg args: Any): String
    }

    data class Config(
        val buttonTimeoutMs: Long = 20_000L,
        val pollMs: Long = 500L,
        val clickGoneTimeoutMs: Long = 5_000L,
        /** How long a preview that was already on screen gets to give way to the new route. */
        val staleGoneTimeoutMs: Long = 5_000L,
        /** Settle time after exiting split so DiLink finishes relaunching the wide app fullscreen. */
        val postExitSettleMs: Long = 750L,
        /** Delay before one retry if the first intent fails right after split exit. */
        val postExitRetryDelayMs: Long = 600L,
        /** Settle time between the route screen and restarting the split. */
        val restoreDelayMs: Long = 1_000L,
        /**
         * Wall-clock deadline (epoch ms) the wait sequence, the split restore await included,
         * is clamped to; a restore reached with the deadline already spent still gets a
         * [RESTORE_KICK_MS] kick. Null keeps every wait at its configured length and never
         * reads [Env.nowMs] for clamping ([onGoPressed] still reports [Env.nowMs] when a
         * press happens).
         */
        val deadlineMs: Long? = null,
        /**
         * Part of [deadlineMs] kept free for the split restore when a split pair is active:
         * route, button and preview waits stop this long before the deadline so the restore
         * delay and [Env.restoreSplit] still fit before it. No reserve is taken when the run
         * finds no split pair to restore.
         */
        val restoreReserveMs: Long = 3_000L,
        /**
         * Called with the press time ([Env.nowMs]) right after a successful [Env.clickGo], so
         * the caller can measure its guidance-confirmation window from the actual press. Not
         * called when the press fails or is never attempted.
         */
        val onGoPressed: ((pressedAtMs: Long) -> Unit)? = null,
        /**
         * Set for a navigator that replaces a preview in place, so the old button may never
         * leave: instead of failing as a stale route after [staleGoneTimeoutMs], the flow goes
         * on once the preview is replaced or has settled. Null keeps the stale-route failure.
         */
        val staleSettle: StaleSettle? = null,
        /**
         * While true, the button wait treats the button as not there yet, so a button that may
         * not belong to the new route is not pressed.
         */
        val isButtonHeld: () -> Boolean = { false },
    )

    /**
     * A preview that was already on screen gives way when [isReplaced] turns true, and is taken
     * for the new route's [settleMs] after the launch at the latest.
     */
    data class StaleSettle(
        val settleMs: Long,
        /** False when an unchanged preview must not be taken as the new route's after [settleMs]. */
        val acceptsUnchanged: Boolean = true,
        val isReplaced: () -> Boolean,
    )

    /**
     * @param go               the driver said «поехали», not «построй маршрут»: press the button.
     * @param autoGoSupported  this dispatch ends on a navigator route-preview screen with an
     *                         auto-go button the caller's [Env] exposes (for example Yandex
     *                         Navigator's «Поехали» or Google Maps' Start); the search/show modes
     *                         have no such button to wait for.
     */
    suspend fun run(go: Boolean, autoGoSupported: Boolean): DispatchResult {
        val pair = env.activeSplitPair()
        val reserveMs = if (pair == null) 0L else cfg.restoreReserveMs.coerceAtLeast(0L)
        actionDeadlineMs = cfg.deadlineMs?.let { it - reserveMs }
        // The driver's split must not be a casualty of anything below: a failed intent, an
        // unexpected Binder/ActivityStarter exception, or the voice session being cancelled —
        // even if cancellation lands while exitSplit() is already tearing down the split.
        var restored = pair == null
        try {
            val exitOk = if (pair != null) {
                val ok = env.exitSplit()
                env.log(
                    "navigate split: pair=${pair.narrowPkg}/${pair.widePkg} " +
                        "exit=${if (ok) "ok" else "fail"}"
                )
                ok
            } else {
                false
            }
            if (pair != null && exitOk && cfg.postExitSettleMs > 0L) {
                waitWithin(cfg.postExitSettleMs, actionDeadlineMs)
            }
            return sendAndAwait(go, autoGoSupported, pair, exitOk) { restored = true }
        } catch (e: CancellationException) {
            if (!restored && pair != null) {
                env.log("navigate split: cancelled, restoring the pair")
                withContext(NonCancellable) { restore(pair) }
            }
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (!restored && pair != null) {
                env.log("navigate split: failed (${e.javaClass.simpleName}), restoring the pair")
                withContext(NonCancellable) { restore(pair) }
            }
            throw e
        }
    }

    /** Retries once only on a transient launch failure (`errorCode == "failed"`) after a real split exit. */
    private suspend fun sendIntentWithRetry(pair: SplitPair?, exitOk: Boolean): DispatchResult {
        val first = env.sendIntent()
        val retryable = pair != null && exitOk && first.errorCode == "failed" && cfg.postExitRetryDelayMs > 0L
        if (first.success || !retryable) return first
        val waited = waitWithin(cfg.postExitRetryDelayMs, actionDeadlineMs)
        env.log("navigate split: intent failed after exit, retrying in ${waited}ms")
        return env.sendIntent()
    }

    /** The intent, the route screen and the restore; [onRestore] fires before the pair is put back. */
    private suspend fun sendAndAwait(
        go: Boolean,
        autoGoSupported: Boolean,
        pair: SplitPair?,
        exitOk: Boolean,
        onRestore: () -> Unit,
    ): DispatchResult {
        val stale = autoGoSupported && env.a11yConnected() && env.goButtonVisible()
        if (stale) env.log("auto-go: preview already on screen before the intent")
        val sent = sendIntentWithRetry(pair, exitOk)
        if (!sent.success) {
            if (pair != null) {
                onRestore()
                val restoreFailure = restore(pair)
                if (restoreFailure != null) {
                    val combined = listOfNotNull(
                        sent.reason,
                        env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure),
                    ).joinToString("; ")
                    return sent.copy(reason = combined)
                }
            }
            return sent
        }
        if (go && !autoGoSupported) env.log("auto-go: 2gis не поддерживается")
        val failure = if (autoGoSupported && (go || pair != null)) awaitRoute(go, stale) else null
        if (pair == null) {
            return if (failure == null) sent else sent.copy(success = false, reason = failure)
        }
        waitWithin(cfg.restoreDelayMs, cfg.deadlineMs)
        onRestore()
        return restoreVerdict(pair, failure, sent.navigation)
    }

    /** Puts the pair back and folds that outcome together with whatever the route screen said. */
    private suspend fun restoreVerdict(
        pair: SplitPair,
        failure: String?,
        navigation: NavigationOutcome?,
    ): DispatchResult {
        val restoreFailure = restore(pair)
        return when {
            restoreFailure != null -> DispatchResult(
                false,
                listOfNotNull(failure, env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure))
                    .joinToString("; "),
                navigation = navigation,
            )
            failure != null -> DispatchResult(
                false,
                env.text(R.string.dispatch_navigate_split_restored, failure),
                navigation = navigation,
            )
            else -> DispatchResult(
                true,
                env.text(R.string.dispatch_navigate_route_built),
                navigation = navigation,
            )
        }
    }

    /** Waits for the route screen and, when [go], presses it. Returns the reason it did not work. */
    private suspend fun awaitRoute(go: Boolean, stale: Boolean): String? {
        if (!env.a11yConnected()) {
            env.log("auto-go: служба специальных возможностей выключена")
            return env.text(R.string.dispatch_navigate_a11y_off)
        }
        if (stale && !awaitStaleGone()) {
            // The old preview never left: its «Поехали» cannot be told from the new route's.
            return if (go) env.text(R.string.dispatch_navigate_stale_route) else null
        }
        val buttonTimeoutMs = clampWait(cfg.buttonTimeoutMs, actionDeadlineMs)
        var waited = 0L
        val isButtonReady = { !cfg.isButtonHeld() && env.goButtonVisible() }
        while (waited < buttonTimeoutMs && !isButtonReady()) {
            val step = clampWait(minOf(cfg.pollMs, buttonTimeoutMs - waited), actionDeadlineMs)
            if (step <= 0L) break
            env.wait(step)
            waited += step
        }
        if (!isButtonReady()) {
            env.log("auto-go: button not found in ${buttonTimeoutMs}ms")
            return env.text(R.string.dispatch_navigate_go_not_found, maxOf(1L, (buttonTimeoutMs + 999L) / 1000L))
        }
        env.log("auto-go: go=$go button seen after ${waited}ms")
        return if (go) pressGo() else null
    }

    /**
     * A preview was on screen before the intent: wait for it to give way, or with
     * [Config.staleSettle] for it to be replaced or to settle. False = the button on screen may
     * still belong to the old preview.
     */
    private suspend fun awaitStaleGone(): Boolean {
        val settle = cfg.staleSettle
        val timeoutMs = clampWait(settle?.settleMs ?: cfg.staleGoneTimeoutMs, actionDeadlineMs)
        var waited = 0L
        while (waited < timeoutMs && env.goButtonVisible() && settle?.isReplaced?.invoke() != true) {
            val step = clampWait(minOf(cfg.pollMs, timeoutMs - waited), actionDeadlineMs)
            if (step <= 0L) break
            env.wait(step)
            waited += step
        }
        val gone = !env.goButtonVisible()
        val replaced = settle != null &&
            ((settle.acceptsUnchanged && waited >= settle.settleMs) || settle.isReplaced())
        env.log(
            when {
                gone -> "auto-go: stale preview gone after ${waited}ms"
                replaced -> "auto-go: preview taken as the new one after ${waited}ms"
                else -> "auto-go: stale preview still on screen after ${waited}ms"
            }
        )
        return gone || replaced
    }

    /** Presses «Поехали» and reads the press back: the button is gone on the guidance screen. */
    private suspend fun pressGo(): String? {
        val clicked = env.clickGo()
        if (!clicked) {
            env.log("auto-go: click=fail gone_after=-")
            return env.text(R.string.dispatch_navigate_go_click_failed)
        }
        cfg.onGoPressed?.invoke(env.nowMs())
        val timeoutMs = clampWait(cfg.clickGoneTimeoutMs, actionDeadlineMs)
        var waited = 0L
        while (waited < timeoutMs && env.goButtonVisible()) {
            val step = clampWait(minOf(cfg.pollMs, timeoutMs - waited), actionDeadlineMs)
            if (step <= 0L) break
            env.wait(step)
            waited += step
        }
        // The loop ends once the button is gone or the budget is spent; a zero or exhausted
        // budget never enters it, so sampling here covers both cases and a button already gone
        // right after the press still reads as guidance started.
        val gone = !env.goButtonVisible()
        env.log("auto-go: click=ok gone_after=${if (gone) "${waited}ms" else "-"}")
        return if (gone) null else env.text(R.string.dispatch_navigate_go_no_guidance)
    }

    /**
     * Latest time the current run's route, button and preview waits may use: [Config.deadlineMs]
     * minus [Config.restoreReserveMs] when the run has a split pair to restore, the full
     * deadline when it has none; null when no deadline is set. Set at the start of [run].
     */
    private var actionDeadlineMs: Long? = null

    /** [ms] clamped to the time left before [endMs]; unchanged when [endMs] is null. */
    private fun clampWait(ms: Long, endMs: Long?): Long {
        if (ms <= 0L) return 0L
        if (endMs == null) return ms
        return minOf(ms, (endMs - env.nowMs()).coerceAtLeast(0L))
    }

    /** Waits [ms] clamped to the time left before [endMs]; returns the time actually waited. */
    private suspend fun waitWithin(ms: Long, endMs: Long?): Long {
        val allowed = clampWait(ms, endMs)
        if (allowed > 0L) env.wait(allowed)
        return allowed
    }

    /**
     * Puts the pair back and returns the reason it did not come back, or null when it did.
     *
     * Without [Config.deadlineMs] the await is unbounded, as before. With it set the await is
     * bounded by the time left before the deadline. When that budget is already spent the
     * restore is still started and awaited for a [RESTORE_KICK_MS] kick, so a start running
     * in its own scope completes and can pop the pair back late while the flow reports a
     * timeout; a restore that answers within its bound (including synchronously inside the
     * kick) reports its own result. A parent cancellation propagates instead of being
     * reported as a timeout.
     */
    private suspend fun restore(pair: SplitPair): String? {
        val remainingMs = cfg.deadlineMs?.let { it - env.nowMs() }
        if (remainingMs == null) {
            val failure = env.restoreSplit(pair)
            env.log("navigate split: restore=${failure?.let { "fail $it" } ?: "ok"}")
            return failure
        }
        val waitMs = remainingMs.coerceAtLeast(RESTORE_KICK_MS)
        val outcome = withTimeoutOrNull(waitMs) { RestoreOutcome(env.restoreSplit(pair)) }
        if (outcome == null) {
            env.log("navigate split: restore=timeout after ${waitMs}ms")
            return env.text(R.string.dispatch_navigate_split_restore_timeout, waitMs)
        }
        env.log("navigate split: restore=${outcome.failure?.let { "fail $it" } ?: "ok"}")
        return outcome.failure
    }

    /** Distinguishes a [withTimeoutOrNull] timeout (null) from an awaited restore's null failure. */
    private data class RestoreOutcome(val failure: String?)
}
