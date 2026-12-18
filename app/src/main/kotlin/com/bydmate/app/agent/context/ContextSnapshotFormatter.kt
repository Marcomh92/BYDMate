package com.bydmate.app.agent.context

import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.RouteFactsJson
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.routeDestinationLabel
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import org.json.JSONArray
import org.json.JSONObject

/**
 * Compact JSON for the read-only context tools.
 *
 * Values are returned in full: no field is clipped and no result is dropped for length, so the
 * model sees the same strings the snapshot holds. Unknown stays unknown: a value the snapshot
 * lacks is omitted, never written as zero, and a stale snapshot reports its freshness instead of
 * a state the car may no longer be in (DPP-003). Field names follow the existing tools (`street`,
 * `maneuver` as the spoken phrase) so two answers about the same route cannot disagree on
 * vocabulary.
 */
internal object ContextSnapshotFormatter {

    /** Cruise/ADAS state plus how old the snapshot behind it is. */
    fun adas(data: DiParsData?, ageMs: Long?): String {
        if (data == null) return error(STATUS_NO_DATA, "no vehicle data")
        val fresh = ageMs != null && ageMs <= MAX_AGE_MS
        val json = JSONObject().put("ok", true)
            .put("freshness", when {
                ageMs == null -> "unknown"
                fresh -> "fresh"
                else -> "stale"
            })
        ageMs?.let { json.put("age_s", it / 1000) }
        if (fresh) {
            json.put("cruise", cruiseState(data.cruiseMode))
            data.cruiseMode?.let { json.put("cruise_mode", it) }
            data.speed?.let { json.put("speed_kmh", it) }
        } else {
            // A cruise label or a speed from an old snapshot would be a claim about the present.
            json.put("cruise", "unknown")
        }
        // Push-only fids with no polled counterpart: absent from DiParsData by construction.
        json.put("bsd", "unavailable")
        json.put("nav_pilot", "unavailable")
        json.put("note", NOTE_ADAS)
        return json.toString()
    }

    /**
     * What the app launched, plus the live guidance and route facts the hub holds for it.
     * [hubFamily] is the family owning the live hub metrics; the tracked destination is omitted
     * when it disagrees, so two navigator apps' routes are never mixed in one answer.
     */
    fun navigation(
        route: NavigationStateStore.Route?,
        snapshot: NavGuidanceHub.Snapshot,
        nowMs: Long,
        hubFamily: NavGuidanceHub.GuidanceFamily? = null,
    ): String {
        val facts = snapshot.routeFacts
        if (route == null && !snapshot.active && !facts.hasData) {
            return error(STATUS_NO_ROUTE, "no active route or navigation")
        }
        val freshRoute = freshTrackedRoute(route, hubFamily, nowMs)
        val destination = routeDestinationLabel(freshRoute?.destination, facts.destination)
        val json = JSONObject().put("ok", true)
        val keepStaleLaunchedShape = route != null && !snapshot.active && !facts.hasData
        if (route != null && (freshRoute != null || keepStaleLaunchedShape)) {
            putLaunchedRoute(json, route, nowMs, destination)
        } else {
            putExternalRoute(json, destination)
        }
        putDestinationState(json, destination, snapshot, facts.hasData, freshRoute != null)
        json.put("guidance_active", snapshot.active)
        if (snapshot.active) putGuidance(json, snapshot)
        RouteFactsJson.put(json, facts, nowMs)
        return json.toString()
    }

    private fun freshTrackedRoute(
        route: NavigationStateStore.Route?,
        hubFamily: NavGuidanceHub.GuidanceFamily?,
        nowMs: Long,
    ): NavigationStateStore.Route? {
        if (route == null) return null
        if (hubFamily != null && hubFamily != route.guidanceFamily()) return null
        if (route.destination.isBlank()) return null
        if (nowMs - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS) return null
        return route
    }

    private fun putLaunchedRoute(
        json: JSONObject,
        route: NavigationStateStore.Route,
        nowMs: Long,
        destination: String?,
    ) {
        json.put("route_source", "app")
        json.put("provider", route.providerId)
        destination?.let { json.put("destination", it) }
        if (route.waypoints.isNotEmpty()) json.put("stops", JSONArray(route.waypoints))
        val ageMs = (nowMs - route.startedAtMs).coerceAtLeast(0L)
        json.put("route_age_s", ageMs / 1000)
        // Same window the nav tools use for "this is still the route we started".
        json.put("route_fresh", ageMs <= NavigationStateStore.MAX_ROUTE_AGE_MS)
    }

    private fun putExternalRoute(json: JSONObject, destination: String?) {
        // Guidance from a route the user started by hand: the app cannot know the destination
        // unless the source itself reported one; never guess it.
        json.put("route_source", "external")
        destination?.let { json.put("destination", it) }
    }

    private fun putDestinationState(
        json: JSONObject,
        destination: String?,
        snapshot: NavGuidanceHub.Snapshot,
        hasFacts: Boolean,
        hasFreshRoute: Boolean,
    ) {
        json.put("destination_known", destination != null)
        val hasLiveRoute = snapshot.active || hasFacts || hasFreshRoute
        if (destination == null && hasLiveRoute) {
            json.put("hint", NavRouteFacts.DESTINATION_UNKNOWN_HINT)
        }
    }

    private fun putGuidance(json: JSONObject, snapshot: NavGuidanceHub.Snapshot) {
        // The phrase is the spoken vocabulary of get_route_info; the code keeps precision.
        NavManeuverCodes.gaodePhrase(snapshot.maneuverGaode)?.let { json.put("maneuver", it) }
        if (snapshot.maneuverGaode > 0) json.put("maneuver_code", snapshot.maneuverGaode)
        if (snapshot.maneuverRaw.isNotBlank()) json.put("maneuver_text", snapshot.maneuverRaw)
        // 0 is the hub's "never read", not "at the turn".
        if (snapshot.distanceMeters > 0) json.put("distance_m", snapshot.distanceMeters)
        if (snapshot.road.isNotBlank()) json.put("street", snapshot.road)
        if (snapshot.etaSeconds > 0) json.put("eta_s", snapshot.etaSeconds)
        if (snapshot.totalDistMeters > 0) json.put("total_m", snapshot.totalDistMeters)
        if (snapshot.speedLimit > 0) json.put("speed_limit", snapshot.speedLimit)
    }

    /** 2 = off, 5 = throttle override, the rest of 3..7 = active; anything else is not a state. */
    private fun cruiseState(mode: Int?): String = when {
        mode == null -> "unknown"
        mode == 2 -> "off"
        mode == 5 -> "throttle_override"
        mode in 3..7 -> "active"
        else -> "unknown"
    }

    /** Same envelope the navigation tools use, so two failures read the same way. */
    private fun error(status: String, reason: String): String = JSONObject()
        .put("ok", false)
        .put("status", status)
        .put("message", reason)
        .put("hint", ToolResultContract.hintForStatus(status))
        .toString()

    private const val MAX_AGE_MS = 5_000L
    private const val NOTE_ADAS = "BSD and nav-pilot are push events only"
    private const val STATUS_NO_DATA = "no_vehicle_data"
    private const val STATUS_NO_ROUTE = "no_active_route"
}
