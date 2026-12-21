package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes

/**
 * Drops intermediate stops a Google Maps `native` plan has already passed from the tracked
 * plan (F2, D2.4).
 *
 * Google Maps drives a `native` plan across its stops itself, so its tracked plan would
 * otherwise keep listing stops already driven past; [RouteStatusService] feeds every watcher
 * tick's route here, so `add_stop` previews only the stops still ahead. A stop is passed on
 * either of two signals:
 * - a far-to-near transition of the car's fix into
 *   [RouteStatusService.ARRIVAL_RADIUS_METERS] of the current target's precise (house- or
 *   street-level) point; an imprecise target or a missing fix never counts;
 * - the route's navigator family actively guiding at its arrival maneuver
 *   ([NavManeuverCodes.GAODE_ARRIVE], stamped at or after the plan started), unless the car is
 *   known far away: only a precise current target with a known fix beyond
 *   [AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS] blocks, so an imprecise stop or a car parked
 *   short of it is still flushed.
 *
 * One intermediate stop is popped per tick, the final destination is never popped, and nothing
 * is launched and no event is emitted. Any pop latches an arrival hold: it suppresses further
 * arrival-triggered pops, and while the arrival maneuver is seen it is exposed as
 * [Result.holdArrivalGate] so the watcher's arrival end gate does not end the route at an
 * intermediate stop (the first such tick also latches the maneuver stamp the hold began with).
 * A non-arrival tick clears the hold only once it was exposed that way; the hold also resets
 * when [NavigationStateStore.Route.startedAtMs] changes and when the route leaves a confirmed
 * native plan or has no current target. An unexposed hold from a proximity pop therefore
 * survives non-arrival ticks with its gate left unexposed, so the arrival maneuver of the popped
 * stop that follows later is still held. Once no intermediate stop is left on a plan whose
 * destination coordinates are unknown (so the radius gate cannot end the route), an exposed hold
 * also clears when the continuously refreshed arrival maneuver has outlived
 * [NavGuidanceHub.MANEUVER_TIMEOUT_MS] since it latched, so a final arrival still ends as
 * arrived; known destination coordinates leave the hold to the radius gate.
 *
 * Residuals: an unexposed proximity latch swallows the next arrival-triggered pop at a later stop
 * until an arrival has been seen and cleared; a proximity pop followed directly by an arrival
 * latches the hold at that arrival, so the final destination ends through the radius gate (known
 * coordinates) or after the timeout release (unknown coordinates); and a car standing at an
 * intermediate stop whose arrival maneuver stays continuously refreshed for more than that
 * timeout, on a plan with unknown destination coordinates, can then be reported as arrived
 * early. The proximity arming resets when [NavigationStateStore.Route.startedAtMs] changes (a
 * native relaunch or a restore), so a plan confirmed at the stop counts as a transition. An
 * unconfirmed native preview plan ([NavigationStateStore.Route.previewDeadlineMs] set: Maps is
 * still showing the preview, not guiding) is left untouched, so the tracked plan keeps matching
 * the stops still shown in the preview.
 */
