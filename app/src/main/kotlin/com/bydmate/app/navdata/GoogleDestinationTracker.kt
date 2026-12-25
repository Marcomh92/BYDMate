package com.bydmate.app.navdata

import android.util.Log
import kotlin.math.abs
import kotlin.math.max

/**
 * Decides which destination seen on a Google Maps screen belongs to the running Google route.
 *
 * Guidance never names the destination, so it is remembered as a candidate from the screen before
 * guidance ([sight], [startClicked], [launched]) and committed by the next route evidence
 * ([routeEvidence]). While a route is established a candidate whose start was seen replaces the
 * destination; browsing other places changes nothing unless the remaining distance jumps too, which
 * may be a route replaced without a seen start: the destination is then unknown, or the previewed
 * one when the distance clearly rose. A start without a known destination commits
 * "unknown". In memory only; not thread-safe, [NavGuidanceHub] guards it with its lock.
 */
@Suppress("TooManyFunctions") // one small function per event of the route's life
internal class GoogleDestinationTracker {

    /** [destination] is "" for a start whose destination nobody saw; [startedMs] is 0 until a start was seen. */
    private data class Candidate(
        val destination: String,
        val sightedMs: Long,
        val stops: Int = 1,
        val isPreview: Boolean = true,
        val startedMs: Long = 0L,
    )

    private var candidate: Candidate? = null
    private var committed = ""
    private var committedStops = 1
    private var committedMs = 0L
    private var replacedStartedMs = 0L
    private var routeStartedMs = 0L
    private var lastEvidenceMs = 0L
    private var removedMs = 0L
    private var lastMeters = 0
    private var lastMetersMs = 0L

    /**
     * A screen showing [destination]: a directions preview with [stops] destinations, or a place
     * page when [isPreview] is false. Within [TRANSITION_MS] of a seen start the screen is still
     * changing to guidance: it can name a start whose destination was not read yet, but it is
     * never a new choice.
     */
    fun sight(destination: String, nowMs: Long, stops: Int = 1, isPreview: Boolean = true) {
        val held = candidate
        val isStarting = held != null && held.startedMs > 0L && nowMs - held.startedMs <= TRANSITION_MS
        val isNamed = held != null && held.destination.isNotEmpty()
        val isSame = held?.destination == destination
        if (isStarting && isNamed && !isSame) return
        val keepsStart = isSame || (isStarting && !isNamed)
        candidate = Candidate(destination, nowMs, stops, isPreview, if (keepsStart) held?.startedMs ?: 0L else 0L)
    }

    /** A Start control was clicked; a candidate not sighted within [SIGHT_WINDOW_MS] is not trusted. */
    fun startClicked(nowMs: Long) {
        val fresh = candidate?.takeIf { nowMs - it.sightedMs <= SIGHT_WINDOW_MS }
        candidate = fresh?.copy(startedMs = nowMs) ?: Candidate("", nowMs, startedMs = nowMs)
    }

    /** The app itself launched a guided route to [destination], "" when it has no readable name. */
    fun launched(destination: String, nowMs: Long) {
        candidate = Candidate(destination, nowMs, startedMs = nowMs)
    }

    /**
     * Guidance or route facts of a Google route: commits or drops the candidate, then judges
     * [remainingMeters] (0 when the read carries none) against the reading before it.
     */
    fun routeEvidence(nowMs: Long, remainingMeters: Int = 0) {
        if (isOver(nowMs)) routeEnded()
        settle(nowMs)
        if (routeStartedMs == 0L) routeStartedMs = nowMs
        if (remainingMeters > 0) {
            judgeDistance(remainingMeters, nowMs)
            lastMeters = remainingMeters
            lastMetersMs = nowMs
        }
        lastEvidenceMs = nowMs
        removedMs = 0L
    }

    /** The navigation notification went; the route ends unless evidence returns within [REMOVAL_GRACE_MS]. */
    fun notificationRemoved(nowMs: Long) {
        removedMs = nowMs
    }

    /** Drops the route; only a candidate that can belong to the next one survives. No route, no change. */
    fun routeEnded() {
        if (routeStartedMs == 0L && removedMs == 0L) return
        candidate = candidate?.takeIf { it.startedMs > 0L || (removedMs > 0L && it.sightedMs > removedMs) }
        committed = ""
        committedStops = 1
        committedMs = 0L
        replacedStartedMs = 0L
        routeStartedMs = 0L
        lastEvidenceMs = 0L
        removedMs = 0L
        lastMeters = 0
        lastMetersMs = 0L
    }

    /** True while a route has evidence and has not ended. */
    fun isEstablished(nowMs: Long): Boolean = routeStartedMs > 0L && !isOver(nowMs)

    /** The running route's destination, "" when unknown or the route is over. */
    fun destination(nowMs: Long): String = if (isEstablished(nowMs)) committed else ""

