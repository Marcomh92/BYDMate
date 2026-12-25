package com.bydmate.app.assistant.ports

/**
 * Reason an [ActiveRoute.destination] is unknown: the navigation source (Google Maps) does not
 * expose the destination of a route started in the app.
 */
internal const val DESTINATION_REASON_NOT_EXPOSED = "not_exposed_by_navigator"

/** Model-facing hint for an active route whose destination the navigation source does not expose. */
internal const val DESTINATION_UNKNOWN_HINT =
    "Google Maps does not expose the destination of a route started in Maps; ask the driver if it matters."

/** Facts about the active route as the navigation sources report them (Section 4.7). */
data class ActiveRoute(
    /**
     * Destination label the navigation source exposes, or null when unknown; null omits the field
     * from tool results and context (INV-308).
     */
    val destination: String? = null,
    /** Expected arrival clock time, for example `14:15`; null when unknown. */
    val eta: String? = null,
    val remainingMin: Int? = null,
    val remainingKm: Double? = null,
    /** Next maneuver as a short instruction; null when unknown. */
    val nextManeuver: String? = null,
    val stops: List<String> = emptyList(),
    val arrivalBatteryPct: Int? = null,
    val rangeOk: Boolean? = null,
    /**
     * True when the navigation source stopped updating and the fields are the last known ones;
     * the route is still treated as active until it ends or ten minutes pass without an update.
     */
    val isStale: Boolean = false,
    /**
     * Label of the stop guidance is heading to now when a route plan is tracked; null without a
     * plan. Equals [destination] when the plan heads to the final destination.
     */
    val currentTarget: String? = null,
    /**
     * `"next_stop"` when [eta] and the remaining fields cover only the current leg to
     * [currentTarget] rather than the final [destination]; null otherwise.
     */
    val etaScope: String? = null,
    /**
     * Why [destination] is unknown (`"not_exposed_by_navigator"` when the navigation source does
     * not expose it); null whenever [destination] is known.
     */
    val destinationReason: String? = null,
    /**
     * Where the tracked route to [destination] ends, for lookups about that place only: never part
     * of a tool result or the context. Null when the route isn't tracked or has no coordinates.
     */
    val destinationLat: Double? = null,
    val destinationLon: Double? = null,
    /** Routing text of the tracked route to [destination]; for lookups only, like the coordinates. */
    val destinationQuery: String? = null,
)

/** Outcome of reading the active route state. */
sealed interface RouteStatusOutcome {
    data class Active(val route: ActiveRoute) : RouteStatusOutcome

    /** No route is active. */
    data object None : RouteStatusOutcome

    data class Failure(val reason: PortFailure) : RouteStatusOutcome
}

/** Reads the active route state; implemented in P3-U4 over the navdata sources and route store. */
interface RouteStatusPort {
    suspend fun current(): RouteStatusOutcome
}
