package com.bydmate.app.assistant.ports

/** A position fix of the car in WGS-84 degrees. */
data class GeoFix(val lat: Double, val lon: Double)

/** Outcome of reading the car's location. */
sealed interface LocationOutcome {
    data class Fix(val fix: GeoFix) : LocationOutcome

    data class Failure(val reason: PortFailure) : LocationOutcome
}

/**
 * Last known car location from the background cache (Section 4.5).
 * Implementations must not block on a fresh fix; `NO_LOCATION` means no fix is known.
 */
interface LocationPort {
    suspend fun currentFix(): LocationOutcome
}
