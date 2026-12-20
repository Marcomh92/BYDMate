package com.bydmate.app.assistant.ports

/** A saved Place from the existing Place repository; coordinates are always present (Room schema). */
data class SavedPlace(
    val id: Long,
    val name: String,
    val address: String? = null,
    val lat: Double,
    val lon: Double,
)

/** Outcome of finding one saved Place by name. */
sealed interface SavedPlaceOutcome {
    data class Found(val place: SavedPlace) : SavedPlaceOutcome

    data object NotFound : SavedPlaceOutcome

    data class Failure(val reason: PortFailure) : SavedPlaceOutcome
}

/** Outcome of listing the saved Places. */
sealed interface SavedPlacesOutcome {
    data class Places(val places: List<SavedPlace>) : SavedPlacesOutcome

    data class Failure(val reason: PortFailure) : SavedPlacesOutcome
}

/**
 * Address candidates for a spoken address; an empty [AddressLookupOutcome.Candidates.candidates]
 * list means nothing matched.
 */
sealed interface AddressLookupOutcome {
    data class Candidates(val candidates: List<AddressCandidate>, val backend: String) : AddressLookupOutcome

    data class Failure(val reason: PortFailure) : AddressLookupOutcome
}

/**
 * Saved places and address lookup for `navigate` and `set_place` (Sections 4.12, 4.13).
 * Implemented in P3-U1 by `SavedPlacesService` over `PlaceRepository`.
 */
interface SavedPlacesPort {
    /**
     * Finds a saved Place by name: an exact case-insensitive match first, then a contains match.
     * A caller that gives [name] another meaning (such as a Home/Work keyword) must compare the
     * returned [SavedPlace.name] with [name] before preferring it over that meaning.
     */
    suspend fun findSavedPlace(name: String): SavedPlaceOutcome

    /** All saved places, for the automation builder guide. */
    suspend fun listSavedPlaces(): SavedPlacesOutcome

    /** Resolves a spoken address to candidates with coordinates when geocoding succeeds. */
    suspend fun lookupAddress(query: String): AddressLookupOutcome
}
