package com.bydmate.app.agent.nav

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.data.automation.GoogleMultistopMode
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
 *
 * Every [set] mirrors the route to [persistence] and [clear] removes the stored copy. On
 * construction a stored route younger than [MAX_ROUTE_AGE_MS] is restored, so a process restart
 * keeps the plan; such a route carries the restore stamp in [Route.restoredAtMs].
 */
@Singleton
class NavigationStateStore @Inject constructor(
    private val persistence: RoutePlanPersistence,
) {

    /** Process-local store with [NoOpRoutePlanPersistence]; used by standalone code and tests. */
    constructor() : this(NoOpRoutePlanPersistence)

    /**
     * One stop of the route plan: the [label] the driver knows it by and the [routingText] Google
     * Maps is given for it. [lat] and [lon] are set when the point is known and [precision] says
     * how exact that point is; only a house- or street-level point may arm arrival or leg advance.
     */
    data class RouteTarget(
        val label: String,
        val routingText: String,
        val lat: Double? = null,
        val lon: Double? = null,
        val precision: AddressPrecision = AddressPrecision.UNKNOWN,
    )

    /**
     * The tracked route and, once multi-stop planning is in use, its plan (D2.2).
     *
     * @param startedAtMs epoch milliseconds, stamped when the route was issued, so cached searches
     *   keyed on this route can be invalidated cheaply.
     * @param destinationLat latitude of [destination] when known; null for label-only routes such
     *   as Home/Work shortcuts.
     * @param destinationLon longitude of [destination] when known; null for label-only routes.
     * @param routingQuery the text the route was issued with when [destination] was later replaced
     *   by the human label; null while [destination] still is that text. A search that has to
     *   re-geocode the destination uses it in preference to the label.
     * @param currentTarget the stop Maps is guiding to right now; null when no plan is active.
     * @param remainingStops the ordered stops left after [currentTarget], ending with the final
     *   destination when that is not [currentTarget]; empty for a single-destination route.
     * @param strategy the multi-stop strategy the plan was launched with.
     * @param previewDeadlineMs epoch milliseconds after which an unconfirmed preview plan expires;
     *   null when not waiting for guidance to appear.
     * @param restoredAtMs epoch milliseconds when this route was restored from persistence; null
     *   for a route issued in this process. A restored route is kept only when guidance confirms
     *   within the restore window (D4.1).
     * @param sourceRef content-free instance key of the calendar event the route leads to
     *   (Section 4.4.4); null for routes not started from an event.
     */
    data class Route(
        val providerId: String,
        val destination: String,
        val waypoints: List<String>,
        val startedAtMs: Long,
        val destinationLat: Double? = null,
        val destinationLon: Double? = null,
        val routingQuery: String? = null,
        val currentTarget: RouteTarget? = null,
        val remainingStops: List<RouteTarget> = emptyList(),
        val strategy: GoogleMultistopMode = GoogleMultistopMode.LEGS,
        val previewDeadlineMs: Long? = null,
        val restoredAtMs: Long? = null,
        val sourceRef: String? = null,
        /** Provenance of the route data (D-9); non-CAR routes are scrubbed before persistence. */
        val origin: ContentOrigin = ContentOrigin.CAR,
    ) {
        /** The text to geocode or re-issue the destination from: [routingQuery], else [destination]. */
        val destinationQuery: String get() = routingQuery ?: destination
    }

    private var route: Route? = null

    init {
        val nowMs = System.currentTimeMillis()
        val restored = runCatching { persistence.restore() }.getOrNull()
        route = when {
            restored == null -> null
            restored.startedAtMs in (nowMs - MAX_ROUTE_AGE_MS + 1)..nowMs ->
                restored.copy(restoredAtMs = nowMs)
            else -> {
                // An expired or impossible stored plan must not linger on disk with its addresses.
                runCatching { persistence.clear() }
                null
            }
        }
    }

    /** Records a route the assistant just issued and mirrors it to [persistence]. */
    @Synchronized
    fun set(route: Route) {
        this.route = route
        // Persistence is a mirror; a failing write must never abort an already-launched route.
        runCatching { persistence.save(route) }
    }

    /**
     * Records [route] only when no route is tracked: the check and the write are atomic, so a
     * fallback restore cannot overwrite a route a lock-free new-route launch committed
     * concurrently. Returns true when [route] was stored.
     */
    @Synchronized
    fun setIfNull(route: Route): Boolean {
        if (this.route != null) return false
        set(route)
        return true
    }

    /**
     * Records [next] only when the tracked route is still [expected] (null when none): the
     * comparison and the write are atomic, so a conditional plan commit cannot overwrite a route
     * a lock-free new-route launch committed concurrently. Returns true when [next] was stored.
     */
    @Synchronized
    fun replaceIf(expected: Route?, next: Route): Boolean {
        if (this.route != expected) return false
        set(next)
        return true
    }

    /** The assistant-tracked route, or null when the assistant did not start one. */
    @Synchronized
    fun current(): Route? = route

    /**
     * Forgets the route in memory and in [persistence]; called when guidance is cleared or the
     * assistant loses certainty.
     */
    @Synchronized
    fun clear() {
        route = null
        runCatching { persistence.clear() }
    }

    /** How long a recorded route still counts as the active one. */
    companion object {
        const val MAX_ROUTE_AGE_MS = 4 * 60 * 60 * 1000L
    }
}

/** Neutral route destination label for a calendar appointment (O-3): never its title. */
internal const val APPOINTMENT_ROUTE_LABEL = "Appointment"

/** Neutral persisted route label for a phone-originated non-appointment route (D-9). */
internal const val DESTINATION_ROUTE_LABEL = "Destination"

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
