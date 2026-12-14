package com.bydmate.app.agent.nav

import javax.inject.Inject
import javax.inject.Singleton

/**
 * The route the assistant itself started.
 *
 * Google Maps exposes no public way to read the active destination or route, so this store is the
 * only source of truth for "where are we going". It is filled when the assistant starts, extends or
 * replaces a route and cleared when it clears one. A route the driver started by hand is
 * deliberately unknown here: callers must ask instead of guessing a destination.
 */
@Singleton
class NavigationStateStore @Inject constructor() {

    /**
     * @param startedAtMs epoch milliseconds, stamped when the route was issued, so cached searches
     *   keyed on this route can be invalidated cheaply.
     */
    data class Route(
        val providerId: String,
        val destination: String,
        val waypoints: List<String>,
        val startedAtMs: Long,
    )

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
