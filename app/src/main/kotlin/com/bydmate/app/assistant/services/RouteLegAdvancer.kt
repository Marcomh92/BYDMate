package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.place.TrackingLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Advances a Google Maps `legs` route plan to its next stop when the route watcher sees the
 * current leg arrive (D2.3).
 *
 * Only positive signals count: the navigation app's arrival maneuver, route facts showing at
 * most [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] or one minute remaining, or the guidance
 * notification removed while the car is within [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] of
 * the current stop's known coordinates. Guidance that disappears farther away is the driver
 * cancelling the route and ends the plan instead. On advance the next leg is launched through
 * the [RouteLauncherPort] (the same split-aware launch path as any route start), the plan in
 * [NavigationStateStore] moves to the next stop, and one `arrived at <stop>, guiding to <next>`
 * conversation event is queued for the next turn; no proactive speech is started.
 *
 * A route running the `native` strategy is owned by Google Maps across its stops and is left
 * alone here.
 */
@Singleton
class RouteLegAdvancer @Inject constructor(
    private val state: NavigationStateStore,
    private val starter: RouteLauncherPort,
    private val events: NavigationEventSink,
) {

    /** What one watcher tick did with the plan. */
    enum class Action {
        /** No leg signal; the route watcher keeps applying its end gates. */
        NONE,

        /** The next leg was launched and the plan moved on to the next stop. */
        ADVANCED,

        /** Guidance disappeared far from the current stop (the driver cancelled): end the plan. */
        END_PLAN,
    }

    private val location = TrackingLocationSource()
    private val mutex = Mutex()
    private var lastFailedAttempt: Attempt? = null

    /** One failed next-leg launch, remembered so the same leg is not retried on every tick. */
    private data class Attempt(val startedAtMs: Long, val nextRouting: String, val atMs: Long)

    /** Test seam: current car position used for the arrival radius of the current stop. */
    internal var currentLocation: () -> RouteAnchor? = { location.current() }

    /**
     * Evaluates one watcher tick at [nowMs] for the tracked [route], with the hub [hub] and its
     * active guidance family [hubFamily]. Serialized so two ticks never launch the next leg twice.
     */
    suspend fun onWatcherTick(
        nowMs: Long,
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Action = mutex.withLock {
        if (route.providerId != GoogleMapsNavigationProvider.ID ||
            route.strategy != GoogleMultistopMode.LEGS
        ) {
            return@withLock Action.NONE
        }
        val current = route.currentTarget ?: return@withLock Action.NONE
        val next = route.remainingStops.firstOrNull() ?: return@withLock Action.NONE
        val family = route.guidanceFamily()
        val sameFamily = hubFamily == family
        val removal = isNotificationRemoved(nowMs, family, route.startedAtMs)
        val arrived = isArrivalSignal(route, hub, sameFamily) ||
            isFactsNear(hub, sameFamily, route.startedAtMs) ||
            (removal && isNearTarget(current))
        if (arrived) return@withLock advance(nowMs, route, current, next)
        if (removal) {
            Log.i(TAG, "leg advance: guidance removed far from the current stop")
            return@withLock Action.END_PLAN
        }
        Action.NONE
    }

    /** The navigation app's arrival maneuver of this leg, read after the leg launched. */
    private fun isArrivalSignal(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        sameFamily: Boolean,
    ): Boolean = sameFamily && hub.active && hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE &&
        hub.maneuverGaodeMs >= route.startedAtMs

    /**
     * Route facts of the leg's navigator family showing at most the leg radius or one minute
     * left, updated at or after [sinceMs] (this leg's launch): facts from the previous leg must
     * not re-trigger an advance on the next tick. Facts without a stamp (0) count as stale.
     */
    private fun isFactsNear(hub: NavGuidanceHub.Snapshot, sameFamily: Boolean, sinceMs: Long): Boolean {
        if (!sameFamily) return false
        val facts = hub.routeFacts
        if (!facts.hasData) return false
        val updatedAtMs = facts.updatedAtMs
        if (updatedAtMs == 0L || updatedAtMs < sinceMs) return false
        val distance = facts.remainingDistanceMeters
        val timeSec = facts.remainingTimeSec
        return distance in 1..AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS.toInt() ||
            timeSec in 1..FACTS_NEAR_TIME_SEC
    }

    /** True when the guidance of [family] was removed after the route started and the grace passed. */
    private fun isNotificationRemoved(
        now: Long,
        family: NavGuidanceHub.GuidanceFamily,
        sinceMs: Long,
    ): Boolean {
        val seenMs = NavGuidanceHub.routeLastSeenMs(family)
        if (seenMs <= 0L || seenMs < sinceMs) return false
        val removedMs = NavGuidanceHub.notificationRemovedAtMs(family)
        return removedMs > seenMs && now - removedMs >= RouteStatusService.REMOVAL_GRACE_MS
    }

    /**
     * True when the car is within [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] of the current
     * stop's coordinates. Only a house- or street-level point (a live fix or a house/street
     * geocode) may advance a leg (D3.5).
     */
    private fun isNearTarget(target: NavigationStateStore.RouteTarget): Boolean {
        if (!target.isPreciseTarget()) return false
        val lat = target.lat ?: return false
        val lon = target.lon ?: return false
        val here = currentLocation() ?: return false
        return PlaceGeometry.distanceMeters(here.lat, here.lon, lat, lon) <=
            AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS
    }

    /**
     * Launches guidance to [next] as a single destination through [starter] and, once that
     * launch succeeded, moves the plan forward. A failed launch changes nothing so the watcher
     * can report the route state honestly; the same leg is retried at most once per
     * [RETRY_BACKOFF_MS] while the positive signal persists.
     */
    private suspend fun advance(
        nowMs: Long,
        route: NavigationStateStore.Route,
        current: NavigationStateStore.RouteTarget,
        next: NavigationStateStore.RouteTarget,
    ): Action {
        val last = lastFailedAttempt
        if (last != null && last.startedAtMs == route.startedAtMs && last.nextRouting == next.routingText) {
            if (nowMs - last.atMs in 0 until RETRY_BACKOFF_MS) return Action.NONE
        }
        lastFailedAttempt = Attempt(route.startedAtMs, next.routingText, nowMs)
        val lat = next.lat
        val lon = next.lon
        // The null checks only narrow the locals for Coordinates(...);
        // isPreciseTarget() already requires non-null coordinates.
        val destination = if (next.isPreciseTarget() && lat != null && lon != null) {
            RouteDestination.Coordinates(lat, lon, next.label)
        } else {
            RouteDestination.Text(next.routingText, next.label)
        }
        val outcome = starter.launch(
            RouteLaunchRequest(
                destination = destination,
                mode = RouteMode.START,
                approximate = destination is RouteDestination.Text,
            ),
        )
        if (outcome !is RouteLaunchOutcome.Started) {
            Log.w(TAG, "leg advance: next leg not started: ${(outcome as? RouteLaunchOutcome.Failure)?.reason}")
            return Action.NONE
        }
        lastFailedAttempt = null
        val remaining = route.remainingStops.drop(1)
        // Adopt the target the launch re-geocoded and anchored on the tracked route (D3.5), so
        // the arrival radius of this leg can see its coordinates; otherwise keep it as planned.
        // A non-precise anchor (town level, unknown) is rejected: the unanchored text target
        // stays, matching the text launch chosen above for a non-precise next target.
        val anchored = state.current()?.takeIf { it != route }?.currentTarget
            ?.takeIf { it.isPreciseTarget() }
        val nextTarget = if (anchored != null && anchored.routingText == next.routingText &&
            anchored.label == next.label
        ) {
            anchored
        } else {
            next
        }
        state.set(advancedPlan(nowMs, route, nextTarget, remaining))
        events.emitSafely(
            ConversationEvent.of(
                "arrived at ${oneLine(current.label)}, guiding to ${oneLine(next.label)}",
                atMs = nowMs,
            ),
        )
        Log.i(TAG, "leg advance: next leg started, ${remaining.size} stops remain after the new target")
        return Action.ADVANCED
    }

    /**
     * The plan after the next leg started: [next] is the current target, [remainingAfter] the
     * stops after it (ending with the final destination when that is not [next]). The launch
     * stamp moves to the new leg so the watcher timers restart with it; the final destination
     * stays, and its coordinates become the route-level destination coordinates only when the
     * final target is precise (D3.5).
     */
    private fun advancedPlan(
        nowMs: Long,
        route: NavigationStateStore.Route,
        next: NavigationStateStore.RouteTarget,
        remainingAfter: List<NavigationStateStore.RouteTarget>,
    ): NavigationStateStore.Route {
        val finalTarget = route.remainingStops.lastOrNull()
        val observed = state.current()
        val startedAtMs = observed?.takeIf { it != route }?.startedAtMs ?: nowMs
        return route.copy(
            waypoints = pendingWaypoints(next, remainingAfter),
            currentTarget = next,
            remainingStops = remainingAfter,
            strategy = GoogleMultistopMode.LEGS,
            previewDeadlineMs = null,
            restoredAtMs = null,
            startedAtMs = startedAtMs,
            destinationLat = route.destinationLat ?: finalTarget?.takeIf { it.isPreciseTarget() }?.lat,
            destinationLon = route.destinationLon ?: finalTarget?.takeIf { it.isPreciseTarget() }?.lon,
        )
    }

    /** Routing texts of the stops left from [currentTarget] on, excluding the final destination. */
    private fun pendingWaypoints(
        currentTarget: NavigationStateStore.RouteTarget,
        remainingStops: List<NavigationStateStore.RouteTarget>,
    ): List<String> =
        if (remainingStops.isEmpty()) {
            emptyList()
        } else {
            listOf(currentTarget.routingText) + remainingStops.dropLast(1).map { it.routingText }
        }

    /**
     * Collapses whitespace and quotes like `ConversationEvents.oneLine` (same rule as every
     * event factory): the event line is `<event>` text, so an address label with a newline or
     * quote must not break the one-line format.
     */
    private fun oneLine(text: String): String =
        text.replace(WHITESPACE, " ").replace('"', '\'').trim()

    private companion object {
        const val TAG = "RouteLegAdvancer"
        const val FACTS_NEAR_TIME_SEC = 60

        /** Minimum wait before retrying a failed next-leg launch while the signal persists. */
        const val RETRY_BACKOFF_MS = 15_000L

        val WHITESPACE = Regex("\\s+")
    }
}
