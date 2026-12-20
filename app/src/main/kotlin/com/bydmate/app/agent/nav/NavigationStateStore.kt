package com.bydmate.app.agent.nav

import com.bydmate.app.navdata.NavGuidanceHub
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The route the assistant itself started.
 *
 * Google Maps exposes no public way to read the active destination or route, so this store is the
 * only source of truth for "where are we going". It is filled when the assistant starts, extends or
 * replaces a route and cleared when it clears one or loses route certainty (for example a
 * search-only fallback). A route the driver started by hand is deliberately unknown here: callers
 * must ask instead of guessing a destination.
 */
@Singleton
class NavigationStateStore @Inject constructor() {

    /**
     * @param startedAtMs epoch milliseconds, stamped when the route was issued, so cached searches
     *   keyed on this route can be invalidated cheaply.
     * @param destinationLat latitude of [destination] when known; null for label-only routes such
     *   as Home/Work shortcuts.
     * @param destinationLon longitude of [destination] when known; null for label-only routes.
     * @param routingQuery the text the route was issued with when [destination] was later replaced
     *   by the human label; null while [destination] still is that text. A search that has to
     *   re-geocode the destination uses it in preference to the label.
     */
    data class Route(
        val providerId: String,
        val destination: String,
        val waypoints: List<String>,
        val startedAtMs: Long,
        val destinationLat: Double? = null,
        val destinationLon: Double? = null,
        val routingQuery: String? = null,
    ) {
        /** The text to geocode or re-issue the destination from: [routingQuery], else [destination]. */
        val destinationQuery: String get() = routingQuery ?: destination
    }

    private var route: Route? = null

    /** Records a route the assistant just issued. */
    @Synchronized
    fun set(route: Route) {
        this.route = route
    }

    /** The assistant-tracked route, or null when the assistant did not start one. */
    @Synchronized
    fun current(): Route? = route

    /** Forgets the route; called when guidance is cleared or the assistant loses certainty. */
    @Synchronized
    fun clear() {
        route = null
    }

    /** How long a recorded route still counts as the active one. */
    companion object {
        const val MAX_ROUTE_AGE_MS = 4 * 60 * 60 * 1000L
    }
}

/** Guidance family owning this tracked route; only the Google Maps provider is Google. */
internal fun NavigationStateStore.Route.guidanceFamily(): NavGuidanceHub.GuidanceFamily =
    if (providerId == GoogleMapsNavigationProvider.ID) NavGuidanceHub.GuidanceFamily.GOOGLE
    else NavGuidanceHub.GuidanceFamily.YANDEX

/**
 * Destination label for route-status output: a coordinate-only tracked destination (for example
 * one started from a Place card) yields to the live human-readable route-fact destination, while a
 * text destination or a route with no fact label stays as tracked.
 */
internal fun routeDestinationLabel(trackedDestination: String?, factsDestination: String?): String? {
    val tracked = trackedDestination?.takeIf { it.isNotBlank() }
    val facts = factsDestination?.takeIf { it.isNotBlank() }
    if (tracked != null && facts != null && parseRouteCoordinates(tracked) != null) return facts
    return tracked ?: facts
}

private val ROUTE_COORDINATES = Regex("""(-?\d{1,3}(?:\.\d+)?)\s*[,;]\s*(-?\d{1,3}(?:\.\d+)?)""")

/**
 * Parses a `"lat,lon"` / `"lat;lon"` route destination into finite in-range coordinates, or null.
 *
 * `matchEntire` keeps an address like "house 12, flat 3" from being read as a coordinate pair.
 */
internal fun parseRouteCoordinates(text: String): Pair<Double, Double>? {
    val match = ROUTE_COORDINATES.matchEntire(text.trim()) ?: return null
    val lat = match.groupValues[1].toDoubleOrNull() ?: return null
    val lon = match.groupValues[2].toDoubleOrNull() ?: return null
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return lat to lon
}
