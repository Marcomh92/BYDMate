package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.routeDestinationLabel
import com.bydmate.app.assistant.core.LiveContext
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.RouteSummary
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.service.TrackingService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Production [LiveContextProvider] over the in-process caches of [TrackingService], the
 * navdata guidance hub and [NavigationStateStore] (Section 4.5, Appendix B `<context>`).
 *
 * [current] never blocks and never starts a read: it reads the latest published StateFlow
 * values of the tracking service (speed, state of charge, range), the [NavGuidanceHub] snapshot
 * (guidance and route facts, bounded by the hub's 90 s TTL) and the route the assistant started.
 * Missing or stale values stay null and are omitted from the context block.
 *
 * - `movingKmh`: the last reported speed while it is above 0 (a parked car reports 0).
 * - `batteryPercent`: the last reported state of charge.
 * - `rangeKm`: the service's live range estimate, falling back to the BMS electric or fuel
 *   range, rounded to whole kilometers.
 * - `location`: null — no synchronous human-readable location name is cached anywhere in the
 *   app (reverse geocoding is a suspend lookup); the field stays omitted until a cached
 *   geocoder exists.
 * - `route`: present while guidance is active, route facts carry data, or the assistant-started
 *   route is live ([liveForRouteRead]); a route only the hub reported stays
 *   present with its last known facts for [NavGuidanceHub.STALE_ROUTE_MS] after the hub went
 *   silent. A route the app started shows even
 *   when the hub's guidance family names another navigator; the hub's guidance, facts, ETA and
 *   distance are then ignored instead of being mixed with the tracked route's destination. The
 *   destination prefers the tracked route's label and falls back to the route-facts destination
 *   (coordinate-only labels yield to the facts label; `unknown destination` when neither names
 *   one); `eta` comes from the route facts' arrival clock, else is computed from the remaining
 *   minutes at the snapshot time; `distanceKm` is the remaining distance rounded to 0.1 km.
 */
@Singleton
class DeviceLiveContextProvider @Inject constructor(
    private val navigation: NavigationStateStore,
) : LiveContextProvider {

    /** Test seam: wall clock for ETA computation and the hub snapshot TTL. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override fun current(): LiveContext {
        val data = TrackingService.lastData.value
        val now = nowMs()
        return LiveContext(
            movingKmh = data?.speed?.takeIf { it > 0 },
            batteryPercent = data?.soc,
            rangeKm = rangeKm(data?.evRangeKm, data?.fuelRangeKm),
            location = null,
            route = activeRoute(now),
        )
    }

    private fun rangeKm(evRangeKm: Int?, fuelRangeKm: Int?): Int? =
        TrackingService.lastRangeKm.value?.roundToInt()?.takeIf { it > 0 }
            ?: evRangeKm?.takeIf { it > 0 }
            ?: fuelRangeKm?.takeIf { it > 0 }

    private fun activeRoute(now: Long): RouteSummary? {
        val hub = NavGuidanceHub.snapshot(now)
        val hubFamily = NavGuidanceHub.activeFamily()
        val tracked = navigation.current().liveForRouteRead(hubFamily)
        val foreignHub = tracked != null && hubFamily != null && tracked.guidanceFamily() != hubFamily
        val liveFacts = if (foreignHub) NavRouteFacts() else hub.routeFacts
        val hubActive = !foreignHub && hub.active
        val hasLiveRoute = hubActive || liveFacts.hasData
        val stale = if (!hasLiveRoute && !foreignHub) staleHubRoute(now, tracked) else null
        if (!hasLiveRoute && tracked == null && stale == null) return null
        val facts = stale?.facts ?: liveFacts
        val label = destinationLabel(tracked, facts)
        if (stale != null) {
            // Same as route_status: an old sample's distance and remaining time would read as current.
            return RouteSummary(
                destination = label,
                eta = facts.arrivalTime.trim().takeIf { it.isNotEmpty() },
                distanceKm = null,
                stale = true,
            )
        }
        return RouteSummary(
            destination = label,
            eta = arrivalEta(now, facts, remainingTimeSec(hubActive, hub, facts)),
            distanceKm = remainingDistanceKm(hubActive, hub, facts),
        )
    }

    /** The route's destination for the summary: a readable name, never bare coordinates. */
    private fun destinationLabel(tracked: NavigationStateStore.Route?, facts: NavRouteFacts): String =
        routeDestinationLabel(tracked?.destination, facts.destination)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !COORDINATES.matches(it) }
            ?: UNKNOWN_DESTINATION

    /**
     * The hub's last known route after its live data expired (see [NavGuidanceHub.reportedRoute]),
     * or null; with a [tracked] route only a report of the tracked route's own navigator, seen at
     * or after the tracked route started, counts.
     */
    private fun staleHubRoute(now: Long, tracked: NavigationStateStore.Route?): NavGuidanceHub.ReportedRoute? {
        val reported = NavGuidanceHub.reportedRoute(now)?.takeIf { it.isStale } ?: return null
        if (tracked == null) return reported
        if (reported.family != tracked.guidanceFamily()) return null
        if (NavGuidanceHub.routeLastSeenMs(reported.family) < tracked.startedAtMs) return null
        return reported
    }

    /** Remaining distance reported by navdata: live guidance first, route facts second; null when unknown. */
    private fun remainingDistanceKm(
        hubActive: Boolean,
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
    ): Double? {
        val meters = when {
            hubActive && hub.totalDistMeters > 0 -> hub.totalDistMeters
            facts.remainingDistanceMeters > 0 -> facts.remainingDistanceMeters
            else -> return null
        }
        return (meters / 100.0).roundToInt() / 10.0
    }

    /** Remaining driving time in seconds: route facts first, the live guidance ETA second; null when unknown. */
    private fun remainingTimeSec(hubActive: Boolean, hub: NavGuidanceHub.Snapshot, facts: NavRouteFacts): Int? {
        if (facts.remainingTimeSec > 0) return facts.remainingTimeSec
        if (!hubActive) return null
        return hub.etaSeconds.takeIf { it > 0 }
    }

    /** Arrival clock from route facts when they carry one, else computed from [remainingSec] at [now]. */
    private fun arrivalEta(now: Long, facts: NavRouteFacts, remainingSec: Int?): String? {
        facts.arrivalTime.trim().takeIf { it.isNotEmpty() }?.let { return it }
        if (remainingSec == null) return null
        return Instant.ofEpochMilli(now + remainingSec * 1000L).atZone(ZoneId.systemDefault()).format(ETA_FORMAT)
    }

    internal companion object {
        const val UNKNOWN_DESTINATION = "unknown destination"

        private val ETA_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
        private val COORDINATES = Regex("""^-?\d+(?:\.\d+)?[,;]\s*-?\d+(?:\.\d+)?$""")
    }
}
