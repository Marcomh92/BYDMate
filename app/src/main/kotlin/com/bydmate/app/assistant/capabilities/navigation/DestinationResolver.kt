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
import com.bydmate.app.assistant.ports.PLACE_SLOT_HOME
import com.bydmate.app.assistant.ports.PLACE_SLOT_WORK
import com.bydmate.app.assistant.ports.canonicalSlotLabel
import com.bydmate.app.voice.HomeWorkPlaceKeywords
import com.bydmate.app.voice.VoiceLanguage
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

    /**
     * A waypoint-specific ambiguity marker kept for callers that still map it; `navigate` now
     * reports an ambiguous `via` stop as `multiple` candidates like an ambiguous destination.
     */
    WAYPOINT_AMBIGUOUS,
}

/** Outcome of resolving the `to` argument of `navigate` and `travel_time`. */
internal sealed interface DestinationResolution {
    /**
     * One destination; [approximate] is true when it is text the navigator must resolve or a
     * street-level match without an exact house number.
     */
    data class Resolved(val destination: RouteDestination, val approximate: Boolean = false) : DestinationResolution

    data class Candidates(val candidates: List<AddressCandidate>, val backend: String) : DestinationResolution

    data class Failure(val reason: DestinationFailure) : DestinationResolution
}

/**
 * Resolves the `to` argument of `navigate` and `travel_time` in the Section 4.13 order:
 * entity ref, canonical `home`/`work` slot keyword, `lat,lon`, a saved place whose name is
 * exactly the text, localized Home/Work keyword, a saved place whose name contains the text,
 * then free text through the geocode chain of [RouteLauncherPort.resolveAddress].
 *
 * Only an exact saved-place name outranks a Home/Work keyword, so a saved place named like a
 * localized keyword ("Casa", "Office") resolves as that place, while a saved place that merely
 * contains a keyword ("Casablanca", "Office park") never hijacks the slot. The canonical
 * `home`/`work` words always address the slot. The localized Home/Work labels and spoken forms
 * are matched only in the current voice language ([language]) and English, so a bare "Casa"
 * ("Dom", "Werk", "Eve") does not route home or to work unless it is that language's own word.
 *
 * `resolve` returns several candidates for an ambiguous spoken address, including text without
 * a house number that matches several streets or localities. `resolveWaypoint` (a `via` stop)
 * uses the same chain, so an ambiguous stop returns [DestinationResolution.Candidates] and the
 * caller asks the driver like for the destination. A resolved destination that the navigator
 * must resolve as text, or that came from street-level text without a house number, carries
 * [DestinationResolution.Resolved.approximate].
 */
