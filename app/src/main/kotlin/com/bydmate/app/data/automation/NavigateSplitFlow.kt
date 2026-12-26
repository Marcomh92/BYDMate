package com.bydmate.app.data.automation

import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.split.SplitPair
import kotlinx.coroutines.CancellationException

/** Longest wait for a split restore, a little over what a cold split start takes. */
private const val RESTORE_AWAIT_MS = 10_000L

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
 * restore delay and the restore still run before it. The settle after leaving split screen and
 * the retry delay are never shortened: a route sent while DiLink still relaunches is lost.
 * [SplitRestore] puts the pair back, through [restorer] when there is one, and never awaits it
 * without a bound.
 *
 * A failed [DispatchResult] names what only the flow knows in its `errorCode`:
 * [ERROR_SPLIT_BUSY], [ERROR_OUT_OF_TIME] or [ERROR_SPLIT_NOT_RESTORED].
 */
internal class NavigateSplitFlow(
    private val env: Env,
    private val cfg: Config = Config(),
    restorer: SplitRestorer? = null,
) {

    private val splitRestore = SplitRestore(env, cfg, restorer)

    companion object {
        /** Nothing was sent: an earlier split start was still under way. */
        const val ERROR_SPLIT_BUSY = "split_busy"

        /** The route was sent, and the deadline cut the wait for its screen short. */
        const val ERROR_OUT_OF_TIME = "out_of_time"

        /** The route step worked and only the split screen did not come back. */
        const val ERROR_SPLIT_NOT_RESTORED = "split_not_restored"
    }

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
         * The flow stops awaiting it when its bound runs out, so without a [SplitRestorer] the
         * start should keep running in its own scope and still restore the pair late.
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
         * is clamped to; a restore reached with the deadline already spent still gets a short
         * kick. Null keeps every wait at its configured length, the restore await at
         * [restoreAwaitMs].
         */
        val deadlineMs: Long? = null,
        /** Longest the flow awaits [Env.restoreSplit], with or without [deadlineMs]. */
        val restoreAwaitMs: Long = RESTORE_AWAIT_MS,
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
        if (!splitRestore.claim()) {
            return DispatchResult(
                false,
                env.text(R.string.dispatch_navigate_split_restore_timeout, cfg.restoreAwaitMs),
                errorCode = ERROR_SPLIT_BUSY,
            )
        }
        val pair = splitRestore.pair
        val reserveMs = if (pair == null) 0L else cfg.restoreReserveMs.coerceAtLeast(0L)
        actionDeadlineMs = cfg.deadlineMs?.let { it - reserveMs }
        // The driver's split must not be a casualty of anything below: a failed intent, an
        // unexpected Binder/ActivityStarter exception, or the voice session being cancelled —
        // even if cancellation lands while exitSplit() is already tearing down the split.
        var restored = pair == null
        isRouteCutShort = false
        try {
            val exitOk = pair != null && leaveSplit(pair)
            return sendAndAwait(go, autoGoSupported, pair, exitOk) { restored = true }
        } catch (e: CancellationException) {
            if (!restored && pair != null) {
                env.log("navigate split: cancelled, restoring the pair")
                splitRestore.abandon(pair)
            }
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (!restored && pair != null) {
                env.log("navigate split: failed (${e.javaClass.simpleName}), restoring the pair")
                splitRestore.abandon(pair)
            }
            throw e
        }
    }

    /** Exits split screen and lets DiLink settle; false when the split is still there. */
    private suspend fun leaveSplit(pair: SplitPair): Boolean {
        val isExited = env.timed("split_exit") { env.exitSplit() }
        env.log(
            "navigate split: pair=${pair.narrowPkg}/${pair.widePkg} " +
                "exit=${if (isExited) "ok" else "fail"}"
        )
        splitRestore.onSplitLeft()
        if (isExited && cfg.postExitSettleMs > 0L) env.wait(cfg.postExitSettleMs)
        return isExited
    }

    /** Retries once only on a transient launch failure (`errorCode == "failed"`) after a real split exit. */
    private suspend fun sendIntentWithRetry(pair: SplitPair?, exitOk: Boolean): DispatchResult {
        val first = env.sendIntent()
        val retryable = pair != null && exitOk && first.errorCode == "failed" && cfg.postExitRetryDelayMs > 0L
        if (first.success || !retryable) return first
        env.wait(cfg.postExitRetryDelayMs)
        env.log("navigate split: intent failed after exit, retrying in ${cfg.postExitRetryDelayMs}ms")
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
        val sent = env.timed("send") { sendIntentWithRetry(pair, exitOk) }
        if (!sent.success) {
            if (pair == null) return sent
            onRestore()
            return restoreAfterFailedSend(pair, sent)
        }
        splitRestore.onSent()
        if (go && !autoGoSupported) env.log("auto-go: 2gis не поддерживается")
        val isRouteScreenAwaited = autoGoSupported && (go || pair != null)
        val failure = if (isRouteScreenAwaited) env.timed("route_screen") { awaitRoute(go, stale) } else null
        if (pair == null) {
            if (failure == null) return sent
            val errorCode = if (isRouteCutShort) ERROR_OUT_OF_TIME else sent.errorCode
            return sent.copy(success = false, reason = failure, errorCode = errorCode)
        }
        onRestore()
        return restoreVerdict(pair, failure, sent.navigation)
    }

    /** Puts the pair back after a launch that was not accepted, naming a restore that failed too. */
    private suspend fun restoreAfterFailedSend(pair: SplitPair, sent: DispatchResult): DispatchResult {
        val restoreFailure = splitRestore.await(pair) ?: return sent
        val combined = listOfNotNull(
            sent.reason,
            env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure),
        ).joinToString("; ")
        return sent.copy(reason = combined)
    }

    /** Puts the pair back and folds that outcome together with whatever the route screen said. */
    private suspend fun restoreVerdict(
        pair: SplitPair,
        failure: String?,
        navigation: NavigationOutcome?,
    ): DispatchResult {
        val restoreFailure = splitRestore.await(pair, cfg.restoreDelayMs)
        val errorCode = when {
            failure != null -> ERROR_OUT_OF_TIME.takeIf { isRouteCutShort }
            restoreFailure != null -> ERROR_SPLIT_NOT_RESTORED
            else -> null
        }
        return when {
            restoreFailure != null -> DispatchResult(
                false,
                listOfNotNull(failure, env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure))
                    .joinToString("; "),
                errorCode = errorCode,
                navigation = navigation,
            )
            failure != null -> DispatchResult(
                false,
                env.text(R.string.dispatch_navigate_split_restored, failure),
                errorCode = errorCode,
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
            isRouteCutShort = isCutShort(buttonTimeoutMs, cfg.buttonTimeoutMs, actionDeadlineMs, env.nowMs())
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
        val requestedMs = settle?.settleMs ?: cfg.staleGoneTimeoutMs
        val timeoutMs = clampWait(requestedMs, actionDeadlineMs)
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
        env.log(stalePreviewLine(gone, replaced, waited))
        if (!gone && !replaced) {
            isRouteCutShort = isCutShort(timeoutMs, requestedMs, actionDeadlineMs, env.nowMs())
        }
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
        if (!gone) {
            isRouteCutShort = isCutShort(timeoutMs, cfg.clickGoneTimeoutMs, actionDeadlineMs, env.nowMs())
        }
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

    /** True once the deadline cut the wait that made the current run's route screen fail. */
    private var isRouteCutShort = false
}

/** Whether a wait of [timeoutMs] that ran out was shorter than [requestedMs] or met [endMs]. */
private fun isCutShort(timeoutMs: Long, requestedMs: Long, endMs: Long?, nowMs: Long): Boolean =
    endMs != null && (timeoutMs < requestedMs || nowMs >= endMs)

private fun stalePreviewLine(isGone: Boolean, isReplaced: Boolean, waitedMs: Long): String = when {
    isGone -> "auto-go: stale preview gone after ${waitedMs}ms"
    isReplaced -> "auto-go: preview taken as the new one after ${waitedMs}ms"
    else -> "auto-go: stale preview still on screen after ${waitedMs}ms"
}
