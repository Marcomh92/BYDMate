package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.agent.nav.routeDestinationLabel
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.service.TrackingService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * `route to <destination> ended: arrived | cancelled` for the next turn. Navdata silence never
 * ends a route and never reads as `cancelled`, for either lane: Google Maps sends little ongoing
 * navdata and a stationary car gets no location updates. Both lanes end on the same kinds of
 * positive signals, and silently (no event) on the last two:
 * - an app-started route (in [NavigationStateStore]): the car within [ARRIVAL_RADIUS_METERS] of
 *   the destination coordinates, the navigation app's arrival maneuver (read after the route
 *   started, only while the hub guides the route's own navigator family), the guidance
 *   notification removed after the route was seen (the hub-level stamp, whichever lane merged the
 *   facts), a new route in the store, the car parked for [PARKED_END_MS] (silent), or the
 *   four-hour ceiling ([NavigationStateStore.MAX_ROUTE_AGE_MS]) once the car stands (silent);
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
 * check; without it the arrival radius is not evaluated. [nowMs] is the seam for deterministic
 * tests.
 */
@Suppress("TooManyFunctions") // one small helper per status field of the active route
class RouteStatusService(
    private val state: NavigationStateStore,
    private val rangeAssessor: RangeAssessor,
    private val events: NavigationEventSink,
    scope: CoroutineScope,
    private val location: CurrentLocationSource? = null,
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

    /** Set when an app-started route ended, so the hub's leftover guidance of it is not followed again. */
    private var suppressNavdataRoute = false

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
     * the hub went silent, so nothing else is current.
     */
    private fun withStaleEta(now: Long, tracked: NavigationStateStore.Route, route: ActiveRoute): ActiveRoute {
        val reported = NavGuidanceHub.reportedRoute(now)?.takeIf { it.isStale } ?: return route
        if (reported.family != tracked.guidanceFamily()) return route
        if (NavGuidanceHub.routeLastSeenMs(reported.family) < tracked.startedAtMs) return route
        val eta = reported.facts.arrivalTime.trim().takeIf { it.isNotEmpty() }
        return route.copy(eta = eta, isStale = true)
    }

    /**
     * The last known route of a navigator whose live data expired, marked [ActiveRoute.isStale].
     * Only its destination and arrival clock are kept: the remaining time and distance of an old
     * sample would read as current.
     */
    private fun staleRoute(now: Long): RouteStatusOutcome? {
        val reported = NavGuidanceHub.reportedRoute(now)?.takeIf { it.isStale } ?: return null
        val facts = reported.facts
        return RouteStatusOutcome.Active(
            ActiveRoute(
                destination = routeDestinationLabel(null, facts.destination) ?: UNKNOWN_DESTINATION,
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
        return ActiveRoute(
            destination = routeDestinationLabel(tracked?.destination, facts.destination) ?: UNKNOWN_DESTINATION,
            eta = arrivalEta(now, facts, remainingSec),
            remainingMin = remainingMinutes(remainingSec),
            remainingKm = remainingKm,
            nextManeuver = nextManeuver(hub),
            stops = tracked?.waypoints?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            arrivalBatteryPct = verdict?.arrivalBatteryPct,
            rangeOk = verdict?.enough,
        )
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

    private fun watchTick() {
        val now = nowMs()
        val hub = NavGuidanceHub.snapshot(now)
        val facts = hub.routeFacts
        val hubFamily = NavGuidanceHub.activeFamily()
        if (watchTrackedRoute(now, hub, hubFamily) == null) watchNavdataRoute(now, hub, facts)
    }

    /**
     * Follows the app-started route in [NavigationStateStore] and ends it only on a positive
     * signal: arrival within [ARRIVAL_RADIUS_METERS] of the destination coordinates, the
     * navigation app's arrival maneuver (read after the route started) while the hub guides the
     * route's own navigator family ([hubFamily]), the guidance notification removed after the
     * route was seen, a new route in the store, the car parked for [PARKED_END_MS] (silent), or
     * the four-hour ceiling once the car stands (silent). Navdata silence and another
     * navigator's guidance leave it running.
     *
     * @return the tracked route still being followed, or null when there is none.
     */
    private fun watchTrackedRoute(
        now: Long,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): NavigationStateStore.Route? {
        val stored = state.current()
        val previous = watched
        if (previous != null && !sameRoute(previous, stored)) {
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
        val current = stored ?: return null
        if (watched == null) {
            suppressNavdataRoute = true
            resetNavdataRoute()
            trackedSinceMs = current.startedAtMs
            resetParkedTracking()
            Log.i(TAG, "tracked route registered for the end watcher")
        }
        // Keep the watched snapshot current so a label commit or stop reissue is a continuation.
        watched = current
        if (isPastCeilingAndStanding(now, current)) {
            Log.i(TAG, "route end gate: four-hour ceiling reached, car not moving")
            endTrackedRoute(now, current, arrived = false, isSilent = true)
            return null
        }
        if (isArrivedAtDestination(current)) {
            Log.i(TAG, "route end gate: car within ${ARRIVAL_RADIUS_METERS.toInt()} m of the destination")
            endTrackedRoute(now, current, arrived = true)
            return null
        }
        if (isArrivalManeuverOf(current, hub, hubFamily)) {
            Log.i(TAG, "route end gate: arrival maneuver seen")
            endTrackedRoute(now, current, arrived = true)
            return null
        }
        if (isNotificationRemoved(now, current.guidanceFamily(), sinceMs = trackedSinceMs)) {
            Log.i(TAG, "route end gate: guidance notification removed after the route was seen")
            endTrackedRoute(now, current, arrived = false)
            return null
        }
        if (isParkedLongEnough(now)) {
            Log.i(TAG, "route end gate: car parked for ${PARKED_END_MS / 60_000L} min")
            endTrackedRoute(now, current, arrived = false, isSilent = true)
            return null
        }
        return current
    }

    /** True when [route] outlived [NavigationStateStore.MAX_ROUTE_AGE_MS] and the car is not moving. */
    private fun isPastCeilingAndStanding(now: Long, route: NavigationStateStore.Route): Boolean =
        now - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS && !carMovingProbe()

    /**
     * True when the hub is actively guiding [route]'s own navigator family at an arrival maneuver
     * that was read after the route started, so the previous trip's arrival (the hub keeps a
     * maneuver for 30 s) cannot end a freshly started route.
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

    /** True when the current fix is within [ARRIVAL_RADIUS_METERS] of the tracked destination. */
    private fun isArrivedAtDestination(route: NavigationStateStore.Route): Boolean {
        val lat = route.destinationLat ?: return false
        val lon = route.destinationLon ?: return false
        val here = location?.current() ?: return false
        return PlaceGeometry.distanceMeters(here.lat, here.lon, lat, lon) <= ARRIVAL_RADIUS_METERS
    }

    /**
     * Whether [other] continues the route [route] the watcher follows. A launch stamp still
     * equal is the same launch, whose destination the launcher may still be rewriting from the
     * provider's routing text to the human label; a later stamp is an `add_stop` reissue for the
     * same destination place or a new route.
     */
    private fun sameRoute(route: NavigationStateStore.Route, other: NavigationStateStore.Route?): Boolean {
        if (other == null || other.providerId != route.providerId) return false
        if (other.startedAtMs == route.startedAtMs) return other.waypoints == route.waypoints
        return isStopReissue(route, other)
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
        if (!isSilent) emitEnded(now, route.destination.ifBlank { UNKNOWN_DESTINATION }, arrived)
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
            destination = routeDestinationLabel(null, facts.destination) ?: destination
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
        val label = destination ?: UNKNOWN_DESTINATION
        resetNavdataRoute()
        suppressNavdataRoute = true
        NavGuidanceHub.forgetRoute(now)
        if (!isSilent) emitEnded(now, label, arrived)
    }

    private fun resetNavdataRoute() {
        routeActive = false
        destination = null
    }

    private fun emitEnded(now: Long, label: String, arrived: Boolean) {
        events.emitSafely(ConversationEvent.of(ConversationEvents.routeEnded(label, arrived), atMs = now))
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

        /** Destination label used when neither the navdata sources nor the route store knows one. */
        const val UNKNOWN_DESTINATION: String = "unknown destination"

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

        /**
         * Age beyond which the cached drive sample carries no information about the car's state.
         * Above the slowest poll cadence (60 s backoff, 30 s idle), so a parked car on the idle
         * cadence still has a fresh sample at every watcher tick.
         */
        private const val DRIVE_DATA_MAX_AGE_MS = 75_000L
        private const val GEAR_PARK = 1
        private const val TAG = "RouteStatusService"
        private const val MAX_ROUNDABOUT_EXIT = 10

        /** Tolerance when comparing a parsed coordinate routing text with stored coordinates. */
        private const val COORDINATE_EPSILON = 1e-5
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
