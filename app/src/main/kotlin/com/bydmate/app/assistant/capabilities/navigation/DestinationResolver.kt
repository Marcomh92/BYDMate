@file:Suppress("TooManyFunctions") // one destination resolver per entity kind plus the shared place/address helpers

package com.bydmate.app.assistant.capabilities.navigation

import android.util.Log
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.effectiveCalendarDetailLevel
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.LinkCalendarCache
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
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.assistant.ports.shouldRouteAddressByText
import com.bydmate.app.assistant.ports.shouldRouteSlotByText
import com.bydmate.app.assistant.tools.ToolClock
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.voice.HomeWorkPlaceKeywords
import com.bydmate.app.voice.VoiceLanguage
import java.time.ZoneId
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
     * One destination; [approximate] is true when the destination is text the navigator must
     * resolve, or when the match is not exact under D3.2 (anything other than a house-number
     * query matched at `HOUSE` precision).
     *
     * [candidate] is the single geocode candidate this destination came from and [backend] the
     * geocode source that produced it; both are null when no address chain resolved the
     * destination (a ref, a Home/Work slot, `lat,lon`, a saved place, or an unresolved text
     * fallback). `navigate mode=add_stop` registers [candidate] as an address ref so a D2.6
     * follow-up can reuse the stop.
     */
    data class Resolved(
        val destination: RouteDestination,
        val approximate: Boolean = false,
        val candidate: AddressCandidate? = null,
        val backend: String? = null,
        /** Provenance of the destination's source data (D-9); phone contact/event/address routes are scrubbed. */
        val origin: ContentOrigin = ContentOrigin.CAR,
    ) : DestinationResolution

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
 * must resolve as text, or whose match is not exact under D3.2 (a house-number query matched
 * below [AddressPrecision.HOUSE]), carries [DestinationResolution.Resolved.approximate]; a
 * single-result address-chain resolution also carries its candidate and backend there (D2.6).
 *
 * Home/Work slots follow the routing rule of D3.4: on Google Maps ([navigatorId]), a slot whose
 * address contains a house number and whose coordinates are not `EXACT`/`HOUSE` (including
 * legacy slots) routes by the address text, so Maps geocodes the full address itself; every
 * other case keeps coordinates-first. Each slot resolution logs its shape (coordinates presence,
 * coordinate precision, house-number presence), never the address or coordinates (D3.6).
 *
 * The same D3.4 text rule covers every non-slot resolution on Google Maps: a house-number query
 * matched below [AddressPrecision.HOUSE] routes by the original query text instead of the
 * match's coordinates, so a town-centre or street match cannot send the driver to the wrong
 * point. That applies to free text, a contact address, a single geocode candidate and an
 * address ref; non-Google navigators and `HOUSE` matches keep coordinates-first. A
 * non-house-number address still routes by coordinates, whose provenance (street or area match)
 * [RouteDestination.Coordinates] does not carry (BUG-032).
 *
 * With [resolveByMs] set, an address lookup not answered by then counts as timed out, so the
 * text itself is routed and time is left for the launch.
 */
