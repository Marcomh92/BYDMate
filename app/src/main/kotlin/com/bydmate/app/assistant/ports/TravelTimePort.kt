package com.bydmate.app.assistant.ports

/** A driving-time request from the car to [destination]. */
data class TravelTimeRequest(
    val destination: RouteDestination,
    /** `HH:MM` today for a departure estimate; null means now. */
    val departAt: String? = null,
    /**
     * Exact departure instant (epoch milliseconds) for a traffic-aware estimate at a later time,
     * used by the calendar leave-by (Section 4.4.4). Takes precedence over [departAt]; null means
     * no departure was requested and the estimate uses current traffic.
     */
    val departureEpochMs: Long? = null,
)

/** Driving time and distance to a destination, with the range verdict when assessable. */
data class TravelTimeEstimate(
    val minutes: Int? = null,
    val km: Double? = null,
    val rangeOk: Boolean? = null,
    val arrivalBatteryPct: Int? = null,
    /**
     * True when [minutes] reflects traffic at the current time: no departure was requested, or
     * the Routes backend rejected it (Section 4.4.4). False only when the requested departure
     * time was accepted.
     */
    val trafficNow: Boolean = true,
    /**
     * True when the backend answered with an HTTP 4xx client error: a terminal failure that
     * must not be retried until the inputs change (CAL-14).
     */
    val clientError: Boolean = false,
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
