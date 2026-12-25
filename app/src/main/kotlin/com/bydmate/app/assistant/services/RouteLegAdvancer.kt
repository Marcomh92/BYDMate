package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.parseRouteCoordinates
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
import kotlin.math.abs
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
 * leaving the plan intact. Each leg (its launch stamp and next stop's routing text) is tried at
 * most [MAX_NEXT_LEG_LAUNCH_ATTEMPTS] times; once all attempts failed, the exhausted attempt
 * stays sticky for that leg and further ticks return [Action.NONE], so the watcher's end gates
 * can end the route instead of holding it forever. Residual of that [Action.NONE] return: an
 * arrival maneuver at an intermediate stop of an exhausted `legs` plan ends the plan as `arrived`
 * naming the final destination while intermediate stops remain (the route is not left stuck;
 * the removal gate ends it as `cancelled`). When the failed launch had already
 * cleared the tracked route (the provider started the next leg but the split restore then
 * failed), the pre-launch plan is written back through [NavigationStateStore.setIfNull] so the
 * remaining stops survive for the retry without overwriting a route a concurrent new-route
 * start committed.
 *
 * On advance the next leg is launched through the [RouteLauncherPort] (the same split-aware
 * launch path as any route start), the plan in [NavigationStateStore] moves to the next stop,
 * and one `arrived at <stop>, guiding to <next>` conversation event is queued for the next
 * turn; no proactive speech is started. Because the launch suspends, the store is re-read
 * after it and the commit runs through [NavigationStateStore.replaceIf]: only a state the
 * launch itself left (the unchanged route, the provider's fresh route for the next stop, or
 * the starter's committed plan for it) is advanced, so a newer route started concurrently is
 * never overwritten and no event is emitted for it.
 *
 * A tick holds the shared [RoutePlanLock] for its whole duration and re-reads the tracked route
 * inside the lock: when the plan was cleared or changed since [onWatcherTick]'s route was read
 * (an `add_stop` may have extended it) the tick returns [Action.NONE]. A route running the
 * `native` strategy is owned by Google Maps across its stops and is left alone here.
 */
@Singleton
@Suppress("TooManyFunctions") // one small helper per leg check and launch decision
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
         * watcher's arrival and removal end gates are suppressed for this tick. Once every
         * launch attempt of the leg failed the advancer returns [NONE] instead.
         */
        HOLD,

        /** Guidance disappeared away from the current stop (the driver cancelled): end the plan. */
        END_PLAN,
    }

    /** How far the car is known to be from the current stop. */
    private enum class Proximity { NEAR, FAR, UNKNOWN }

    /** What the next-leg launch gate decides for a tick with a positive leg signal. */
    private enum class LaunchGate { LAUNCH, WAIT, EXHAUSTED }

    private val location = TrackingLocationSource()
    private var lastFailedAttempt: Attempt? = null
    private var nearFactsLatch: NearFacts? = null

    /**
     * One failed (or not yet finished) next-leg launch, remembered so the same leg is not
     * retried on every tick: the leg key ([startedAtMs], [nextRouting] of the next stop) and
     * [attempts] launched for it so far, capped per leg at [MAX_NEXT_LEG_LAUNCH_ATTEMPTS].
     */
    private data class Attempt(
        val startedAtMs: Long,
        val nextRouting: String,
        val atMs: Long,
        val attempts: Int,
    )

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
     * Decides whether a next-leg launch for [route]'s [nextRouting] may start at [nowMs]: once
     * [MAX_NEXT_LEG_LAUNCH_ATTEMPTS] attempts failed for that leg key it stays
     * [LaunchGate.EXHAUSTED] (never retried), inside [RETRY_BACKOFF_MS] of the last attempt it is
     * [LaunchGate.WAIT], otherwise the attempt is counted and [LaunchGate.LAUNCH] is returned.
     */
    private fun beginLaunchAttempt(
        nowMs: Long,
        route: NavigationStateStore.Route,
        nextRouting: String,
    ): LaunchGate {
        val previous = lastFailedAttempt?.takeIf {
            it.startedAtMs == route.startedAtMs && it.nextRouting == nextRouting
        }
        if (previous != null && previous.attempts >= MAX_NEXT_LEG_LAUNCH_ATTEMPTS) return LaunchGate.EXHAUSTED
        if (previous != null && nowMs - previous.atMs in 0 until RETRY_BACKOFF_MS) return LaunchGate.WAIT
        lastFailedAttempt = Attempt(route.startedAtMs, nextRouting, nowMs, (previous?.attempts ?: 0) + 1)
        return LaunchGate.LAUNCH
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
     * [Action.HOLD] during the backoff; after [MAX_NEXT_LEG_LAUNCH_ATTEMPTS] launch attempts the
     * leg is exhausted ([beginLaunchAttempt]) and [Action.NONE] is returned without launching
     * again. A successful launch re-reads the tracked route and commits the advanced plan only
     * when that state is one the launch itself left ([ownLaunchState]); a route started
     * concurrently during the suspended launch is neither overwritten nor reported with an
     * advanced event ([Action.NONE]).
     */
    private suspend fun advance(
        nowMs: Long,
        route: NavigationStateStore.Route,
        current: NavigationStateStore.RouteTarget,
        next: NavigationStateStore.RouteTarget,
    ): Action {
        when (beginLaunchAttempt(nowMs, route, next.routingText)) {
            LaunchGate.EXHAUSTED -> return Action.NONE
            LaunchGate.WAIT -> return Action.HOLD
            LaunchGate.LAUNCH -> Unit
        }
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
        val observed = ownLaunchState(state.current(), route, next, destination)
        if (observed == null) {
            Log.i(TAG, "leg advance: tracked route changed during the next-leg launch, leaving it")
            return Action.NONE
        }
        val remaining = route.remainingStops.drop(1)
        // Adopt the target the launch re-geocoded and anchored on the tracked route (D3.5), so
        // the arrival radius of this leg can see its coordinates; otherwise keep it as planned.
        // A non-precise anchor (town level, unknown) is rejected: the unanchored text target
        // stays, matching the text launch chosen above for a non-precise next target.
        val anchored = observed.takeIf { it != route }?.currentTarget
            ?.takeIf { it.isPreciseTarget() }
        val nextTarget = if (anchored != null && anchored.routingText == next.routingText &&
            anchored.label == next.label
        ) {
            anchored
        } else {
            next
        }
        if (!state.replaceIf(observed, advancedPlan(nowMs, route, observed, nextTarget, remaining))) {
            Log.i(TAG, "leg advance: tracked route changed before the advance commit, leaving it")
            return Action.NONE
        }
        events.emitSafely(
            ConversationEvent.of(
                "arrived at ${oneLine(current.label)}, guiding to ${oneLine(next.label)}",
                atMs = nowMs,
                origin = observed.origin,
            ),
        )
        Log.i(TAG, "leg advance: next leg started, ${remaining.size} stops remain after the new target")
        return Action.ADVANCED
    }

    /**
     * The state the successful next-leg launch for [destination] left from [route], or null
     * when the tracked route changed concurrently and must not be advanced. Accepted states:
     * - [route] itself (a launcher that left the store unchanged);
     * - the provider's fresh route: same provider, a newer launch stamp, no current target and
     *   a destination naming the launched target (its routing text, [next]'s planned routing
     *   text, or coordinates matching [next]'s point);
     * - the starter's committed plan for the launch: a current target that is either the
     *   planned [next] target verbatim or the launch's canonical target ([destination]'s
     *   routing text compared by value — coordinate-formatted for a coordinate launch — and
     *   [destination]'s trimmed label, falling back to that routing text when blank), with an
     *   empty remaining-stop list or exactly the stops after [next].
     */
    private fun ownLaunchState(
        observed: NavigationStateStore.Route?,
        route: NavigationStateStore.Route,
        next: NavigationStateStore.RouteTarget,
        destination: RouteDestination,
    ): NavigationStateStore.Route? {
        if (observed == null) return null
        if (observed == route) return observed
        if (observed.providerId != route.providerId) return null
        if (observed.startedAtMs <= route.startedAtMs) return null
        val target = observed.currentTarget
            ?: return observed.takeIf { isProviderRouteFor(it.destination, next, destination) }
        val launchedRouting = routingText(destination)
        val launchedLabel = destination.label.trim().ifEmpty { launchedRouting }
        val plannedTarget = target.routingText == next.routingText && target.label == next.label
        val committedTarget = target.label == launchedLabel && sameRoutingText(target.routingText, launchedRouting)
        if (!plannedTarget && !committedTarget) return null
        val remaining = observed.remainingStops
        if (remaining.isNotEmpty() && remaining != route.remainingStops.drop(1)) return null
        return observed
    }

    /**
     * True when [observedDestination] names the target launched as [destination]: its canonical
     * routing text, [next]'s planned routing text, or coordinates matching [next]'s point.
     */
    private fun isProviderRouteFor(
        observedDestination: String,
        next: NavigationStateStore.RouteTarget,
        destination: RouteDestination,
    ): Boolean {
        if (sameRoutingText(observedDestination, routingText(destination))) return true
        if (sameRoutingText(observedDestination, next.routingText)) return true
        val lat = next.lat ?: return false
        val lon = next.lon ?: return false
        val parsed = parseRouteCoordinates(observedDestination) ?: return false
        return abs(parsed.first - lat) <= COORDINATE_EPSILON && abs(parsed.second - lon) <= COORDINATE_EPSILON
    }

    /**
     * The plan after the next leg started: [next] is the current target, [remainingAfter] the
     * stops after it (ending with the final destination when that is not [next]). [observed] is
     * the validated state the launch left ([ownLaunchState]): its launch stamp becomes the new
     * leg's stamp when it is a new launch, otherwise [nowMs] is used. The final destination stays,
     * and its coordinates become the route-level destination coordinates only when the final
     * target is precise (D3.5).
     */
    private fun advancedPlan(
        nowMs: Long,
        route: NavigationStateStore.Route,
        observed: NavigationStateStore.Route,
        next: NavigationStateStore.RouteTarget,
        remainingAfter: List<NavigationStateStore.RouteTarget>,
    ): NavigationStateStore.Route {
        val finalTarget = route.remainingStops.lastOrNull()
        val startedAtMs = if (observed != route) observed.startedAtMs else nowMs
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

    internal companion object {
        private const val TAG = "RouteLegAdvancer"
        private const val FACTS_NEAR_TIME_SEC = 60

        /** Minimum wait before retrying a failed next-leg launch while the signal persists. */
        private const val RETRY_BACKOFF_MS = 15_000L

        /**
         * Total next-leg launch attempts per leg (its launch stamp and next stop's routing
         * text) before the leg is exhausted and ticks return [Action.NONE] instead of holding.
         */
        const val MAX_NEXT_LEG_LAUNCH_ATTEMPTS = 3

        private val WHITESPACE = Regex("\\s+")
    }
}

/**
 * Tolerance when comparing routing texts or points parsed as coordinate pairs (`lat,lon`):
 * coordinate formatting rounds to six decimals, so two renderings of one point agree in value
 * while their strings may differ.
 */
internal const val COORDINATE_EPSILON = 1e-5

/**
 * True when [first] and [second] name the same routing text: equal strings, or coordinate
 * texts for the same point within [COORDINATE_EPSILON].
 */
private fun sameRoutingText(first: String, second: String): Boolean {
    if (first == second) return true
    val firstPoint = parseRouteCoordinates(first) ?: return false
    val secondPoint = parseRouteCoordinates(second) ?: return false
    return abs(firstPoint.first - secondPoint.first) <= COORDINATE_EPSILON &&
        abs(firstPoint.second - secondPoint.second) <= COORDINATE_EPSILON
}
