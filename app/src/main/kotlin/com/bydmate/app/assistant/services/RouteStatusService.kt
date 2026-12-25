package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.navdata.guidanceSeenSince
import com.bydmate.app.service.TrackingService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * [RouteStatusPort] over the `navdata` guidance hub and [NavigationStateStore] (Section 4.13).
 *
 * A route is active when the hub reports guidance or route facts, or when the route store holds
 * a live tracked route (INV-327; see [liveForRouteRead]). [current] never throws: an unexpected
 * failure is [PortFailure.FAILED]. A route the app itself started is read regardless of the
 * hub's guidance family ([liveForRouteRead]): another navigator's stale or manual guidance never
 * hides it, and its distance, ETA and maneuver are omitted instead of borrowing that route's
 * numbers.
 *
 * The service also watches the route end in [scope], for the lifetime of the service, and queues
 * `route to <destination> ended: arrived | cancelled` (or `route ended: arrived | cancelled`
 * when the destination is unknown) for the next turn. Navdata silence never
 * ends a route and never reads as `cancelled`, for either lane: Google Maps sends little ongoing
 * navdata and a stationary car gets no location updates. Both lanes end on the same kinds of
 * positive signals, and silently (no event) on the last two:
 * - an app-started route (in [NavigationStateStore]): the car within [ARRIVAL_RADIUS_METERS] of
 *   the destination coordinates (the final destination only; intermediate stops advance through
 *   [RouteLegAdvancer]), the navigation app's arrival maneuver (read after the route started,
 *   only while the hub guides the route's own navigator family), the guidance notification
 *   removed after the route was seen (the hub-level stamp, whichever lane merged the facts), a
 *   new route in the store, the car parked for [PARKED_END_MS] (silent) counted as driving
 *   since the current leg launched, or the four-hour ceiling
 *   ([NavigationStateStore.MAX_ROUTE_AGE_MS]) once the car stands (silent); a `native` plan's
 *   already-passed intermediate stops are dropped from the plan by [NativeStopProgress] (by
 *   proximity, or by the arrival maneuver while the car is not known far; its arrival hold and
 *   remaining intermediate stops suppress the arrival maneuver end gate), a
 *   `legs` plan with pending stops is advanced leg by leg by [RouteLegAdvancer] first (a
 *   [RouteLegAdvancer.Action.HOLD] suppresses the destination-radius, arrival-maneuver and
 *   notification-removal end gates for that tick while the ceiling and parked gates still
 *   apply; a leg whose launch retries are exhausted yields [RouteLegAdvancer.Action.NONE] so
 *   those gates end the route (an arrival maneuver at an intermediate stop then reports the
 *   final destination as `arrived` while stops remain — accepted residual of the NONE return),
 *   and a restored plan whose
 *   navigator's guidance is never confirmed within [AssistantBudgets.RESTORED_ROUTE_CONFIRM_MS]
 *   or a native preview plan that sees no guidance by its preview deadline is cleared silently;
 *   guidance confirmation counts notification-only route facts as well as active guidance
 *   ([guidanceSeenSince]);
 * - a route only navdata reports (the driver started it in a navigation app): the arrival
 *   maneuver ([NavManeuverCodes.GAODE_ARRIVE], `arrived`), the notification removal
 *   (`cancelled`), the parked car (silent) or [NavGuidanceHub.STALE_ROUTE_MS] without any update
 *   (silent). In between, [current] serves the last known destination and arrival clock marked
 *   [ActiveRoute.isStale].
 *
 * The parked state is gear P with speed 0 from a fresh sample of the tracking service's cache; no
 * or an old sample is no information. A route set up while parked is not ended before the car
 * was seen not parked.
 *
 * Plain class: the P3 integration round provides it. Neither [events] nor [scope] has a default,
 * so a forgotten wire is a compile error instead of a silently missing route-end event: [events]
 * is the engine's event-queue sink ([NavigationEventSink.None] only in tests) and [scope] is the
 * application scope the watcher runs in. [location] supplies the current fix for the arrival
 * check; without it the arrival radius is not evaluated. [advancer] moves a `legs` route plan
 * from one stop to the next; null leaves multi-stop plans to the plain end gates. The native
 * passed-stop progress shares the advancer's [RouteLegAdvancer.planLock] (a private lock when
 * there is no advancer) so its plan update is serialized with `add_stop`. [nowMs] is the seam
 * for deterministic tests.
 */
