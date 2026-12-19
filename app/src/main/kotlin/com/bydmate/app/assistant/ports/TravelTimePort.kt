package com.bydmate.app.assistant.ports

/** A driving-time request from the car to [destination]. */
data class TravelTimeRequest(
    val destination: RouteDestination,
    /** `HH:MM` today for a departure estimate; null means now. */
    val departAt: String? = null,
)

/** Driving time and distance to a destination, with the range verdict when assessable. */
data class TravelTimeEstimate(
    val minutes: Int? = null,
    val km: Double? = null,
    val rangeOk: Boolean? = null,
    val arrivalBatteryPct: Int? = null,
)

/** Outcome of a driving-time estimate. */
sealed interface TravelTimeOutcome {
    data class Estimate(val estimate: TravelTimeEstimate) : TravelTimeOutcome

    data class Failure(val reason: PortFailure) : TravelTimeOutcome
}

/**
 * Estimates driving time and distance without starting a route (Section 4.7).
 * Implemented in P3-U4 by `TravelTimeService`.
 */
interface TravelTimePort {
    suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome
}
