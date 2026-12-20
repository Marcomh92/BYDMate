package com.bydmate.app.assistant.ports

/**
 * A position fix of the car in WGS-84 degrees; [isLive] is true only when the GPS listener
 * delivered the fix in the current service run. A seeded last-known fix carries false, so a
 * caller that needs a current position (for example `set_place{here}`) can refuse it; a bare
 * coordinate with no known source defaults to false (not proven live).
 */
data class GeoFix(val lat: Double, val lon: Double, val isLive: Boolean = false)

/** Outcome of reading the car's location. */
sealed interface LocationOutcome {
    data class Fix(val fix: GeoFix) : LocationOutcome

    data class Failure(val reason: PortFailure) : LocationOutcome
}

/**
 * Last known car location from the background cache (Section 4.5).
 * Implementations must not block on a fresh fix; `NO_LOCATION` means no usable fix is known.
 * A live GPS fix is served at any age while GPS is live; a seeded last-known fix only within
 * two minutes (the same rule as the route-relative search).
 */
interface LocationPort {
    suspend fun currentFix(): LocationOutcome
}
