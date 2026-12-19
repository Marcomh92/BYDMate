package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import kotlinx.coroutines.withTimeoutOrNull

/** Why a destination could not be resolved before a route or travel-time request. */
internal enum class DestinationFailure {
    HOME_NOT_SET,
    WORK_NOT_SET,
    NOT_FOUND,
    NO_ADDRESS,
    NO_LOCATION,
    KEY_MISSING,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,

    /** A `via` stop matched several addresses; only `navigate` produces this for its waypoints. */
    WAYPOINT_AMBIGUOUS,
}

/** Outcome of resolving the `to` argument of `navigate` and `travel_time`. */
internal sealed interface DestinationResolution {
    data class Resolved(val destination: RouteDestination) : DestinationResolution

    data class Candidates(val candidates: List<AddressCandidate>, val backend: String) : DestinationResolution

    data class Failure(val reason: DestinationFailure) : DestinationResolution
}

/**
 * Resolves the `to` argument of `navigate` and `travel_time` in the Section 4.13 order:
 * entity ref, `home`/`work` slot, `lat,lon`, saved place name, then free text through the
 * geocode chain of [RouteLauncherPort.resolveAddress].
 *
 * `resolve` returns several candidates for an ambiguous spoken address; `resolveWaypoint`
 * (a `via` stop) never asks: unresolved text goes straight to the navigator, and a ref whose
 * address geocodes to several candidates falls back to the first candidate as text.
 */