@Suppress("TooManyFunctions", "LargeClass") // one small helper per status field of the active route
class RouteStatusService(
    private val state: NavigationStateStore,
    private val rangeAssessor: RangeAssessor,
    private val events: NavigationEventSink,
    scope: CoroutineScope,
    private val location: CurrentLocationSource? = null,
    private val advancer: RouteLegAdvancer? = null,
) : RouteStatusPort {

    /** Test seam: wall clock for route age, ETA computation and event timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Test seam: whether the car is parked (gear P with speed 0), or null when there is no
     * information (no sample, a sample older than [DRIVE_DATA_MAX_AGE_MS], or no gear reading).
     * Reads the tracking service's cached DiPars snapshot (gear 1 = P); the power state is not
     * trusted, some firmwares report it as 0 while driving.
     */
    internal var carParkedProbe: () -> Boolean? = {
        val data = freshDriveData()
        val gear = data?.gear
        if (gear == null) null else gear == GEAR_PARK && (data.speed ?: 0) == 0
    }

    /** Test seam: true while a fresh cached sample reports a speed above zero. */
    internal var carMovingProbe: () -> Boolean = { (freshDriveData()?.speed ?: 0) > 0 }

    /** The cached DiPars sample, or null when there is none or it is older than [DRIVE_DATA_MAX_AGE_MS]. */
    private fun freshDriveData(): DiParsData? {
        val data = TrackingService.lastData.value ?: return null
        val ageMs = nowMs() - TrackingService.lastDataAtMs
        return data.takeIf { ageMs <= DRIVE_DATA_MAX_AGE_MS }
    }

    private var routeActive = false
    private var destination: String? = null

    /** The app-started route the watcher follows, or null when there is none. */
    private var watched: NavigationStateStore.Route? = null

    /**
     * Launch stamp of the followed route: hub facts merged before it predate the route and never
     * count as its notification seen, so a previous same-family route's removal cannot end a
     * freshly registered route.
     */
    private var trackedSinceMs = 0L

    /** Parked-end tracking of the followed route: set once the car was seen not parked, and when the current parking began. */
    private var hasDrivenSinceRouteStart = false
    private var parkedSinceMs = 0L

    /** The launch stamp of the tracked route the driver replaced in Google Maps (0 none), and when seen. */
    private var replacedRouteStampMs = 0L
    private var replacedSeenMs = 0L

    /** Set when an app-started route ended, so the hub's leftover guidance of it is not followed again. */
    private var suppressNavdataRoute = false

    /**
     * The lock guarding tracked-plan mutations: the advancer's shared [RouteLegAdvancer.planLock]
     * (the DI singleton, also held by `add_stop`) or a private lock when there is no advancer.
     */
    private val planLock: RoutePlanLock = advancer?.planLock ?: RoutePlanLock()

    /** Drops intermediate stops a `native` plan already passed from the tracked plan (F2). */
    private val nativeProgress = NativeStopProgress(location)

    init {
        scope.launch { watchLoop() }
    }

    @Suppress("TooGenericExceptionCaught") // a failed status read is reported as a typed failure
    override suspend fun current(): RouteStatusOutcome = try {
        readRouteStatus()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "route status failed: ${error.javaClass.simpleName}")
        RouteStatusOutcome.Failure(PortFailure.FAILED)
    }

    private suspend fun readRouteStatus(): RouteStatusOutcome {
        val now = nowMs()
        val hub = NavGuidanceHub.snapshot(now)
        val facts = hub.routeFacts
        val hubFamily = NavGuidanceHub.activeFamily()
        val tracked = state.current().liveForRouteRead(hubFamily)
        if (tracked != null && belongsToOtherNavigator(hubFamily, tracked)) {
            // The hub reports another navigator's guidance; only the app-started route is ours.
            return RouteStatusOutcome.Active(activeRoute(now, NavGuidanceHub.Snapshot(), NavRouteFacts(), tracked))
        }
        if (!isRouteActive(hub, facts, tracked)) return staleRoute(now) ?: RouteStatusOutcome.None
        val route = activeRoute(now, hub, facts, tracked)
        val isHubSilent = !hub.active && !facts.hasData
        if (tracked != null && isHubSilent) return RouteStatusOutcome.Active(withStaleEta(now, tracked, route))
        return RouteStatusOutcome.Active(route)
    }

    /**
     * Marks the app-started [route] stale and adds the arrival clock of the tracked route's own
     * navigator's last report, when there is one and it was seen at or after the route started:
     * the hub went silent, so nothing else is current. When that report [replaces] the tracked
     * route, its destination is reported instead of the plan's.
     */
    private fun withStaleEta(now: Long, tracked: NavigationStateStore.Route, route: ActiveRoute): ActiveRoute {
        val reported = NavGuidanceHub.reportedRoute(now)?.takeIf { it.isStale } ?: return route
        if (reported.family != tracked.guidanceFamily()) return route
        if (NavGuidanceHub.routeLastSeenMs(reported.family) < tracked.startedAtMs) return route
        val eta = reported.facts.arrivalTime.trim().takeIf { it.isNotEmpty() }
        if (!reported.facts.replaces(tracked)) return route.copy(eta = eta, isStale = true)
        val resolution = resolveRouteDestination(null, reported.facts.destination)
        return ActiveRoute(
            destination = resolution.label,
            destinationReason = resolution.reason,
            eta = eta,
            isStale = true,
        )
    }

    /**
     * The last known route of a navigator whose live data expired, marked [ActiveRoute.isStale].
     * Only its destination and arrival clock are kept: the remaining time and distance of an old
     * sample would read as current.
     */
    private fun staleRoute(now: Long): RouteStatusOutcome? {
        val reported = NavGuidanceHub.reportedRoute(now)?.takeIf { it.isStale } ?: return null
        val facts = reported.facts
        val resolution = resolveRouteDestination(null, facts.destination)
        return RouteStatusOutcome.Active(
            ActiveRoute(
                destination = resolution.label,
                destinationReason = resolution.reason,
                eta = facts.arrivalTime.trim().takeIf { it.isNotEmpty() },
                isStale = true,
            ),
        )
    }

    /** True when the hub's guidance family names a different navigator than [route]. */
    private fun belongsToOtherNavigator(
        hubFamily: NavGuidanceHub.GuidanceFamily?,
        route: NavigationStateStore.Route,
    ): Boolean = hubFamily != null && route.guidanceFamily() != hubFamily

    private fun isRouteActive(
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
        tracked: NavigationStateStore.Route?,
    ): Boolean = hub.active || facts.hasData || tracked != null

    private suspend fun activeRoute(
        now: Long,
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
        tracked: NavigationStateStore.Route?,
    ): ActiveRoute {
        val remainingKm = remainingDistanceKm(hub, facts)
        val remainingSec = remainingTimeSec(hub, facts)
        val verdict = rangeVerdict(remainingKm)
        val planned = tracked?.takeUnless { facts.replaces(it) }
        val resolution = resolveRouteDestination(planned?.destination, facts.destination)
        val currentTarget = cleanDestinationLabel(planned?.currentTarget?.label)
        // The navigator may name another destination than the tracked one; then its place is unknown.
        val located = planned?.takeIf { cleanDestinationLabel(it.destination) == resolution.label }
        return ActiveRoute(
            destination = resolution.label,
            destinationReason = resolution.reason,
            eta = arrivalEta(now, facts, remainingSec),
            remainingMin = remainingMinutes(remainingSec),
            remainingKm = remainingKm,
            nextManeuver = nextManeuver(hub),
            stops = planStops(planned),
            arrivalBatteryPct = verdict?.arrivalBatteryPct,
            rangeOk = verdict?.enough,
            currentTarget = currentTarget,
            etaScope = ETA_SCOPE_NEXT_STOP.takeIf {
                currentTarget != null && currentTarget != resolution.label
            },
            destinationLat = located?.destinationLat,
            destinationLon = located?.destinationLon,
            destinationQuery = located?.destinationQuery,
        )
    }

    /**
     * The remaining stops of [tracked]'s route plan after the current target (ending with the
     * final destination); empty for a single-destination plan, and the legacy `waypoints` for a
     * route without a plan. The current target is reported separately as
     * `ActiveRoute.currentTarget`, never repeated in `stops`. Labels that are blank or look like
     * coordinates are dropped.
     */
    private fun planStops(tracked: NavigationStateStore.Route?): List<String> {
        val route = tracked ?: return emptyList()
        val stops = if (route.currentTarget != null) {
            route.remainingStops.map { it.label }
        } else {
            route.waypoints
        }
        return stops.mapNotNull { cleanDestinationLabel(it) }
    }

    /** Remaining distance reported by navdata: live guidance first, route facts second; null when unknown. */
    private fun remainingDistanceKm(hub: NavGuidanceHub.Snapshot, facts: NavRouteFacts): Double? {
        val meters = when {
            hub.active && hub.totalDistMeters > 0 -> hub.totalDistMeters
            facts.remainingDistanceMeters > 0 -> facts.remainingDistanceMeters
            else -> return null
        }
        return round1(meters / 1000.0)
    }

    /** Remaining driving time in seconds: route facts first, the live guidance ETA second; null when unknown. */
    private fun remainingTimeSec(hub: NavGuidanceHub.Snapshot, facts: NavRouteFacts): Int? {
        if (facts.remainingTimeSec > 0) return facts.remainingTimeSec
        if (!hub.active) return null
        return hub.etaSeconds.takeIf { it > 0 }
    }

    /** Arrival clock from route facts when they carry one, else computed from [remainingSec] at [now]. */
    private fun arrivalEta(now: Long, facts: NavRouteFacts, remainingSec: Int?): String? {
        facts.arrivalTime.trim().takeIf { it.isNotEmpty() }?.let { return it }
        if (remainingSec == null) return null
        return Instant.ofEpochMilli(now + remainingSec * 1000L).atZone(ZoneId.systemDefault()).format(ETA_FORMAT)
    }

    private fun remainingMinutes(remainingSec: Int?): Int? =
        remainingSec?.let { (it / 60.0).roundToInt().coerceAtLeast(1) }

    private fun nextManeuver(hub: NavGuidanceHub.Snapshot): String? =
        if (hub.active) maneuverInstruction(hub.maneuverGaode) else null

    /** Range verdict for the remaining distance; null when the distance is unknown or the car has no data. */
    private suspend fun rangeVerdict(remainingKm: Double?): RangeAssessor.RangeVerdict? {
        if (remainingKm == null || remainingKm <= 0.0) return null
        return assessRange(remainingKm)
    }

    @Suppress("TooGenericExceptionCaught") // a failed assessment leaves the range fields null
    private suspend fun assessRange(remainingKm: Double): RangeAssessor.RangeVerdict? = try {
        rangeAssessor.forDistance(remainingKm)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "range assessment failed: ${error.javaClass.simpleName}")
        null
    }

    @Suppress("TooGenericExceptionCaught") // one failing watch tick is logged; the watcher keeps running
    private suspend fun watchLoop() {
        while (true) {
            delay(WATCH_INTERVAL_MS)
            try {
                watchTick()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "route watch failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun watchTick() {
        val now = nowMs()
        val hub = NavGuidanceHub.snapshot(now)
        val facts = hub.routeFacts
        val hubFamily = NavGuidanceHub.activeFamily()
        val watchedNow = watchTrackedRoute(now, hub, hubFamily)
        // A tick that advanced the plan keeps the advanced route tracked (state.current() is not
        // null), so navdata must not be re-evaluated over it; an ended or absent route falls
        // through to the navdata lane as before.
        if (watchedNow == null && state.current() == null) watchNavdataRoute(now, hub, facts)
    }

    /**
     * Follows the app-started route in [NavigationStateStore] and ends it only on a positive
     * signal: arrival within [ARRIVAL_RADIUS_METERS] of the final destination coordinates (no
     * intermediate stops left), the navigation app's arrival maneuver (read after the route
     * started) while the hub guides the route's own navigator family ([hubFamily]), the
     * guidance notification removed after the route was seen, a new route in the store, the car
     * parked for [PARKED_END_MS] (silent) after driving since the current leg launched, or the
     * four-hour ceiling once the car stands (silent). Navdata silence and another navigator's
     * guidance leave it running.
     *
     * A route the driver replaced in Google Maps ([replaces]) stops acting at once: no leg launch,
     * stop progress or end gate runs for it, and after [REPLACED_ROUTE_GRACE_MS] it ends as
     * cancelled ([endIfStillReplaced]) and the navdata lane follows the new route.
     *
     * A restored plan is kept only when its navigator's guidance evidence (active guidance or
     * route facts) is seen within [AssistantBudgets.RESTORED_ROUTE_CONFIRM_MS] of the restore
     * stamp, and a native preview plan only until its preview deadline without guidance;
     * whichever expires is cleared silently first. A `native` plan's passed intermediate stops
     * are then popped by [NativeStopProgress] under [planLock] (by proximity or by the arrival
     * maneuver; its arrival hold, or intermediate stops still pending on a native plan, keep the
     * arrival end gate from ending the route). A `legs` plan with stops left
     * is then handed to [advancer]: a next leg being launched
     * ([RouteLegAdvancer.Action.ADVANCED]) ends this tick without end gates and re-bases
     * [watched] under [planLock] to the committed advanced plan (or the `add_stop`
     * append/relaunch that already extended it), restarting the route timers when the launch
     * stamp moved; a driver cancellation far from the stop
     * ([RouteLegAdvancer.Action.END_PLAN]) ends the plan as
     * cancelled, and [RouteLegAdvancer.Action.HOLD] suppresses the destination-radius,
     * arrival-maneuver and notification-removal end gates for this tick while the ceiling and
     * parked gates still apply.
     *
     * Plan writes in a tick are serialized by [planLock] and run only after re-reading
     * [NavigationStateStore.current] under that lock: the restore/preview confirmation write or
     * expiry clear ([confirmTrackedPlan]), the passed-stop update ([progressNativeStops]), the
     * leg-advance decision and commit ([RouteLegAdvancer]), the `END_PLAN` end and the end
     * gates. A tick whose snapshot was cleared or replaced while it waited for the lock (a
     * concurrent `add_stop`, or a manual start that replaced it) aborts without emitting an end
     * event and without running the end gates on the stale plan; [watched] keeps the last state
     * committed under the lock (the snapshot itself, the route a passed-stop pop re-based it
     * to, or the advanced plan an ADVANCED tick re-based it to) and the next tick reads the new
     * plan.
     *
     * @return the tracked route still being followed, or null when there is none, the route was
     * replaced or ended, or the snapshot was superseded while waiting for [planLock].
     */
    @Suppress("CyclomaticComplexMethod") // one linear tick: every step may end or replace the route
    private suspend fun watchTrackedRoute(
        now: Long,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): NavigationStateStore.Route? {
        val stored = state.current()
        val previous = watched
        if (previous != null && !sameRoute(previous, stored)) {
            endReplacedRoute(now, previous, stored)
        }
        var current = stored ?: return null
        if (watched == null) {
            suppressNavdataRoute = true
            resetNavdataRoute()
            trackedSinceMs = current.startedAtMs
            resetParkedTracking()
            Log.i(TAG, "tracked route registered for the end watcher")
        } else if (watched?.startedAtMs != current.startedAtMs) {
            // A continuation whose launch stamp moved (new leg, add-stop relaunch): timers restart.
            trackedSinceMs = current.startedAtMs
            resetParkedTracking()
        }
        if (isReplacedByDriver(now, current, hub)) return endIfStillReplaced(now, current)
        current = confirmTrackedPlan(now, current, hub, hubFamily) ?: return null
        val progress = progressNativeStops(current, hub, hubFamily) ?: return null
        current = progress.route
        val action = advancer?.onWatcherTick(now, current, hub, hubFamily) ?: RouteLegAdvancer.Action.NONE
        when (action) {
            RouteLegAdvancer.Action.ADVANCED -> {
                reBaseAfterAdvance(current)
                return null
            }
            RouteLegAdvancer.Action.END_PLAN -> {
                planLock.mutex.withLock {
                    if (state.current() != current) return@withLock
                    Log.i(TAG, "route end gate: guidance removed far from the intermediate stop")
                    endTrackedRoute(now, current, arrived = false)
                }
                return null
            }
            RouteLegAdvancer.Action.NONE, RouteLegAdvancer.Action.HOLD -> Unit
        }
        val hold = gateHold(action, current, progress.holdArrivalGate)
        return planLock.mutex.withLock {
            if (state.current() != current) return@withLock null
            // Keep the watched snapshot current so a label commit, stop reissue or passed stop is a continuation.
            watched = current
            watchEndGates(now, current, hub, hubFamily, hold)
        }
    }

    /** Latches that the facts [replaces] the Google [route]; the latch lasts as long as its launch stamp. */
    private fun isReplacedByDriver(
        now: Long,
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
    ): Boolean {
        if (replacedRouteStampMs == route.startedAtMs) return true
        if (route.guidanceFamily() != NavGuidanceHub.GuidanceFamily.GOOGLE) return false
        if (!hub.routeFacts.replaces(route)) return false
        replacedRouteStampMs = route.startedAtMs
        replacedSeenMs = now
        return true
    }

    /**
     * Ends a replaced [route] as cancelled once [REPLACED_ROUTE_GRACE_MS] passed with it still in
     * the store: the app's own `native` launch presses Start before it records its new plan. The
     * hub's route stays, as it is the new one. Returns [route] while it waits, else null.
     */
    private suspend fun endIfStillReplaced(
        now: Long,
        route: NavigationStateStore.Route,
    ): NavigationStateStore.Route? = planLock.mutex.withLock {
        if (state.current() != route) return@withLock null
        watched = route
        if (now - replacedSeenMs < REPLACED_ROUTE_GRACE_MS) return@withLock route
        Log.i(TAG, "route end gate: the driver started another route in Google Maps")
        watched = null
        trackedSinceMs = 0L
        replacedRouteStampMs = 0L
        suppressNavdataRoute = false
        resetNavdataRoute()
        state.clear()
        emitEnded(now, cleanDestinationLabel(route.destination), arrived = false, route.origin)
        null
    }

    /**
     * The positive end gates this tick skips: a [RouteLegAdvancer.Action.HOLD] holds them all;
     * a native plan holds the arrival maneuver gate while intermediate stops remain or its
     * [NativeStopProgress] arrival hold is exposed by an arrival maneuver. That hold clears on a
     * non-arrival tick once an arrival exposed it, when the route launch stamp changes, when the
     * route leaves a confirmed native plan, or at the final destination with unknown coordinates
     * once the continuously refreshed arrival has outlived
     * [NavGuidanceHub.MANEUVER_TIMEOUT_MS] since it latched. An unexposed hold from a proximity
     * pop keeps the gate unexposed across non-arrival ticks until an arrival appears.
     */
    private fun gateHold(
        action: RouteLegAdvancer.Action,
        route: NavigationStateStore.Route,
        nativeArrivalHold: Boolean,
    ): EndGateHold = EndGateHold(
        positive = action == RouteLegAdvancer.Action.HOLD,
        arrival = nativeArrivalHold || hasPendingNativeIntermediates(route),
    )

    /**
     * Re-bases [watched] under [planLock] to the plan [RouteLegAdvancer] committed on an
     * ADVANCED tick, or to an `add_stop` append/relaunch that already extended that plan; a
     * concurrent `add_stop` after the advance then reads as the same continuing route on the
     * next tick instead of a replaced route with a spurious cancelled event (the BUG-037
     * native-pop re-base shape). The route timers restart when the advanced launch stamp moved,
     * as the next tick's stamp check would have done. A store cleared or replaced concurrently
     * is left to the next tick: the existing clear or replacement end handling when [watched]
     * is already set, or a fresh registration without a cancelled event on the route's first
     * tick ([watched] still null).
     */
    private suspend fun reBaseAfterAdvance(route: NavigationStateStore.Route) {
        planLock.mutex.withLock {
            val stored = state.current() ?: return@withLock
            if (!isAdvancedContinuation(route, stored)) return@withLock
            if (watched?.startedAtMs != stored.startedAtMs) {
                trackedSinceMs = stored.startedAtMs
                resetParkedTracking()
            }
            watched = stored
        }
    }

    /**
     * Drops one intermediate stop a `native` plan already passed from the tracked route (F2),
     * under [planLock] so the read-modify-write is serialized with `add_stop`.
     *
     * A pop re-bases the watcher's followed route [watched] to the popped plan under the same
     * lock, so a concurrent `add_stop` append landing after the pop (which makes a later step of
     * this tick abort) still reads as the same continuing route on the next tick instead of a
     * replaced route (BUG-037).
     *
     * @return this tick's [NativeStopProgress.Result] (the route to follow and whether its
     * arrival hold suppresses the arrival end gate), or null when the stored plan is gone or was
     * changed since [route] was read, so the caller must abort the tick instead of evaluating
     * end gates on a stale snapshot.
     */
    private suspend fun progressNativeStops(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): NativeStopProgress.Result? =
        planLock.mutex.withLock {
            val stored = state.current()
            if (stored != route) return@withLock null
            val result = nativeProgress.onTick(stored, hub, hubFamily)
            if (result.route == stored) return@withLock result
            state.set(result.route)
            // The pop commit and the re-base are one lock section, so a concurrent add_stop
            // builds on the popped plan and the next tick compares against the popped route
            // instead of the pre-pop one (BUG-037).
            watched = result.route
            Log.i(TAG, "native plan: passed an intermediate stop, the next stop is now current")
            result
        }

    /** Ends [previous] when a different route replaced it, or forgets it when the launcher cleared it. */
    private fun endReplacedRoute(
        now: Long,
        previous: NavigationStateStore.Route,
        stored: NavigationStateStore.Route?,
    ) {
        watched = null
        if (stored != null) {
            Log.i(TAG, "route end gate: a new route replaced the tracked route")
            endTrackedRoute(now, previous, arrived = false)
        } else {
            Log.i(TAG, "route end gate: tracked route was cleared by its launcher")
            suppressNavdataRoute = true
            trackedSinceMs = 0L
        }
    }

    /**
     * Runs [watchPlanConfirmation] under [planLock] after re-reading [NavigationStateStore.current]:
     * returns null, aborting the tick, when the tracked plan was cleared or changed since
     * [route] was read, so a confirmation write or an expiry clear never touches a concurrent
     * `add_stop` plan.
     */
    private suspend fun confirmTrackedPlan(
        now: Long,
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): NavigationStateStore.Route? = planLock.mutex.withLock {
        if (state.current() != route) return@withLock null
        watchPlanConfirmation(now, route, hub, hubFamily)
    }

    /**
     * Applies the restore and preview confirmation windows to [route] (D4.1, D2.4): a restored
     * plan is kept only once its navigator's guidance evidence (active guidance or route facts,
     * [guidanceSeenSince]) is seen within [AssistantBudgets.RESTORED_ROUTE_CONFIRM_MS] of its
     * restore stamp (the stamp is then cleared so the plan behaves as an ordinary tracked
     * route), and a native preview plan is kept only once such guidance evidence appears or
     * until its preview deadline passes. A plan that expires is cleared silently through
     * [endTrackedRoute] and null is returned. Callers hold [planLock] and have verified [route]
     * is the current tracked plan ([confirmTrackedPlan]).
     */
    private fun watchPlanConfirmation(
        now: Long,
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): NavigationStateStore.Route? {
        var current = route
        val restoredAt = current.restoredAtMs
        if (restoredAt != null) {
            if (hub.guidanceSeenSince(current.guidanceFamily(), hubFamily, restoredAt)) {
                current = current.copy(restoredAtMs = null)
                state.set(current)
                Log.i(TAG, "restored route confirmed by its navigator's guidance")
            } else if (now - restoredAt >= AssistantBudgets.RESTORED_ROUTE_CONFIRM_MS) {
                Log.i(TAG, "route end gate: restored route not confirmed in time, cleared")
                endTrackedRoute(now, current, arrived = false, isSilent = true)
                return null
            }
        }
        val previewDeadline = current.previewDeadlineMs
        if (previewDeadline != null) {
            if (hub.guidanceSeenSince(current.guidanceFamily(), hubFamily, current.startedAtMs)) {
                current = current.copy(previewDeadlineMs = null)
                state.set(current)
                Log.i(TAG, "native preview confirmed by guidance")
            } else if (now >= previewDeadline) {
                Log.i(TAG, "route end gate: preview plan expired without guidance, cleared")
                endTrackedRoute(now, current, arrived = false, isSilent = true)
                return null
            }
        }
        return current
    }

    /**
     * The plain end gates of a tracked route; null when one of them ended the route.
     * [hold.positive] is true for a [RouteLegAdvancer.Action.HOLD] tick: the destination-radius,
     * arrival-maneuver and notification-removal gates are skipped then. [hold.arrival] skips only
     * the arrival maneuver gate, so an intermediate arrival of a `native` plan does not end the
     * route while stops remain or its arrival hold is latched. The ceiling and parked gates
     * always apply.
     */
    private fun watchEndGates(
        now: Long,
        current: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
        hold: EndGateHold,
    ): NavigationStateStore.Route? = when {
        isPastCeilingAndStanding(now, current) -> {
            Log.i(TAG, "route end gate: four-hour ceiling reached, car not moving")
            endTrackedRoute(now, current, arrived = false, isSilent = true)
            null
        }
        !hold.positive && isArrivedAtDestination(current) -> {
            Log.i(TAG, "route end gate: car within ${ARRIVAL_RADIUS_METERS.toInt()} m of the destination")
            endTrackedRoute(now, current, arrived = true)
            null
        }
        !hold.positive && !hold.arrival && isArrivalManeuverOf(current, hub, hubFamily) -> {
            Log.i(TAG, "route end gate: arrival maneuver seen")
            endTrackedRoute(now, current, arrived = true)
            null
        }
        !hold.positive && isNotificationRemoved(now, current.guidanceFamily(), sinceMs = trackedSinceMs) -> {
            Log.i(TAG, "route end gate: guidance notification removed after the route was seen")
            endTrackedRoute(now, current, arrived = false)
            null
        }
        isParkedLongEnough(now) -> {
            Log.i(TAG, "route end gate: car parked for ${PARKED_END_MS / 60_000L} min")
            endTrackedRoute(now, current, arrived = false, isSilent = true)
            null
        }
        else -> current
    }

    /** True when [route] is a Google Maps `native` plan with intermediate stops still to drive to. */
    private fun hasPendingNativeIntermediates(route: NavigationStateStore.Route): Boolean =
        route.providerId == GoogleMapsNavigationProvider.ID &&
            route.strategy == GoogleMultistopMode.NATIVE &&
            route.remainingStops.isNotEmpty()

    /** True when [route] outlived [NavigationStateStore.MAX_ROUTE_AGE_MS] and the car is not moving. */
    private fun isPastCeilingAndStanding(now: Long, route: NavigationStateStore.Route): Boolean =
        now - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS && !carMovingProbe()

    /**
     * True when the hub is actively guiding [route]'s own navigator family at an arrival maneuver
     * that was read after the route started, so the previous trip's arrival (the hub keeps a
     * maneuver for 30 s) cannot end a freshly started route. Applies to a `legs` plan with stops
     * left only after an exhausted next-leg launch returned [RouteLegAdvancer.Action.NONE]
     * (accepted residual: the end event then names the final destination while intermediate
     * stops remain).
     */
    private fun isArrivalManeuverOf(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Boolean = hub.active && hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE &&
        hub.maneuverGaodeMs >= route.startedAtMs && hubFamily == route.guidanceFamily()

    /**
     * True when [family]'s guidance notification was removed after the route evidence the hub last
     * saw and no newer evidence arrived for [REMOVAL_GRACE_MS], which covers a notification that
     * is removed and posted again. Evidence older than [sinceMs] predates the followed route, so
     * an earlier route's removal cannot end it. The stamp is hub-level
     * ([NavGuidanceHub.noteNotificationRemoved]) and does not depend on which lane merged the facts.
     */
    private fun isNotificationRemoved(now: Long, family: NavGuidanceHub.GuidanceFamily, sinceMs: Long): Boolean {
        val seenMs = NavGuidanceHub.routeLastSeenMs(family)
        if (seenMs <= 0L || seenMs < sinceMs) return false
        val removedMs = NavGuidanceHub.notificationRemovedAtMs(family)
        return removedMs > seenMs && now - removedMs >= REMOVAL_GRACE_MS
    }

    /**
     * True once the car has stood parked ([carParkedProbe]) for [PARKED_END_MS] after having been
     * seen not parked since the route started, so a route set up in the parking spot is not ended
     * before the drive begins. A null probe means no information and leaves the timers untouched;
     * ending still needs a fresh parked sample once the time has passed.
     */
    private fun isParkedLongEnough(now: Long): Boolean {
        val isParked = carParkedProbe()
        if (isParked == null) return false
        if (!isParked) {
            hasDrivenSinceRouteStart = true
            parkedSinceMs = 0L
            return false
        }
        if (!hasDrivenSinceRouteStart) return false
        if (parkedSinceMs == 0L) parkedSinceMs = now
        return now - parkedSinceMs >= PARKED_END_MS
    }

    private fun resetParkedTracking() {
        hasDrivenSinceRouteStart = false
        parkedSinceMs = 0L
    }

    /**
     * True when the current fix is within [ARRIVAL_RADIUS_METERS] of the tracked final
     * destination and no intermediate stop is left; a `legs` plan's stops advance through
     * [RouteLegAdvancer] instead, so its arrival gate waits for the final destination. A
     * `native` plan's remaining stops are driven by Maps itself and its destination
     * coordinates are the final destination's, so the gate applies.
     */
    private fun isArrivedAtDestination(route: NavigationStateStore.Route): Boolean {
        if (route.strategy == GoogleMultistopMode.LEGS && route.remainingStops.isNotEmpty()) return false
        val lat = route.destinationLat ?: return false
        val lon = route.destinationLon ?: return false
        val here = location?.current() ?: return false
        return PlaceGeometry.distanceMeters(here.lat, here.lon, lat, lon) <= ARRIVAL_RADIUS_METERS
    }

    /**
     * Whether [other] continues the route [route] the watcher follows. A launch stamp still
     * equal is the same launch, whose destination the launcher may still be rewriting from the
     * provider's routing text to the human label and whose plan it may be recording for the same
     * launch; a later stamp is an `add_stop` reissue for the same destination place, or a plan
     * changing leg or stop for the same final destination (a next leg launched by
     * [RouteLegAdvancer], an appended stop before the final destination, or a relaunch when
     * heading to the final destination), or a new route.
     */
    private fun sameRoute(route: NavigationStateStore.Route, other: NavigationStateStore.Route?): Boolean {
        if (other == null || other.providerId != route.providerId) return false
        if (other.startedAtMs == route.startedAtMs) {
            return other.waypoints == route.waypoints ||
                isLaunchCommit(route, other) ||
                isPlanContinuation(route, other)
        }
        return isStopReissue(route, other) || isPlanContinuation(route, other)
    }

    /**
     * True when [other] is the plan an ADVANCED tick committed for [route] (the next planned
     * stop is now [other]'s current target and the queue moved on by one), possibly extended by
     * a concurrent `add_stop`: stops appended before the same final destination, or, when the
     * advance drove onto the final destination, a relaunch to a new stop that keeps the final
     * destination as the last remaining stop. Stops are compared by routing text and label (the
     * [isLegAdvance] identity), so a next stop the advance re-anchored with coordinates still
     * matches.
     */
    private fun isAdvancedContinuation(
        route: NavigationStateStore.Route,
        other: NavigationStateStore.Route,
    ): Boolean {
        if (other.providerId != route.providerId || !sameDestination(route, other)) return false
        val next = route.remainingStops.firstOrNull() ?: return false
        val afterNext = route.remainingStops.drop(1)
        val target = other.currentTarget ?: return false
        if (target.routingText == next.routingText && target.label == next.label) {
            return isAdvancedQueue(afterNext, other.remainingStops)
        }
        val last = other.remainingStops.lastOrNull() ?: return false
        return afterNext.isEmpty() &&
            last.routingText == next.routingText && last.label == next.label
    }

    /**
     * True when [remaining] is the queue [afterNext] the advance left, or that queue with more
     * stops inserted before the same final destination (`appendGoogleStop` keeps the final
     * destination last and the earlier stops in order).
     */
    private fun isAdvancedQueue(
        afterNext: List<NavigationStateStore.RouteTarget>,
        remaining: List<NavigationStateStore.RouteTarget>,
    ): Boolean {
        if (afterNext.isEmpty()) return remaining.isEmpty()
        if (remaining.lastOrNull() != afterNext.last()) return false
        return remaining.take(afterNext.size - 1) == afterNext.dropLast(1)
    }

    /**
     * True when [other] is the same launch's plan commit: one side is the provider's stored
     * routing text (no plan yet) and the other is the plan the launcher recorded for that same
     * launch, whose current target carries that routing text.
     */
    private fun isLaunchCommit(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (route.currentTarget != null && other.currentTarget != null) return false
        val plain = if (route.currentTarget == null) route else other
        val plan = if (route.currentTarget == null) other else route
        val target = plan.currentTarget ?: return false
        return plain.destination == target.routingText && plain.waypoints.isEmpty()
    }

    /**
     * True when [other] is a continuation of [route]'s route plan for the same final
     * destination: the same stop queue, the next leg (the queue without its current target), a
     * stop appended before the final destination, or a relaunch to a new stop when [route] was
     * already heading to the final destination.
     */
    private fun isPlanContinuation(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (other.currentTarget == null) return isInFlightStopRelaunch(route, other)
        if (!sameDestination(route, other)) return false
        if (route.currentTarget == null) return isStopRelaunch(route, other)
        val sameQueue = route.currentTarget == other.currentTarget &&
            route.remainingStops == other.remainingStops
        return sameQueue ||
            isLegAdvance(route, other) ||
            isStopAppend(route, other) ||
            isStopRelaunch(route, other)
    }

    /**
     * True when [other] is the provider's intermediate fresh route written while a Google stop
     * relaunch is still committing its plan (the few non-suspending statements between
     * `provider.execute` and the plan commit): [route] is a Google plan heading to its final
     * destination and [other] is a fresh, unplanned route with a new stamp to the stop's
     * routing text. A legacy route (no current target) keeps route-replacement semantics.
     */
    private fun isInFlightStopRelaunch(
        route: NavigationStateStore.Route,
        other: NavigationStateStore.Route,
    ): Boolean {
        if (other.providerId != GoogleMapsNavigationProvider.ID || other.currentTarget != null) return false
        if (route.providerId != other.providerId || route.currentTarget == null) return false
        if (route.remainingStops.isNotEmpty() || other.startedAtMs <= route.startedAtMs) return false
        if (other.waypoints.isNotEmpty()) return false
        return other.destination != route.destination
    }

    /**
     * True when [other]'s current target is [route]'s next stop and the stops after it match.
     * The stop matches by routing text and label (the identity [RouteLegAdvancer] adopts when
     * it keeps a re-geocoded anchor), so an anchored text stop still counts as the same leg.
     */
    private fun isLegAdvance(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        val next = route.remainingStops.firstOrNull() ?: return false
        val target = other.currentTarget ?: return false
        if (target.routingText != next.routingText || target.label != next.label) return false
        return route.remainingStops.drop(1) == other.remainingStops
    }

    /** True when [other] inserted one stop before the final destination, keeping target and earlier stops. */
    private fun isStopAppend(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (other.currentTarget != route.currentTarget || route.remainingStops.isEmpty()) return false
        if (other.remainingStops.size != route.remainingStops.size + 1) return false
        return other.remainingStops.last() == route.remainingStops.last() &&
            other.remainingStops.dropLast(2) == route.remainingStops.dropLast(1)
    }

    /** True when [route] headed to the final destination and [other] guides to a new stop before it. */
    private fun isStopRelaunch(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (route.remainingStops.isNotEmpty()) return false
        val final = route.currentTarget
        if (final != null) return other.remainingStops == listOf(final)
        // Legacy route heading to its final destination: the new stop first, then the same final.
        return other.remainingStops.size == 1 && other.remainingStops[0].label == route.destination
    }

    /**
     * True when [other] is a reissue of [route] for the same destination place: the provider
     * re-issued the route (a new start stamp) with [route]'s stops plus the new ones, or - when
     * Google dropped stops that did not fit its route link - with a prefix of them, so one stop
     * list is a prefix of the other.
     */
    private fun isStopReissue(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (!sameDestination(route, other)) return false
        return isPrefix(route.waypoints, other.waypoints) || isPrefix(other.waypoints, route.waypoints)
    }

    private fun isPrefix(shorter: List<String>, longer: List<String>): Boolean =
        shorter.size <= longer.size && longer.take(shorter.size) == shorter

    /**
     * True when both routes name the same destination place: the same text, or the coordinate
     * routing text of the other route's stored coordinates (a reissue passes coordinates).
     */
    private fun sameDestination(route: NavigationStateStore.Route, other: NavigationStateStore.Route): Boolean {
        if (other.destination == route.destination || other.destination == route.destinationQuery) return true
        return isCoordinateRoutingTextOf(other.destination, route) ||
            isCoordinateRoutingTextOf(route.destination, other)
    }

    private fun isCoordinateRoutingTextOf(text: String, route: NavigationStateStore.Route): Boolean {
        val parsed = parseRouteCoordinates(text) ?: return false
        val lat = route.destinationLat ?: return false
        val lon = route.destinationLon ?: return false
        return abs(parsed.first - lat) <= COORDINATE_EPSILON && abs(parsed.second - lon) <= COORDINATE_EPSILON
    }

    /** Ends the followed app-started route; a [isSilent] end clears it without telling the model. */
    private fun endTrackedRoute(
        now: Long,
        route: NavigationStateStore.Route,
        arrived: Boolean,
        isSilent: Boolean = false,
    ) {
        watched = null
        trackedSinceMs = 0L
        suppressNavdataRoute = true
        resetNavdataRoute()
        NavGuidanceHub.forgetRoute(now)
        if (sameRoute(route, state.current())) state.clear()
        if (!isSilent) emitEnded(now, cleanDestinationLabel(route.destination), arrived, route.origin)
    }

    /**
     * Follows a route only the navdata hub reports (the driver started it in a navigation app).
     * Silence never ends it and never reads as `cancelled`: it ends, with one event, only on the
     * arrival maneuver ([NavManeuverCodes.GAODE_ARRIVE], `arrived`) or the removal of its guidance
     * notification (`cancelled`), and silently when the car has been parked for [PARKED_END_MS] or
     * the hub reported nothing for [NavGuidanceHub.STALE_ROUTE_MS]. Until then
     * [NavGuidanceHub.reportedRoute] keeps serving the last known facts as stale.
     * Does nothing while an app-started route is tracked, or until the hub goes idle once after
     * a route ended, so the same route never ends twice.
     */
    private fun watchNavdataRoute(
        now: Long,
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
    ) {
        val isLive = hub.active || facts.hasData
        if (!isLive) {
            // The hub went idle after an ended route: drop what its leftover updates re-armed.
            if (suppressNavdataRoute) NavGuidanceHub.forgetRoute(now)
            suppressNavdataRoute = false
        }
        if (suppressNavdataRoute) return
        if (!routeActive) {
            if (!isLive) return
            routeActive = true
            destination = null
            resetParkedTracking()
        }
        if (isLive) {
            // A running Google route without a name stays unnamed: it may have replaced a named one.
            val reported = resolveRouteDestination(null, facts.destination).label
            if (reported != null || NavGuidanceHub.isGoogleRouteEstablished(now)) destination = reported
            followLiveNavdataRoute(now, hub)
        } else {
            followSilentNavdataRoute(now)
        }
    }

    private fun followLiveNavdataRoute(now: Long, hub: NavGuidanceHub.Snapshot) {
        if (hub.active && hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE) {
            Log.i(TAG, "navdata route end gate: arrival maneuver seen")
            endNavdataRoute(now, arrived = true)
        } else if (isParkedLongEnough(now)) {
            Log.i(TAG, "navdata route end gate: car parked for ${PARKED_END_MS / 60_000L} min")
            endNavdataRoute(now, arrived = false, isSilent = true)
        }
    }

    private fun followSilentNavdataRoute(now: Long) {
        val reported = NavGuidanceHub.reportedRoute(now)
        if (reported == null) {
            Log.i(TAG, "navdata route end gate: no update for ${NavGuidanceHub.STALE_ROUTE_MS / 60_000L} min")
            endNavdataRoute(now, arrived = false, isSilent = true)
            return
        }
        val family = reported.family
        if (family != null && isNotificationRemoved(now, family, sinceMs = 0L)) {
            Log.i(TAG, "navdata route end gate: guidance notification removed")
            endNavdataRoute(now, arrived = false)
        } else if (isParkedLongEnough(now)) {
            Log.i(TAG, "navdata route end gate: car parked for ${PARKED_END_MS / 60_000L} min")
            endNavdataRoute(now, arrived = false, isSilent = true)
        }
    }

    private fun endNavdataRoute(now: Long, arrived: Boolean, isSilent: Boolean = false) {
        val label = destination
        resetNavdataRoute()
        suppressNavdataRoute = true
        NavGuidanceHub.forgetRoute(now)
        if (!isSilent) emitEnded(now, label, arrived)
    }

    private fun resetNavdataRoute() {
        routeActive = false
        destination = null
    }

    /**
     * Queues the route-ended event for the next turn; a null [label] names no destination.
     * [labelOrigin] is third-party only when someone else wrote the label (an event place, a
     * contact); a route the driver started elsewhere has a car label.
     */
    private fun emitEnded(
        now: Long,
        label: String?,
        arrived: Boolean,
        labelOrigin: ContentOrigin = ContentOrigin.CAR,
    ) {
        val text = if (label != null) {
            ConversationEvents.routeEnded(label, arrived)
        } else {
            "route ended: ${if (arrived) "arrived" else "cancelled"}"
        }
        val origin = when {
            label == null -> ContentOrigin.CAR
            // The neutral appointment label is the app's own word: phone content that doesn't taint.
            label == APPOINTMENT_ROUTE_LABEL && labelOrigin.isThirdParty -> ContentOrigin.PHONE
            else -> labelOrigin
        }
        events.emitSafely(ConversationEvent.of(text, atMs = now, origin = origin))
    }

    /**
     * Model-facing English instruction for a GAODE maneuver code (AV-11), or null when the code
     * is unknown or carries no instruction. Roundabout exits encode the exit number as
     * [NavManeuverCodes.GAODE_ROUNDABOUT_EXIT] plus the exit number.
     */
    private fun maneuverInstruction(code: Int): String? {
        val exitLast = NavManeuverCodes.GAODE_ROUNDABOUT_EXIT + MAX_ROUNDABOUT_EXIT
        if (code in NavManeuverCodes.GAODE_ROUNDABOUT_EXIT..exitLast) {
            val exit = code - NavManeuverCodes.GAODE_ROUNDABOUT_EXIT
            return if (exit in 1..MAX_ROUNDABOUT_EXIT) "take exit $exit from the roundabout" else "leave the roundabout"
        }
        return MANEUVER_INSTRUCTIONS[code]
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0

    companion object {
        /** How often the route-end watcher reads the navdata hub (its guidance updates once a second). */
        const val WATCH_INTERVAL_MS: Long = 1_000L

        /** [ActiveRoute.etaScope] when the ETA and distance cover only the current leg to the next stop. */
        const val ETA_SCOPE_NEXT_STOP: String = "next_stop"

        /**
         * Distance from the tracked destination's coordinates at which the car counts as arrived;
         * the end watcher then ends the route with `arrived` (see [watchTrackedRoute]).
         */
        const val ARRIVAL_RADIUS_METERS: Double = 80.0

        /** How long the car stands parked (gear P, speed 0) before a followed route is ended silently. */
        const val PARKED_END_MS: Long = 5 * 60 * 1000L

        /**
         * How long a removed guidance notification stands without newer route evidence before it
         * ends the route; a notification removed and posted again within it keeps the route.
         */
        const val REMOVAL_GRACE_MS: Long = 10_000L

        /** How long a replaced tracked route may wait for the app's own launch to record its plan. */
        const val REPLACED_ROUTE_GRACE_MS: Long = 20_000L

        /**
         * Age beyond which the cached drive sample carries no information about the car's state.
         * Above the slowest poll cadence (60 s backoff, 30 s idle), so a parked car on the idle
         * cadence still has a fresh sample at every watcher tick.
         */
        private const val DRIVE_DATA_MAX_AGE_MS = 75_000L
        private const val GEAR_PARK = 1
        private const val TAG = "RouteStatusService"
        private const val MAX_ROUNDABOUT_EXIT = 10
        private val ETA_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

        // English instructions for the GAODE maneuver codes. The v1 phrase table was Russian
        // (gaodePhrase) and stays out of the model-facing assistant layer (AV-11).
        private val MANEUVER_INSTRUCTIONS: Map<Int, String> = mapOf(
            NavManeuverCodes.GAODE_LEFT to "turn left",
            NavManeuverCodes.GAODE_RIGHT to "turn right",
            NavManeuverCodes.GAODE_SLIGHT_LEFT to "keep left",
            NavManeuverCodes.GAODE_SLIGHT_RIGHT to "keep right",
            NavManeuverCodes.GAODE_HARD_LEFT to "turn sharp left",
            NavManeuverCodes.GAODE_HARD_RIGHT to "turn sharp right",
            NavManeuverCodes.GAODE_UTURN to "make a U-turn",
            NavManeuverCodes.GAODE_UTURN_RIGHT to "make a U-turn",
            NavManeuverCodes.GAODE_STRAIGHT to "go straight",
            NavManeuverCodes.GAODE_ROUNDABOUT_ENTER to "enter the roundabout",
            NavManeuverCodes.GAODE_WAYPOINT to "via waypoint",
            NavManeuverCodes.GAODE_FERRY to "take the ferry",
            NavManeuverCodes.GAODE_TOLL to "toll road",
            NavManeuverCodes.GAODE_ARRIVE to "arrive at destination",
            NavManeuverCodes.GAODE_TUNNEL to "through the tunnel",
        )
    }
}

/**
 * Which positive end gates of the route watcher a tick skips: [positive] for a
 * [RouteLegAdvancer.Action.HOLD] tick (destination radius, arrival maneuver and notification
 * removal), [arrival] for a native intermediate arrival (arrival maneuver only).
 */
private data class EndGateHold(
    val positive: Boolean = false,
    val arrival: Boolean = false,
)
