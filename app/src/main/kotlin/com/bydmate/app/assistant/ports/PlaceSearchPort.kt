package com.bydmate.app.assistant.ports

/**
 * One place as the place backend returned it (Section 4.7).
 *
 * Unknown values stay null and are never invented: a missing address, opening hours, phone or
 * coordinate lets the tool omit the field instead of guessing.
 */
data class PlaceRecord(
    /** Backend identifier used to fetch full details; null when the backend has none. */
    val providerId: String? = null,
    val name: String,
    val address: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Dialable business phone; null when the backend gave none or the number is undialable. */
    val phone: String? = null,
    /** Today's opening hours as returned or parsed; null when unknown. */
    val hours: String? = null,
    val openNow: Boolean? = null,
    val closesAt: String? = null,
    val opensAt: String? = null,
    val distanceKm: Double? = null,
    /** Driving minutes from the car when a cheap estimate was available; omitted otherwise. */
    val travelMin: Int? = null,
    /** Extra driving minutes for a route search when the place lies off the route. */
    val detourMin: Int? = null,
)

/** A place search request; the service owns location, route and backend policy (`poi_source`). */
data class PlaceSearchRequest(
    val query: String,
    /** Where to search: around the car, along the active route, or near its destination; ignored when [area] is non-blank. */
    val near: PlaceNear = PlaceNear.HERE,
    /** Town, district or street to anchor the search in; when non-blank, [near] is ignored. */
    val area: String? = null,
    val openNow: Boolean = false,
    /** Maximum matches to return; the tool asks for at most five. */
    val limit: Int = 5,
)

/** Request for the full details of one earlier match. */
data class PlaceDetailsRequest(
    val providerId: String,
    val name: String,
    val address: String? = null,
    /**
     * Latitude of the earlier match when known. Anchors the lookup where the match was found
     * (an `area`, `route` or `destination` search), so a ref resolves even when the car is far
     * away; null leaves the implementation anchored at the car's live position.
     */
    val lat: Double? = null,
    /** Longitude of the earlier match when known; see [lat]. */
    val lon: Double? = null,
)

/** Outcome of a place search; an empty [PlaceSearchOutcome.Matches.places] list means nothing matched. */
sealed interface PlaceSearchOutcome {
    /**
     * Matches ordered nearest first (detour for route searches) with closed places last;
     * [totalFound] is the count before [PlaceSearchRequest.limit] capped the list, [backend]
     * names the provider that answered and [hint] is optional model-facing guidance when the
     * results were not searched exactly where the request asked (for example a route search
     * without a corridor that fell back to the destination or to the car).
     */
    data class Matches(
        val places: List<PlaceRecord>,
        val totalFound: Int,
        val backend: String,
        val hint: String? = null,
    ) : PlaceSearchOutcome

    data class Failure(val reason: PortFailure) : PlaceSearchOutcome
}

/** Outcome of a full-details lookup for one place. */
sealed interface PlaceDetailsOutcome {
    data class Found(val place: PlaceRecord, val backend: String) : PlaceDetailsOutcome

    data class Failure(val reason: PortFailure) : PlaceDetailsOutcome
}

/**
 * Place lookup over the existing place backends (Section 4.7; INV-317 and the `poi_source`
 * part of INV-322 stay unchanged).
 *
 * Implementations own the backend policy, the location and route context behind
 * [PlaceSearchRequest.near], and the summary enrichment (open status, distance, cheap travel
 * time, detour). Implemented in P3-U2 by `PlaceSearchService`; until then the port is bound to an
 * unavailable stub.
 */
interface PlaceSearchPort {
    /** Searches places for [request]; a single match is the tool's `found`, several are `multiple`. */
    suspend fun search(request: PlaceSearchRequest): PlaceSearchOutcome

    /** Fetches full details for one earlier match, including its dialable phone when known. */
    suspend fun details(request: PlaceDetailsRequest): PlaceDetailsOutcome
}