@Suppress("TooManyFunctions") // one resolution order per entry point, split by entity kind
internal class DestinationResolver(
    private val scope: CapabilityScope,
    private val routeLauncher: RouteLauncherPort,
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val contacts: ContactsPort,
) {
    suspend fun resolve(raw: String): DestinationResolution {
        val text = raw.trim()
        if (text.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        EntityRef.parseOrNull(text)?.let { return resolveRef(it) }
        resolveSlotKeyword(text)?.let { return it }
        parseCoordinates(text)?.let { (lat, lon) -> return resolvedCoordinates(lat, lon, text) }
        resolveSavedPlace(text)?.let { return it }
        return resolveFreeText(text)
    }

    suspend fun resolveWaypoint(raw: String): DestinationResolution {
        val text = raw.trim()
        if (text.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        EntityRef.parseOrNull(text)?.let { return waypointOf(resolveRef(it)) }
        resolveSlotKeyword(text)?.let { return it }
        parseCoordinates(text)?.let { (lat, lon) -> return resolvedCoordinates(lat, lon, text) }
        resolveSavedPlace(text)?.let { return it }
        return DestinationResolution.Resolved(RouteDestination.Text(text, text))
    }

    /** A waypoint never asks: several address candidates fall back to the first candidate as text. */
    private fun waypointOf(resolved: DestinationResolution): DestinationResolution {
        if (resolved !is DestinationResolution.Candidates) return resolved
        val first = resolved.candidates.firstOrNull()?.formatted
            ?: return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return DestinationResolution.Resolved(RouteDestination.Text(first, first))
    }

    private suspend fun resolveRef(ref: EntityRef): DestinationResolution {
        if (ref.isRoute) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return when (val entity = scope.entities.get(ref)) {
            is Entity.Place -> placeDestination(entity)
            is Entity.Address -> addressDestination(entity)
            is Entity.Contact -> contactDestination(entity)
            is Entity.Weather, null -> DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        }
    }

    private fun placeDestination(place: Entity.Place): DestinationResolution {
        if (place.lat != null && place.lon != null) return resolvedCoordinates(place.lat, place.lon, place.name)
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return DestinationResolution.Resolved(RouteDestination.Text(address, place.name))
    }

    private fun addressDestination(address: Entity.Address): DestinationResolution {
        val formatted = address.formatted.trim()
        if (address.lat != null && address.lon != null) return resolvedCoordinates(address.lat, address.lon, formatted)
        if (formatted.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return DestinationResolution.Resolved(RouteDestination.Text(formatted, formatted))
    }

    private suspend fun contactDestination(contact: Entity.Contact): DestinationResolution {
        val resolved = withAddress(contact)
        val address = resolved.addresses.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DestinationResolution.Failure(DestinationFailure.NO_ADDRESS)
        return when (val outcome = routeLauncher.resolveAddress(address)) {
            is AddressResolveOutcome.Resolved -> DestinationResolution.Resolved(outcome.destination)
            is AddressResolveOutcome.Candidates ->
                candidatesOf(outcome.candidates, outcome.backend, address, resolved.name)
            AddressResolveOutcome.Unresolved ->
                DestinationResolution.Resolved(RouteDestination.Text(address, resolved.name))
            is AddressResolveOutcome.Failure -> addressFailure(outcome.reason, address, resolved.name)
        }
    }

    /** Upgrades a contact summary to its addresses within the detail budget; on failure keeps the summary. */
    private suspend fun withAddress(contact: Entity.Contact): Entity.Contact {
        val lookupKey = contact.lookupKey
        if (contact.addresses.isNotEmpty() || contact.level == EntityLevel.DETAIL || lookupKey == null) return contact
        val outcome = withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) { contacts.details(lookupKey) }
        if (outcome !is ContactDetailsOutcome.Found) return contact
        val detail = Entity.Contact(
            ref = contact.ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance(contact.provenance.tool, outcome.backend, scope.turnId),
            name = outcome.contact.name,
            lookupKey = outcome.contact.providerId,
            numbers = outcome.contact.numbers,
            addresses = outcome.contact.addresses,
            photoUri = outcome.contact.photoUri,
        )
        return scope.entities.upgrade(detail) as? Entity.Contact ?: contact
    }

    private fun addressFailure(reason: PortFailure, address: String, label: String): DestinationResolution =
        if (reason == PortFailure.UNAVAILABLE) {
            DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
        } else {
            DestinationResolution.Resolved(RouteDestination.Text(address, label))
        }

    /** Resolves `home` or `work` through the place-slot memory; null when [text] names no slot. */
    private suspend fun resolveSlotKeyword(text: String): DestinationResolution? {
        val label = normalizePlaceSlotLabel(text)
        if (label != LABEL_HOME && label != LABEL_WORK) return null
        return when (val outcome = memory.placeSlot(label)) {
            is PlaceSlotOutcome.Found -> slotDestination(label, outcome.slot)
            PlaceSlotOutcome.NotSet -> DestinationResolution.Failure(slotNotSet(label))
            is PlaceSlotOutcome.Failure -> DestinationResolution.Failure(mapPortFailure(outcome.reason))
        }
    }

    private fun slotDestination(label: String, slot: PlaceSlot): DestinationResolution {
        val display = if (label == LABEL_HOME) "Home" else "Work"
        val address = slot.address?.trim()?.takeIf { it.isNotEmpty() }
        val titled = if (address != null) "$display · $address" else display
        val lat = slot.lat
        val lon = slot.lon
        return when {
            lat != null && lon != null -> resolvedCoordinates(lat, lon, titled)
            address != null -> DestinationResolution.Resolved(RouteDestination.Text(address, titled))
            else -> DestinationResolution.Failure(slotNotSet(label))
        }
    }

    private fun slotNotSet(label: String): DestinationFailure =
        if (label == LABEL_HOME) DestinationFailure.HOME_NOT_SET else DestinationFailure.WORK_NOT_SET

    /** Resolves a saved place name; null when none matched so the caller continues the chain. */
    private suspend fun resolveSavedPlace(text: String): DestinationResolution? {
        return when (val outcome = savedPlaces.findSavedPlace(text)) {
            is SavedPlaceOutcome.Found ->
                resolvedCoordinates(outcome.place.lat, outcome.place.lon, outcome.place.name)
            SavedPlaceOutcome.NotFound -> null
            is SavedPlaceOutcome.Failure ->
                if (outcome.reason == PortFailure.UNAVAILABLE) {
                    DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
                } else {
                    null
                }
        }
    }

    private suspend fun resolveFreeText(text: String): DestinationResolution {
        return when (val outcome = routeLauncher.resolveAddress(text)) {
            is AddressResolveOutcome.Resolved -> DestinationResolution.Resolved(outcome.destination)
            is AddressResolveOutcome.Candidates -> candidatesOf(outcome.candidates, outcome.backend, text, text)
            AddressResolveOutcome.Unresolved -> DestinationResolution.Resolved(RouteDestination.Text(text, text))
            is AddressResolveOutcome.Failure -> when (outcome.reason) {
                PortFailure.UNAVAILABLE -> DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
                else -> DestinationResolution.Resolved(RouteDestination.Text(text, text))
            }
        }
    }

    private fun candidatesOf(
        candidates: List<AddressCandidate>,
        backend: String,
        fallbackText: String,
        fallbackLabel: String,
    ): DestinationResolution {
        val cleaned = candidates.mapNotNull { candidate ->
            candidate.formatted.trim().takeIf { it.isNotEmpty() }?.let { candidate.copy(formatted = it) }
        }
        return when (cleaned.size) {
            0 -> DestinationResolution.Resolved(RouteDestination.Text(fallbackText, fallbackLabel))
            1 -> singleCandidate(cleaned.single())
            else -> DestinationResolution.Candidates(cleaned, backend)
        }
    }

    private fun singleCandidate(candidate: AddressCandidate): DestinationResolution {
        val lat = candidate.lat
        val lon = candidate.lon
        return if (lat != null && lon != null) {
            resolvedCoordinates(lat, lon, candidate.formatted)
        } else {
            DestinationResolution.Resolved(RouteDestination.Text(candidate.formatted, candidate.formatted))
        }
    }

    private fun resolvedCoordinates(lat: Double, lon: Double, label: String): DestinationResolution =
        DestinationResolution.Resolved(RouteDestination.Coordinates(lat, lon, label))

    private fun parseCoordinates(text: String): Pair<Double, Double>? {
        val match = COORDINATES.matchEntire(text) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    private fun mapPortFailure(reason: PortFailure): DestinationFailure = when (reason) {
        PortFailure.NO_LOCATION -> DestinationFailure.NO_LOCATION
        PortFailure.KEY_MISSING -> DestinationFailure.KEY_MISSING
        PortFailure.TIMEOUT -> DestinationFailure.TIMEOUT
        PortFailure.UNAVAILABLE -> DestinationFailure.UNAVAILABLE
        PortFailure.NOT_FOUND -> DestinationFailure.NOT_FOUND
        else -> DestinationFailure.FAILED
    }

    private companion object {
        const val LABEL_HOME = "home"
        const val LABEL_WORK = "work"
        val COORDINATES = Regex("""(-?\d{1,3}(?:\.\d+)?)\s*[,;]\s*(-?\d{1,3}(?:\.\d+)?)""")
    }
}
