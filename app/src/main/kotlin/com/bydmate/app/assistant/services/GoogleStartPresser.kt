package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.media.GoogleMapsScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps pressing Google Maps' Start button after a `native` preview was reported as shown, in
 * the application [scope]: a multi-stop route may take longer to calculate than the tool may
 * run, and Maps may ignore a press. It never reports anything back; a confirmed start is picked
 * up by [RouteStatusService] through the plan's preview deadline.
 *
 * One watch at a time, ending [AssistantBudgets.NATIVE_LATE_START_WINDOW_MS] after the launch,
 * or as soon as guidance is confirmed, the tracked plan is no longer the watched one, a newer
 * launch started ([cancel]), or Maps left the preview it had shown.
 */
internal class GoogleStartPresser(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val state: NavigationStateStore,
    private val env: Env,
) {

    /** The Google Maps windows and the pause between two looks at them. */
    interface Env {
        fun a11yConnected(): Boolean
        fun screen(): GoogleMapsScreen
        fun buttonVisible(): Boolean
        fun click(): Boolean
        suspend fun wait(ms: Long)
    }

    /**
     * One native preview launch: [generation] as read after the launch began, [hold] the launch
     * itself, and [pressedAtMs] when Start was already pressed once without a confirmation.
     */
    data class Launch(
        val generation: Int,
        val hold: PreviewHold,
        val pressedAtMs: Long?,
    )

    /**
     * Says when a preview seen after the launch at [launchedAtMs] may still be an older one, so
     * its Start is not to be pressed yet; [staleKey] is the [GoogleMapsScreen.previewKey] of a
     * preview already on screen before the launch, [isSameTrip] whether that one was of this trip.
     */
    class PreviewHold(val launchedAtMs: Long, val staleKey: String?, private val isSameTrip: Boolean = false) {
        private var firstSeen: GoogleMapsScreen? = null
        private var firstSeenAtMs = 0L

        /** The preview from before the launch is still up; one of the same trip counts as new once settled. */
        fun isStale(screen: GoogleMapsScreen, nowMs: Long): Boolean =
            staleKey != null && screen.previewKey == staleKey &&
                (!isSameTrip || nowMs - launchedAtMs < STALE_SETTLE_MS)

        /** Whether a preview that came up with the launch still has to settle; never past [STALE_SETTLE_MS]. */
        fun holds(screen: GoogleMapsScreen, nowMs: Long): Boolean {
            if (!screen.preview) return false
            val first = firstSeen ?: screen.also {
                firstSeen = it
                firstSeenAtMs = nowMs
            }
            if (nowMs - launchedAtMs >= STALE_SETTLE_MS) return false
            if (screen.bareStart) return true
            // Maps in the background may surface its old preview before it handles the link.
            val surfacedAtOnce = staleKey == null && firstSeenAtMs - launchedAtMs <= EARLY_PREVIEW_MS
            return surfacedAtOnce && screen.previewKey == first.previewKey
        }
    }

    /** Changes with every [cancel]; a [Launch] of an older generation is not watched. */
    @Volatile
    var generation: Int = 0
        private set

    private var job: Job? = null

    /** Ends the running watch because a newer launch starts. */
    @Synchronized
    fun cancel() {
        generation++
        job?.cancel()
        job = null
    }

    /** The preview on screen right now, see [GoogleMapsScreen.previewKey]. */
    fun previewKey(): String? = env.screen().previewKey

    /** [PreviewHold.holds] for what Maps shows now; false before the launch ([hold] null). */
    fun isHeld(hold: PreviewHold?): Boolean = hold != null && hold.holds(env.screen(), nowMs())

    /** Watches [launch] for the plan tracked at this moment; does nothing without accessibility. */
    @Synchronized
    fun watch(launch: Launch) {
        val plan = state.current()?.let(::planIdentity) ?: return
        if (launch.generation != generation || !env.a11yConnected()) return
        job?.cancel()
        job = scope.launch { run(launch, plan) }
    }

    /** Progress of one watch. */
    private class Progress(var pressedAtMs: Long?) {
        var presses = if (pressedAtMs == null) 0 else 1
        var shownKey: String? = null
        var previewSeen = false
        var misses = 0
    }

    private suspend fun run(launch: Launch, plan: Any) {
        val progress = Progress(launch.pressedAtMs)
        if (progress.presses == 0 && !env.buttonVisible()) {
            Log.i(TAG, "late start: button not found yet, ${env.screen().shape}")
        }
        val budgetMs = launch.hold.launchedAtMs + AssistantBudgets.NATIVE_LATE_START_WINDOW_MS - nowMs()
        var waitedMs = 0L
        var result: String? = null
        // The accumulated wait ends the loop even on a clock that does not advance.
        while (result == null && waitedMs < budgetMs && windowOpen(launch)) {
            result = step(launch, plan, progress)
            if (result == null) {
                env.wait(POLL_MS)
                waitedMs += POLL_MS
            }
        }
        val shape = if (progress.presses == 0) ", ${env.screen().shape}" else ""
        Log.i(TAG, "late start: result=${result ?: "window_ended"} presses=${progress.presses}$shape")
    }

    private fun windowOpen(launch: Launch): Boolean =
        nowMs() - launch.hold.launchedAtMs < AssistantBudgets.NATIVE_LATE_START_WINDOW_MS

    /** One look at Maps, pressing when due; returns why the watch is over, or null to go on. */
    private fun step(launch: Launch, plan: Any, progress: Progress): String? {
        val tracked = state.current()
        if (tracked == null || planIdentity(tracked) != plan) return "plan_changed"
        val screen = env.screen()
        if (isConfirmed(tracked, screen, progress.pressedAtMs)) return "confirmed"
        // The preview that was on screen before the launch may not have been replaced yet.
        val hold = launch.hold
        if (hold.isStale(screen, nowMs()) || hold.holds(screen, nowMs())) return null
        val buttonVisible = env.buttonVisible()
        // A Start without the header seen before belongs to another screen.
        val isHeaderGone = progress.shownKey != null && screen.previewKey == null
        if (isHeaderGone || (!buttonVisible && !screen.preview)) {
            if (progress.previewSeen) progress.misses++
            return if (progress.misses >= MAX_MISSES) "left_preview" else null
        }
        progress.previewSeen = true
        progress.misses = 0
        return if (buttonVisible) pressWhenDue(screen.previewKey, progress) else null
    }

    private fun pressWhenDue(key: String?, progress: Progress): String? {
        // Compared only once the route is ready: the header still changes while Maps loads it.
        val shownKey = progress.shownKey
        if (shownKey != null && key != null && key != shownKey) return "left_preview"
        progress.shownKey = shownKey ?: key
        val sinceLastPressMs = progress.pressedAtMs?.let { nowMs() - it } ?: PRESS_SPACING_MS
        if (progress.presses >= MAX_PRESSES || sinceLastPressMs < PRESS_SPACING_MS) return null
        val pressedAtMs = nowMs()
        val clicked = env.click()
        progress.presses++
        // A refused press keeps the earlier stamp so its guidance can still confirm.
        if (clicked) progress.pressedAtMs = pressedAtMs
        Log.i(TAG, "late start: press=${progress.presses} ok=$clicked")
        return null
    }

    /**
     * Guidance on screen, confirmed by the watcher (the deadline is cleared), or reported since
     * our press. Before a press the hub proves nothing: an earlier route may still update it.
     */
    private fun isConfirmed(plan: NavigationStateStore.Route, screen: GoogleMapsScreen, pressedAtMs: Long?): Boolean =
        plan.previewDeadlineMs == null || screen.guidance ||
            (pressedAtMs != null && isGoogleGuidanceSince(nowMs, pressedAtMs))

    /** What makes [route] the same plan; labels, coordinates and provenance may still be filled in. */
    private fun planIdentity(route: NavigationStateStore.Route): Any =
        listOf(route.providerId, route.startedAtMs, route.currentTarget?.routingText, route.waypoints)

    companion object {
        /** How long a preview already on screen gets to be replaced before it is pressed. */
        const val STALE_SETTLE_MS = 3_500L

        /** A preview up this soon after the launch can hardly be the new route's already. */
        private const val EARLY_PREVIEW_MS = 1_500L

        // Logged under RouteStarter so the LogRecorder allowlist keeps the lines.
        private const val TAG = "RouteStarter"
        private const val POLL_MS = 500L
        private const val PRESS_SPACING_MS = 2_000L
        private const val MAX_PRESSES = 3

        /** Looks without the preview before it counts as left; rides out a window transition. */
        private const val MAX_MISSES = 4
    }
}