    /**
     * When the guidance of the route that the running one replaced had started, 0 when the running
     * route replaced none. See [NavRouteFacts.replacedRouteStartedMs].
     */
    fun replacedRouteStartedMs(nowMs: Long): Long = if (isEstablished(nowMs)) replacedStartedMs else 0L

    fun reset() {
        routeEnded()
        candidate = null
    }

    private fun isOver(nowMs: Long): Boolean {
        if (lastEvidenceMs == 0L) return false
        if (nowMs - lastEvidenceMs > NavGuidanceHub.STALE_ROUTE_MS) return true
        if (removedMs == 0L) return false
        val sightedSinceRemoval = candidate?.let { it.sightedMs > removedMs } ?: false
        return sightedSinceRemoval || nowMs - removedMs > REMOVAL_GRACE_MS
    }

    private fun settle(nowMs: Long) {
        val held = candidate ?: return
        val isStarted = held.startedMs > 0L
        val isRunning = routeStartedMs > 0L
        val windowMs = when {
            isStarted -> START_WINDOW_MS
            isRunning -> SWAP_WINDOW_MS
            else -> SIGHT_WINDOW_MS
        }
        if (nowMs - (if (isStarted) held.startedMs else held.sightedMs) > windowMs) {
            candidate = null
            Log.i(TAG, "destination candidate dropped: expired started=$isStarted")
            return
        }
        // Over a running route an unstarted candidate waits for judgeDistance.
        if (isRunning && !isStarted) return
        commit(held, nowMs, reason = if (isStarted) "started" else "sighted")
    }

    /**
     * A route replaced without a seen start shows as a jump of the remaining distance. Readings
     * within [SETTLE_MS] of a commit may still be the previous route's and are not judged.
     */
    private fun judgeDistance(meters: Int, nowMs: Long) {
        if (committed.isEmpty() || lastMeters == 0 || nowMs - committedMs < SETTLE_MS) return
        val delta = meters - lastMeters
        val swap = candidate?.takeIf { it.startedMs == 0L && nowMs - it.sightedMs <= SWAP_WINDOW_MS }
        // Multi-stop routes may report the leg to the next stop, so their rise alone proves nothing.
        val isOtherRoute = committedStops == 1 && delta > max(NEW_ROUTE_RISE_M, lastMeters * 3 / 10)
        val isJumpBesideOtherPlace = swap != null && swap.destination != committed &&
            nowMs - lastMetersMs <= SWAP_WINDOW_MS && abs(delta) > max(SWAP_JUMP_M, lastMeters / 5)
        when {
            isOtherRoute -> replaceAfterRise(swap, nowMs)
            // A detour beside a place that was only looked at reads the same as a new route.
            isJumpBesideOtherPlace -> drop("distance jumped")
        }
    }

    private fun replaceAfterRise(swap: Candidate?, nowMs: Long) {
        // A place page is also how a stop is added: its name may not be the final destination.
        if (swap == null || (!swap.isPreview && swap.destination != committed)) {
            drop("distance rose")
        } else if (swap.destination != committed) {
            commit(swap, nowMs, "distance rose")
        }
    }
    private fun commit(held: Candidate, nowMs: Long, reason: String) {
        // Start pressed again, or the same trip launched again, is no other route.
        val isReplacement = routeStartedMs > 0L && (held.destination.isEmpty() || held.destination != committed)
        if (isReplacement) {
            replacedStartedMs = routeStartedMs
            routeStartedMs = nowMs
        }
        committed = held.destination
        committedStops = held.stops
        committedMs = nowMs
        candidate = null
        Log.i(TAG, "destination committed: known=${committed.isNotEmpty()} " +
            "reason=$reason replacement=$isReplacement")
    }

    private fun drop(reason: String) {
        committed = ""
        committedStops = 1
        candidate = null
        Log.i(TAG, "destination dropped: $reason")
    }

    companion object {
        private const val TAG = "GoogleDestination"

        /** How long a sighted screen may precede the first route evidence when no start was seen. */
        const val SIGHT_WINDOW_MS = 15_000L

        /** How long after a seen start other screens may still pass by. */
        const val TRANSITION_MS = 3_000L

        /** How long after a seen start the route evidence may arrive. */
        const val START_WINDOW_MS = 60_000L

        /** A notification removed and posted again within this keeps the route. */
        const val REMOVAL_GRACE_MS = 10_000L

        /** How long an unstarted candidate, and two readings, count as belonging to one change of route. */
        const val SWAP_WINDOW_MS = 60_000L

        /** After a commit the sources may still report the previous route for this long. */
        const val SETTLE_MS = 15_000L

        private const val NEW_ROUTE_RISE_M = 5_000
        private const val SWAP_JUMP_M = 2_000
    }
}
