package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.repository.PlaceRepository
import kotlinx.coroutines.CancellationException

/**
 * Address lookup seam of [SavedPlacesService]: resolves a spoken address into candidates with
 * coordinates; an empty candidate list means nothing matched. The navigation geocode chain
 * (`GeocodeChain`, P3-U4) supplies the production implementation; the P3 integration round wires
 * it. Without it the service reports no candidates, so `set_place{address}` returns `not_found`
 * instead of guessing coordinates.
 */
fun interface AddressLookupSource {
    /** Returns the candidates for [query] (already trimmed and non-blank). */
    suspend fun lookup(query: String): AddressLookupOutcome

    companion object {
        /** Seam that finds nothing; replaced by the geocode chain when wired. */
        val None: AddressLookupSource = AddressLookupSource {
            AddressLookupOutcome.Candidates(candidates = emptyList(), backend = "")
        }
    }
}

/**
 * [SavedPlacesPort] over the existing [PlaceRepository] (Section 4.12, P3-U1).
 *
 * [findSavedPlace] prefers an exact case-insensitive name match and falls back to a contains
 * match. [listSavedPlaces] lists every saved Place for the automation builder guide.
 * [lookupAddress] delegates to the [AddressLookupSource] seam. A repository failure maps to
 * [PortFailure.FAILED]; a missing place is [SavedPlaceOutcome.NotFound].
 */
class SavedPlacesService(
    private val places: PlaceRepository,
    private val addressLookup: AddressLookupSource = AddressLookupSource.None,
) : SavedPlacesPort {

    override suspend fun findSavedPlace(name: String): SavedPlaceOutcome {
        val query = name.trim()
        if (query.isEmpty()) return SavedPlaceOutcome.NotFound
        val all = allPlaces() ?: return SavedPlaceOutcome.Failure(PortFailure.FAILED)
        val exact = all.firstOrNull { it.name.trim().equals(query, ignoreCase = true) }
        val match = exact ?: all.firstOrNull { it.name.contains(query, ignoreCase = true) }
        return match?.let { SavedPlaceOutcome.Found(it.toSavedPlace()) } ?: SavedPlaceOutcome.NotFound
    }

    override suspend fun listSavedPlaces(): SavedPlacesOutcome {
        val all = allPlaces() ?: return SavedPlacesOutcome.Failure(PortFailure.FAILED)
        return SavedPlacesOutcome.Places(all.map { it.toSavedPlace() })
    }

    override suspend fun lookupAddress(query: String): AddressLookupOutcome {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return AddressLookupOutcome.Candidates(candidates = emptyList(), backend = "")
        return try {
            addressLookup.lookup(trimmed)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            AddressLookupOutcome.Failure(PortFailure.FAILED)
        }
    }

    private suspend fun allPlaces(): List<PlaceEntity>? = try {
        places.getAllSnapshot()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Throwable) {
        null
    }

    private fun PlaceEntity.toSavedPlace(): SavedPlace = SavedPlace(
        id = id,
        name = name,
        address = null,
        lat = lat,
        lon = lon,
    )
}
