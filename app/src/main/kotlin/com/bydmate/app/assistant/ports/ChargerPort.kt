package com.bydmate.app.assistant.ports

/**
 * A charger search request (Section 4.7).
 *
 * Implementations filter stations by the car's configured connector (`charge_connector`), so a
 * station is only returned when it has a connector that fits the car; [near] and [area] follow
 * the same rules as [PlaceSearchRequest]: [near] is ignored when [area] is non-blank.
 */
data class ChargerQuery(
    /** Where to search: around the car, along the active route, or near its destination; ignored when [area] is non-blank. */
    val near: PlaceNear = PlaceNear.HERE,
    /** Town, district or street to anchor the search in; when non-blank, [near] is ignored. */
    val area: String? = null,
    /** Operator the driver named (for example `Fastned`); null when unnamed. */
    val network: String? = null,
    /** Minimum connector power in kW; null when the driver gave none. */
    val minKw: Int? = null,
    /** Maximum stations to return; the tool asks for at most five. */
    val limit: Int = 5,
)

/** One charging station as the charger backend returned it. */
data class ChargerRecord(
    val providerId: String? = null,
    val name: String,
    val address: String? = null,
    val operator: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Highest power among the connectors that fit the car; null when unknown. */
    val powerKw: Double? = null,
    /** Free connectors that fit the car; null when the source does not report occupancy. */
    val freeConnectors: Int? = null,
    val distanceKm: Double? = null,
    /** Extra driving minutes for a route search when the station lies off the route. */
    val detourMin: Int? = null,
)

/** Outcome of a charger search; an empty [ChargerSearchOutcome.Matches.stations] list means nothing matched. */
sealed interface ChargerSearchOutcome {
    /**
     * Stations ordered nearest first (detour for route searches); [totalFound] is the count
     * before [ChargerQuery.limit] capped the list, [backend] names the source that answered and
     * [hint] is optional model-facing guidance when the stations were not searched exactly where
     * the request asked (for example a route search without a corridor that fell back to the
     * destination or to the car).
     */
    data class Matches(
        val stations: List<ChargerRecord>,
        val totalFound: Int,
        val backend: String,
        val hint: String? = null,
    ) : ChargerSearchOutcome

    data class Failure(val reason: PortFailure) : ChargerSearchOutcome
}

/** Charger search over the existing charger backends, filtered by the car's connector (P3-U2). */
interface ChargerPort {
    suspend fun search(query: ChargerQuery): ChargerSearchOutcome
}