internal class NativeStopProgress(
    location: CurrentLocationSource? = null,
) {
    /** One watcher tick's outcome: the plan to store and whether the arrival end gate must hold. */
    data class Result(
        val route: NavigationStateStore.Route,
        /** True while an intermediate arrival must not end the route at the arrival end gate. */
        val holdArrivalGate: Boolean,
    )

    /** Test seam: current car position used for the arrival radius of the current stop. */
    internal var currentLocation: () -> RouteAnchor? = { location?.current() }

    private var armedStartedAtMs: Long? = null
    private var wasNear = false
    private var arrivalHold = false

    /**
     * Hub maneuver stamp the latched arrival hold began with; 0 while the hold is unexposed (no
     * arrival seen yet) or absent. A non-zero stamp makes the hold an exposed one.
     */
    private var arrivalHoldStampMs = 0L

    /**
     * Evaluates one watcher tick of [route] against the guidance hub [hub] and its active
     * guidance family [hubFamily], popping at most one passed intermediate stop.
     *
     * @return the updated [Result]: the route with its passed current intermediate stop popped,
     *   or [route] unchanged when no stop was passed, no intermediate stop is left, the route is
     *   not a confirmed Google Maps `native` plan, or it is an unconfirmed preview plan still
     *   waiting for guidance; and whether the arrival end gate must hold for this tick. The final
     *   destination is never modified.
     */
    fun onTick(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Result {
        if (!isConfirmedNativePlan(route)) {
            arrivalHold = false
            arrivalHoldStampMs = 0L
            return Result(route, holdArrivalGate = false)
        }
        val current = route.currentTarget
        if (current == null) {
            arrivalHold = false
            arrivalHoldStampMs = 0L
            return Result(route, holdArrivalGate = false)
        }
        if (armedStartedAtMs != route.startedAtMs) {
            armedStartedAtMs = route.startedAtMs
            wasNear = false
            arrivalHold = false
            arrivalHoldStampMs = 0L
        }
        val arrival = isArrivalSignal(route, hub, hubFamily)
        // Only an exposed hold (stamp latched while the arrival was seen) clears on a non-arrival
        // tick: an unexposed latch from a proximity pop must survive until the arrival maneuver of
        // the popped stop is seen and held, so that arrival cannot end the route as arrived.
        if (!arrival && arrivalHoldStampMs != 0L) {
            arrivalHold = false
            arrivalHoldStampMs = 0L
        }
        val meters = distanceToTarget(current)
        val near = isNear(meters)
        val passed = shouldPop(route, arrival, near, meters)
        // After a pop the next target is evaluated afresh, so at most one stop is popped per tick.
        wasNear = if (passed) false else near
        // Any pop latches the hold, so this stop's arrival cannot also pop the next stop, even
        // when the pop came from proximity and the arrival maneuver only appears on a later tick.
        if (passed) arrivalHold = true
        val holding = arrival && arrivalHold
        if (holding && arrivalHoldStampMs == 0L) arrivalHoldStampMs = hub.maneuverGaodeMs
        val released = holdExpiredAtUnknownDestination(route, arrival, hub.maneuverGaodeMs)
        if (released) {
            arrivalHold = false
            arrivalHoldStampMs = 0L
        }
        // The gate hold follows the arrival condition, not the bare latch: a hold from a proximity
        // pop is no gate hold until the arrival maneuver actually appears.
        val holdArrivalGate = holding && !released
        return if (passed) popPassedStop(route, holdArrivalGate) else Result(route, holdArrivalGate)
    }

    /** True when [route] is a Google Maps `native` plan that is no longer an unconfirmed preview. */
    private fun isConfirmedNativePlan(route: NavigationStateStore.Route): Boolean =
        route.providerId == GoogleMapsNavigationProvider.ID &&
            route.strategy == GoogleMultistopMode.NATIVE &&
            route.previewDeadlineMs == null

    /**
     * True when this tick's evidence says the current intermediate stop of [route] is passed:
     * a far-to-near transition of the fix ([near] with the previous tick not near), or the
     * arrival maneuver while no arrival hold is latched and the car is not known far ([meters]).
     */
    private fun shouldPop(
        route: NavigationStateStore.Route,
        arrival: Boolean,
        near: Boolean,
        meters: Double?,
    ): Boolean {
        if (route.remainingStops.isEmpty()) return false
        if (near && !wasNear) return true
        return arrival && !arrivalHold && !isKnownFar(meters)
    }

    /** [route] with its current intermediate stop dropped; the next stop becomes the current target. */
    private fun popPassedStop(route: NavigationStateStore.Route, holdArrivalGate: Boolean): Result {
        val next = route.remainingStops.first()
        val remainingAfter = route.remainingStops.drop(1)
        return Result(
            route.copy(
                waypoints = pendingWaypoints(next, remainingAfter),
                currentTarget = next,
                remainingStops = remainingAfter,
            ),
            holdArrivalGate,
        )
    }

    /** True when the hub actively guides [route]'s family at an arrival maneuver read after it started. */
    private fun isArrivalSignal(
        route: NavigationStateStore.Route,
        hub: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
    ): Boolean = hub.active && hubFamily == route.guidanceFamily() &&
        hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE &&
        hub.maneuverGaodeMs >= route.startedAtMs

    /**
     * Distance in meters from the current fix to [target]'s precise point, or null when the
     * target is imprecise (not house- or street-level) or the fix is unknown.
     */
    private fun distanceToTarget(target: NavigationStateStore.RouteTarget): Double? {
        if (!target.isPreciseTarget()) return null
        val lat = target.lat ?: return null
        val lon = target.lon ?: return null
        val here = currentLocation() ?: return null
        return PlaceGeometry.distanceMeters(here.lat, here.lon, lat, lon)
    }

    /** True when the fix lies within the arrival radius of the current stop. */
    private fun isNear(meters: Double?): Boolean =
        meters != null && meters <= RouteStatusService.ARRIVAL_RADIUS_METERS

    /** True only when a precise current target and a known fix place the car beyond the leg radius. */
    private fun isKnownFar(meters: Double?): Boolean =
        meters != null && meters > AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS

    /**
     * True when an exposed arrival hold may be released at the final destination: arrival still
     * guides, no intermediate stop is left and the destination coordinates are unknown (so the
     * radius gate cannot end the route), while the arrival maneuver has been refreshed for longer
     * than [NavGuidanceHub.MANEUVER_TIMEOUT_MS] after the hold latched (strictly more): a
     * continuously reported `GAODE_ARRIVE` then counts as a new arrival at the destination. With
     * known destination coordinates the hold is left to the radius gate, and with intermediate
     * stops left no release applies: an exposed hold clears only on a non-arrival tick, and an
     * unexposed proximity latch on a route or launch change.
     */
    private fun holdExpiredAtUnknownDestination(
        route: NavigationStateStore.Route,
        arrival: Boolean,
        maneuverGaodeMs: Long,
    ): Boolean {
        if (!arrival || !arrivalHold) return false
        if (route.remainingStops.isNotEmpty()) return false
        if (route.destinationLat != null && route.destinationLon != null) return false
        if (arrivalHoldStampMs <= 0L) return false
        return maneuverGaodeMs > arrivalHoldStampMs + NavGuidanceHub.MANEUVER_TIMEOUT_MS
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
}
