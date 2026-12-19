package com.bydmate.app.assistant.ports

/** Facts about the active route as the navigation sources report them (Section 4.7). */
data class ActiveRoute(
    val destination: String,
    /** Expected arrival clock time, for example `14:15`; null when unknown. */
    val eta: String? = null,
    val remainingMin: Int? = null,
    val remainingKm: Double? = null,
    /** Next maneuver as a short instruction; null when unknown. */
    val nextManeuver: String? = null,
    val stops: List<String> = emptyList(),
    val arrivalBatteryPct: Int? = null,
    val rangeOk: Boolean? = null,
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