@Suppress("TooManyFunctions", "LongParameterList") // per-entry-point resolution order; + navigatorId and eventDetail seams (D3.4, D-13)
internal class DestinationResolver(
    private val scope: CapabilityScope,
    private val routeLauncher: RouteLauncherPort,
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val contacts: ContactsPort,
    private val language: () -> VoiceLanguage,
    /** Configured navigator id from `AssistantSettings.routeNavigator`; decides D3.4. */
    private val navigatorId: () -> String = { RouteNavigatorUris.GOOGLE },
    /** Effective detail level of [Entity.Event]'s calendar (D-13): `busy` has no place to route to. */
    private val eventDetail: (Entity.Event) -> CalendarDetailLevel = { CalendarDetailLevel.FULL },
    /** Phone calendar zone for the event projection (D-4). */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    /** [ToolClock.System] time at which address lookups are abandoned; null never abandons one. */
    private val resolveByMs: Long? = null,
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
            is Entity.Place -> placeDestination(entity).withOrigin(ContentOrigin.CAR)
            is Entity.Address -> addressDestination(entity).withOrigin(ContentOrigin.PHONE)
            // A contact's name and address are text someone else may have written.
            is Entity.Contact -> contactDestination(entity).withOrigin(ContentOrigin.THIRD_PARTY)
            is Entity.Event -> eventDestination(entity).withOrigin(ContentOrigin.PHONE)
            is Entity.Weather, is Entity.Reminder, is Entity.Thread, null ->
                DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        }
    }

    /** Stamps [origin] on a resolved destination; candidates, failures and existing marks merge. */
    private fun DestinationResolution.withOrigin(origin: ContentOrigin): DestinationResolution = when (this) {
        is DestinationResolution.Resolved -> copy(origin = this.origin.merge(origin))
        else -> this
    }

    /**
     * An event ref routes to the event's place as projected at its calendar's detail level
     * (D-13, Section 4.4.4): coordinates when geocoded, otherwise its location text
     * (approximate). A `busy` event shows only "Busy" and the time, so it returns
     * [DestinationFailure.NO_LOCATION] like an online meeting - an event whose location is
     * empty or just a meeting link or marker (D-11). The label is always the neutral
     * [APPOINTMENT_ROUTE_LABEL] (O-3): the event's title never leaves the car or reaches a
     * navigator label.
     */
    private fun eventDestination(event: Entity.Event): DestinationResolution {
        val projected = CalendarEventProjection.project(event, eventDetail(event), zone())
        if (projected.isBusyOnly) return DestinationResolution.Failure(DestinationFailure.NO_LOCATION)
        if (CalendarLeaveByResolver.isOnline(projected.location, event.online)) {
            return DestinationResolution.Failure(DestinationFailure.NO_LOCATION)
        }
        val location = projected.location?.trim()?.takeIf { it.isNotEmpty() }
        if (event.lat != null && event.lon != null) {
            return resolvedCoordinates(event.lat, event.lon, APPOINTMENT_ROUTE_LABEL)
        }
        if (location == null) return DestinationResolution.Failure(DestinationFailure.NO_LOCATION)
        return textOnly(location, APPOINTMENT_ROUTE_LABEL)
    }

    private fun placeDestination(place: Entity.Place): DestinationResolution {
        if (place.lat != null && place.lon != null) return resolvedCoordinates(place.lat, place.lon, place.name)
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return textOnly(address, place.name)
    }

    /** An address ref; on Google a house-number address below HOUSE precision routes by its text. */
    private fun addressDestination(address: Entity.Address): DestinationResolution {
        val formatted = address.formatted.trim()
        if (address.lat != null && address.lon != null) {
            if (shouldRouteAddressByText(navigatorId(), formatted, address.precision)) {
                return textOnly(formatted, formatted)
            }
            val exact = hasHouseNumber(formatted) && address.precision == AddressPrecision.HOUSE
            return DestinationResolution.Resolved(
                RouteDestination.Coordinates(address.lat, address.lon, formatted),
                approximate = !exact,
            )
        }
        if (formatted.isEmpty()) return DestinationResolution.Failure(DestinationFailure.NOT_FOUND)
        return textOnly(formatted, formatted)
    }

    private suspend fun contactDestination(contact: Entity.Contact): DestinationResolution {
        val resolved = withAddress(contact)
        val address = resolved.addresses.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return DestinationResolution.Failure(DestinationFailure.NO_ADDRESS)
        return when (val outcome = resolveAddress(address)) {
            is AddressResolveOutcome.Resolved -> resolvedOutcome(outcome, address)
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

    /**
     * The destination of a single geocode outcome for [query]; on Google a house-number query
     * matched below [AddressPrecision.HOUSE] routes by [query] text (D3.4).
     */
    private fun resolvedOutcome(
        outcome: AddressResolveOutcome.Resolved,
        query: String,
    ): DestinationResolution {
        if (shouldRouteAddressByText(navigatorId(), query, outcome.precision)) {
            return routedByText(query, outcome.precision, outcome.backend)
        }
        return DestinationResolution.Resolved(
            destination = outcome.destination,
            approximate = outcome.approximate || outcome.destination is RouteDestination.Text,
            candidate = when (val destination = outcome.destination) {
                is RouteDestination.Coordinates -> AddressCandidate(
                    formatted = destination.label,
                    lat = destination.lat,
                    lon = destination.lon,
                    precision = outcome.precision,
                )
                is RouteDestination.Text -> AddressCandidate(
                    formatted = destination.label,
                    precision = outcome.precision,
                )
            },
            backend = outcome.backend,
        )
    }

    /**
     * Routes [query] by text on Google when the match [precision] is not HOUSE, keeping a
     * text-only candidate at that precision for `add_stop` reuse (D3.4). The candidate carries
     * the discarded match's [precision] only to record that the original match was weaker than
     * HOUSE; its coordinates are never reused.
     */
    private fun routedByText(
        query: String,
        precision: AddressPrecision,
        backend: String,
    ): DestinationResolution =
        DestinationResolution.Resolved(
            destination = RouteDestination.Text(query, query),
            approximate = true,
            candidate = AddressCandidate(formatted = query, precision = precision),
            backend = backend,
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
        val routeByText = shouldRouteSlotByText(navigatorId(), address, slot.coordPrecision)
        Log.i(
            TAG,
            "slot route: has_coords=${lat != null && lon != null} " +
                "coord_precision=${slot.coordPrecision ?: NONE_PRECISION} " +
                "has_house_number=${hasHouseNumber(address.orEmpty())} route_by_text=$routeByText",
        )
        return when {
            routeByText && address != null -> textOnly(address, titled)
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
        return when (val outcome = resolveAddress(text)) {
            is AddressResolveOutcome.Resolved -> resolvedOutcome(outcome, text)
            is AddressResolveOutcome.Candidates -> candidatesOf(outcome.candidates, outcome.backend, text, text)
            AddressResolveOutcome.Unresolved -> textOnly(text, text)
            is AddressResolveOutcome.Failure -> when (outcome.reason) {
                PortFailure.UNAVAILABLE -> DestinationResolution.Failure(DestinationFailure.UNAVAILABLE)
                else -> textOnly(text, text)
            }
        }
    }

    private suspend fun resolveAddress(query: String): AddressResolveOutcome {
        val endMs = resolveByMs ?: return routeLauncher.resolveAddress(query)
        val budgetMs = (endMs - ToolClock.System.nowMs()).coerceAtLeast(0L)
        return withTimeoutOrNull(budgetMs) { routeLauncher.resolveAddress(query) }
            ?: AddressResolveOutcome.Failure(PortFailure.TIMEOUT)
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
            1 -> singleCandidate(cleaned.single(), fallbackText, backend)
            else -> DestinationResolution.Candidates(cleaned, backend)
        }
    }

    /**
     * One candidate for [query]; on Google a house-number query matched below HOUSE routes by
     * [query] text (D3.4), and the match is exact only for a house-number query matched at HOUSE
     * (D3.2).
     */
    private fun singleCandidate(
        candidate: AddressCandidate,
        query: String,
        backend: String,
    ): DestinationResolution {
        if (shouldRouteAddressByText(navigatorId(), query, candidate.precision)) {
            return routedByText(query, candidate.precision, backend)
        }
        val lat = candidate.lat
        val lon = candidate.lon
        if (lat == null || lon == null) {
            return DestinationResolution.Resolved(
                RouteDestination.Text(candidate.formatted, candidate.formatted),
                approximate = true,
                candidate = candidate,
                backend = backend,
            )
        }
        val exact = hasHouseNumber(query) && candidate.precision == AddressPrecision.HOUSE
        return DestinationResolution.Resolved(
            RouteDestination.Coordinates(lat, lon, candidate.formatted),
            approximate = !exact,
            candidate = candidate,
            backend = backend,
        )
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
        const val TAG = "DestinationResolver"

        /** Log placeholder for a slot without a stored coordinate precision. */
        const val NONE_PRECISION = "none"

        val COORDINATES = Regex("""(-?\d{1,3}(?:\.\d+)?)\s*[,;]\s*(-?\d{1,3}(?:\.\d+)?)""")
    }
}

/**
 * The per-event detail lookup for [DestinationResolver] from [settings]'s stored calendar
 * levels and the cached calendars (D-13, G6). With no [cache] wired the stored levels and
 * restricted accounts still apply, with an empty calendar list.
 */
internal fun eventDetailLookup(
    settings: AssistantSettings,
    cache: LinkCalendarCache?,
): (Entity.Event) -> CalendarDetailLevel = { event ->
    effectiveCalendarDetailLevel(settings, event.calendarId, cache?.calendars?.value.orEmpty())
}
