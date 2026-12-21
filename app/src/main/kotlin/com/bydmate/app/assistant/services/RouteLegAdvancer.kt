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
import kotlinx.coroutines.sync.withLock

/**
 * Advances a Google Maps `legs` route plan to its next stop when the route watcher sees the
 * current leg arrive (D2.3).
 *
 * An advance needs a positive signal and a proximity that is not known-far: the navigation
 * app's arrival maneuver of the route's navigator family read after the leg launched, or the
 * guidance notification removed after the leg was seen.
 *
 * Proximity is [Proximity.NEAR] when the car's fix is within
 * [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] of the current stop's precise (house- or
 * street-level) point, when fresh route facts of the route's family show at most that distance
 * or one minute left, or when near route facts of this leg were remembered within
 * [NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS] (the notification removal clears the hub's facts and
 * family before the tick that sees the removal, so the remembered facts keep the stop near for
 * that tick). It is [Proximity.FAR] when the stop has a precise point, the car's fix is known
 * to be farther away and neither facts source is near, and [Proximity.UNKNOWN] when there is
 * no fix or the stop's point is imprecise. Remembered facts belong to one leg: they reset when
 * the leg, stop or family changes or a foreign hub family appears, newer known-far facts clear
 * them, they expire after that timeout, and they are dropped on advance or plan end (kept
 * across a hold).
 *
 * Route facts alone never advance a leg. Rules: arrival with NEAR or UNKNOWN advances, arrival
 * with FAR holds ([Action.HOLD]). Removal with NEAR advances; removal with FAR or UNKNOWN is
 * the driver cancelling and ends the plan ([Action.END_PLAN]). No signal leaves the plan
 * untouched ([Action.NONE]).
 *
 * A failed or refused next-leg launch and the retry backoff also return [Action.HOLD],
 * leaving the plan intact. When the failed launch had already cleared the tracked route (the
 * provider started the next leg but the split restore then failed), the pre-launch plan is
 * written back through [NavigationStateStore.setIfNull] so the remaining stops survive for the
 * retry without overwriting a route a concurrent new-route start committed.
 *
 * On advance the next leg is launched through the [RouteLauncherPort] (the same split-aware
 * launch path as any route start), the plan in [NavigationStateStore] moves to the next stop,
 * and one `arrived at <stop>, guiding to <next>` conversation event is queued for the next
 * turn; no proactive speech is started.
 *
 * A tick holds the shared [RoutePlanLock] for its whole duration and re-reads the tracked route
 * inside the lock: when the plan was cleared or changed since [onWatcherTick]'s route was read
 * (an `add_stop` may have extended it) the tick returns [Action.NONE]. A route running the
 * `native` strategy is owned by Google Maps across its stops and is left alone here.
 */