@Suppress("TooManyFunctions") // one resolution order per entry point, split by entity kind
internal class DestinationResolver(
    private val scope: CapabilityScope,
    private val routeLauncher: RouteLauncherPort,
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val contacts: ContactsPort,
    private val language: () -> VoiceLanguage,
) {
    suspend fun resolve(raw: String): DestinationResolution {
        val text = raw.trim()
        if (text.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        EntityRef.parseOrNull(text)?.let { return resolveRef(it) }
        resolveSlotKeyword(canonicalSlotLabel(text))?.let { return it }
        parseCoordinates(text)?.let { (lat, lon) -> return resolvedCoordinates(lat, lon, text) }
        val saved = savedPlaces.findSavedPlace(text)
        exactSavedPlace(saved, text)?.let { return it }
        resolveSlotKeyword(HomeWorkPlaceKeywords.keywordSlot(text, language()))?.let { return it }
        return savedPlaceDestination(saved) ?: resolveFreeText(text)
    }

    suspend fun resolveWaypoint(raw: String): DestinationResolution = resolve(raw)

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
        return textOnly(address, place.name)
    }

    private fun addressDestination(address: Entity.Address): DestinationResolution {
        val formatted = address.formatted.trim()
        if (address.lat != null && address.lon != null) return resolvedCoordinates(address.lat, address.lon, formatted)
        if (formatted.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return textOnly(formatted, formatted)
    }

    private suspend fun contactDestination(contact: Entity.Contact): DestinationResolution {
        val resolved = withAddress(contact)
        val address = resolved.addresses.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DestinationResolution.Failure(DestinationFailure.NO_ADDRESS)
        return when (val outcome = routeLauncher.resolveAddress(address)) {
            is AddressResolveOutcome.Resolved -> resolvedOutcome(outcome)
            is AddressResolveOutcome.Candidates ->
                candidatesOf(outcome.candidates, outcome.backend, address, resolved.name)
            AddressResolveOutcome.Unresolved -> textOnly(address, resolved.name)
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
            textOnly(address, label)
        }

    private fun resolvedOutcome(outcome: AddressResolveOutcome.Resolved): DestinationResolution =
        DestinationResolution.Resolved(
            destination = outcome.destination,
            approximate = outcome.approximate || outcome.destination is RouteDestination.Text,
        )

    private fun textOnly(query: String, label: String): DestinationResolution =
        DestinationResolution.Resolved(RouteDestination.Text(query, label), approximate = true)

    /**
     * Resolves the home or work slot [label] through the place-slot memory; null when [label] is
     * null (the input names no slot).
     */
    private suspend fun resolveSlotKeyword(label: String?): DestinationResolution? {
        if (label == null) return null
        return when (val outcome = memory.placeSlot(label)) {
            is PlaceSlotOutcome.Found -> slotDestination(label, outcome.slot)
            PlaceSlotOutcome.NotSet -> DestinationResolution.Failure(slotNotSet(label))
            is PlaceSlotOutcome.Failure -> DestinationResolution.Failure(mapPortFailure(outcome.reason))
        }
    }

    private fun slotDestination(label: String, slot: PlaceSlot): DestinationResolution {
        val display = if (label == PLACE_SLOT_HOME) "Home" else "Work"
        val address = slot.address?.trim()?.takeIf { it.isNotEmpty() }
        val titled = if (address != null) "$display · $address" else display
        val lat = slot.lat
        val lon = slot.lon
        return when {
            lat != null && lon != null -> resolvedCoordinates(lat, lon, titled)
            address != null -> textOnly(address, titled)
            else -> DestinationResolution.Failure(slotNotSet(label))
        }
    }

    private fun slotNotSet(label: String): DestinationFailure =
        if (label == PLACE_SLOT_HOME) DestinationFailure.HOME_NOT_SET else DestinationFailure.WORK_NOT_SET

    /**
     * The destination of [saved] only when it is the saved Place named exactly like [text]
     * (trimmed, case-insensitive); null otherwise, so a saved place that merely contains the
     * text does not outrank a Home/Work keyword.
     */
    private fun exactSavedPlace(saved: SavedPlaceOutcome, text: String): DestinationResolution? {
        val found = saved as? SavedPlaceOutcome.Found ?: return null
        return if (found.place.name.trim().equals(text, ignoreCase = true)) {
            savedPlaceDestination(found)
        } else {
            null
        }
    }

    /** The destination of a saved-place lookup; null when nothing matched so the chain continues. */
    private fun savedPlaceDestination(saved: SavedPlaceOutcome): DestinationResolution? =
        when (saved) {
            is SavedPlaceOutcome.Found ->
                resolvedCoordinates(saved.place.lat, saved.place.lon, saved.place.name)
            SavedPlaceOutcome.NotFound -> null
            is SavedPlaceOutcome.Failure ->
                if (saved.reason == PortFailure.UNAVAILABLE) {
                    DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
                } else {
                    null
                }
        }

    private suspend fun resolveFreeText(text: String): DestinationResolution {
        return when (val outcome = routeLauncher.resolveAddress(text)) {
            is AddressResolveOutcome.Resolved -> resolvedOutcome(outcome)
            is AddressResolveOutcome.Candidates -> candidatesOf(outcome.candidates, outcome.backend, text, text)
            AddressResolveOutcome.Unresolved -> textOnly(text, text)
            is AddressResolveOutcome.Failure -> when (outcome.reason) {
                PortFailure.UNAVAILABLE -> DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
                else -> textOnly(text, text)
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
            0 -> textOnly(fallbackText, fallbackLabel)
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
            textOnly(candidate.formatted, candidate.formatted)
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
        val COORDINATES = Regex("""(-?\d{1,3}(?:\.\d+)?)\s*[,;]\s*(-?\d{1,3}(?:\.\d+)?)""")
    }
}