@Singleton
class RouteLegAdvancer @Inject constructor(
    private val state: NavigationStateStore,
    private val starter: RouteLauncherPort,
    private val events: NavigationEventSink,
    /** The shared lock serializing plan mutations with `add_stop` and native stop progress. */
    internal val planLock: RoutePlanLock = RoutePlanLock(),
) {

    /** What one watcher tick did with the plan. */
    enum class Action {
        /** No leg signal (or no current plan): the route watcher keeps applying its end gates. */
        NONE,

        /** The next leg was launched and the plan moved on to the next stop. */
        ADVANCED,

        /**
         * A positive leg signal triggered a next-leg launch that must not run now: the car is
         * known far from the stop (arrival only), or the last launch attempt failed or is in
         * backoff (arrival, or removal with NEAR proximity). The plan stays intact and the
         * watcher's arrival and removal end gates are suppressed for this tick.
         */
        HOLD,

        /** Guidance disappeared away from the current stop (the driver cancelled): end the plan. */
        END_PLAN,
    }

    /** How far the car is known to be from the current stop. */
    private enum class Proximity { NEAR, FAR, UNKNOWN }

    private val location = TrackingLocationSource()
    private var lastFailedAttempt: Attempt? = null
    private var nearFactsLatch: NearFacts? = null

    /** One failed next-leg launch, remembered so the same leg is not retried on every tick. */
    private data class Attempt(val startedAtMs: Long, val nextRouting: String, val atMs: Long)

    /**
     * Near route facts remembered for the current leg: the leg's launch stamp, the stop's
     * routing text and label and the leg's navigator family identify the leg ([matches]), and
     * [factsUpdatedAtMs] stamps the facts that showed the car near (the timeout anchor).
     */
    private data class NearFacts(
        val startedAtMs: Long,
        val targetRoutingText: String,
        val targetLabel: String,
        val family: NavGuidanceHub.GuidanceFamily,
        val factsUpdatedAtMs: Long,
    ) {
        /** True when this latch belongs to [target] of [family] on the leg launched at [routeStartedAtMs]. */
        fun matches(
            routeStartedAtMs: Long,
            target: NavigationStateStore.RouteTarget,
            family: NavGuidanceHub.GuidanceFamily,
        ): Boolean = startedAtMs == routeStartedAtMs && targetRoutingText == target.routingText &&
            targetLabel == target.label && this.family == family
    }

    /** Test seam: current car position used for the arrival radius of the current stop. */
    internal var currentLocation: () -> RouteAnchor? = { location.current() }

    /**
     * Evaluates one watcher tick at [nowMs] for the tracked [route], with the hub [hub] and its
     * active guidance family [hubFamily]. Runs under the shared [RoutePlanLock] and aborts with
     * [Action.NONE] when the tracked route was cleared or changed since [route] was read.
     */
    suspend fun onWatcherTick(
        nowMs: Long,
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Action = planLock.mutex.withLock {
        val stored = state.current()
        if (stored != route) return@withLock Action.NONE
        if (route.providerId != GoogleMapsNavigationProvider.ID ||
            route.strategy != GoogleMultistopMode.LEGS
        ) {
            return@withLock Action.NONE
        }
        val current = route.currentTarget ?: return@withLock Action.NONE
        val next = route.remainingStops.firstOrNull() ?: return@withLock Action.NONE
        val family = route.guidanceFamily()
        // Refreshed before any signal check: the notification removal clears the hub's facts and
        // family before the tick that sees the removal, so the latch must hold the earlier facts.
        val nearFactsLatched = refreshNearFactsLatch(nowMs, route, current, hub, hubFamily)
        val sameFamily = hubFamily == family
        val arrived = isArrivalSignal(route, hub, sameFamily)
        val removal = isNotificationRemoved(nowMs, family, route.startedAtMs)
        if (!arrived && !removal) return@withLock Action.NONE
        val proximity = proximity(route, current, hub, sameFamily, nearFactsLatched)
        if (arrived) {
            if (proximity == Proximity.FAR) {
                Log.i(TAG, "leg advance: arrival signal while the car is far from the stop, holding")
                return@withLock Action.HOLD
            }
            return@withLock advance(nowMs, route, current, next)
        }
        if (proximity != Proximity.NEAR) {
            nearFactsLatch = null
            Log.i(TAG, "leg advance: guidance removed away from the current stop")
            return@withLock Action.END_PLAN
        }
        advance(nowMs, route, current, next)
    }

    /**
     * Refreshes the remembered near route-facts latch for the leg identified by [route] and
     * [target], then returns true when the latch is still usable at [nowMs].
     *
     * A latch belonging to another leg, stop or navigator family, or a foreign [hubFamily],
     * is dropped. When the hub reports the leg's family with fresh facts (stamped in this leg),
     * facts near within the leg bounds latch their update stamp and known-far facts not older
     * than the latch clear it; unknown remaining fields never clear it. A matching latch counts
     * as near for [NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS] after its facts were updated
     * regardless of [hubFamily] (the removal nulls the hub family), and never after that timeout.
     */
    private fun refreshNearFactsLatch(
        nowMs: Long,
        route: NavigationStateStore.Route,
        target: NavigationStateStore.RouteTarget,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Boolean {
        val family = route.guidanceFamily()
        if (nearFactsLatch?.matches(route.startedAtMs, target, family) == false) nearFactsLatch = null
        if (hubFamily != null && hubFamily != family) {
            nearFactsLatch = null
            return false
        }
        if (hubFamily == family) {
            val facts = hub.routeFacts
            val updatedAtMs = facts.updatedAtMs
            val fresh = facts.hasData && updatedAtMs >= route.startedAtMs
            val knownFar = facts.remainingDistanceMeters > 0 || facts.remainingTimeSec > 0
            if (isFactsNear(hub, sameFamily = true, sinceMs = route.startedAtMs)) {
                nearFactsLatch = NearFacts(
                    startedAtMs = route.startedAtMs,
                    targetRoutingText = target.routingText,
                    targetLabel = target.label,
                    family = family,
                    factsUpdatedAtMs = updatedAtMs,
                )
            } else if (fresh && knownFar &&
                updatedAtMs >= (nearFactsLatch?.factsUpdatedAtMs ?: Long.MIN_VALUE)
            ) {
                nearFactsLatch = null
            }
        }
        val latch = nearFactsLatch ?: return false
        return nowMs - latch.factsUpdatedAtMs <= NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS
    }

    /** The navigation app's arrival maneuver of this leg, read after the leg launched. */
    private fun isArrivalSignal(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        sameFamily: Boolean,
    ): Boolean = sameFamily && hub.active && hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE &&
        hub.maneuverGaodeMs >= route.startedAtMs

    /**
     * How far the car is from [target]: [Proximity.NEAR] when route facts of the leg's
     * navigator family show at most the leg radius or one minute left, updated at or after
     * [NavigationStateStore.Route.startedAtMs] (facts from the previous leg must not count, and
     * facts without a stamp count as stale), when [nearFactsLatched] holds remembered near
     * facts of this leg still inside their timeout, or the car's fix is within
     * [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] of a precise target; [Proximity.FAR] when
     * the target is precise and the known fix is farther away and neither facts source is near;
     * [Proximity.UNKNOWN] otherwise.
     */
    private fun proximity(
        route: NavigationStateStore.Route,
        target: NavigationStateStore.RouteTarget,
        hub: NavGuidanceHub.Snapshot,
        sameFamily: Boolean,
        nearFactsLatched: Boolean,
    ): Proximity {
        if (isFactsNear(hub, sameFamily, route.startedAtMs) || nearFactsLatched) return Proximity.NEAR
        if (!target.isPreciseTarget()) return Proximity.UNKNOWN
        val lat = target.lat ?: return Proximity.UNKNOWN
        val lon = target.lon ?: return Proximity.UNKNOWN
        val here = currentLocation() ?: return Proximity.UNKNOWN
        val meters = PlaceGeometry.distanceMeters(here.lat, here.lon, lat, lon)
        return if (meters <= AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS) Proximity.NEAR else Proximity.FAR
    }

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
     * Launches guidance to [next] as a single destination through [starter] and, once that
     * launch succeeded, moves the plan forward. A failed or refused launch returns [Action.HOLD]
     * so the watcher keeps the plan and suppresses its arrival and removal end gates; a launch
     * after which the tracked route was cleared (the provider started the leg but the split
     * restore failed, clearing the store) writes the pre-launch [route] back first through
     * [NavigationStateStore.setIfNull], so the plan is not lost, a concurrently started new
     * route is left in place, and the next attempt can retry the leg. The same leg is retried
     * at most once per [RETRY_BACKOFF_MS] while the positive signal persists, returning
     * [Action.HOLD] during the backoff.
     */
    private suspend fun advance(
        nowMs: Long,
        route: NavigationStateStore.Route,
        current: NavigationStateStore.RouteTarget,
        next: NavigationStateStore.RouteTarget,
    ): Action {
        val last = lastFailedAttempt
        if (last != null && last.startedAtMs == route.startedAtMs && last.nextRouting == next.routingText) {
            if (nowMs - last.atMs in 0 until RETRY_BACKOFF_MS) return Action.HOLD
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
            // A launch that committed the next leg before its split restore failed clears the
            // store; restore the pre-launch plan so the remaining stops are not lost on HOLD.
            // Atomic against a lock-free new-route start, which must not be overwritten.
            state.setIfNull(route)
            Log.w(TAG, "leg advance: next leg not started: ${(outcome as? RouteLaunchOutcome.Failure)?.reason}")
            return Action.HOLD
        }
        lastFailedAttempt = null
        // The remembered near facts belong to the finished leg only.
        nearFactsLatch = null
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
