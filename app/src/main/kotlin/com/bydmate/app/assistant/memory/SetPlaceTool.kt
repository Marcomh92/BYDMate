package com.bydmate.app.assistant.memory

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.navigation.registerAddressCandidates
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.COORD_PRECISION_HOUSE
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.assistant.ports.keepsSlotCoordinates
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `set_place` (Section 4.7, Section 4.12, Appendix A). */
enum class SetPlaceStatus {
    SAVED,
    MULTIPLE,
    BLOCKED_UNTRUSTED,
    MEMORY_FULL,
    NOT_FOUND,
    NO_LOCATION,
    KEY_MISSING,
    TIMEOUT,
    NOT_IN_AUTOMATION,
    UNAVAILABLE,
    FAILED,
}

/**
 * `set_place`: saves or changes `home`, `work` or another named place (Section 4.12, Appendix A).
 *
 * Exactly one source is accepted: a place or address `ref`, an `address` resolved through
 * [SavedPlacesPort] (several candidates return `multiple` with `a<n>` refs), or `here:true` for
 * the car's current location from [LocationPort]. `here:true` accepts only a live GPS fix
 * (`GeoFix.isLive`); a seeded last-known fix is refused with `no_location` so no stale
 * coordinates are saved. The `MemoryWriteGuard` runs before any write; a slot with coordinates
 * is linked to a saved Place by the port. `name` is normalized with [normalizePlaceSlotLabel],
 * so `Home` and `home` address the same slot. A save that would push the DRIVER MEMORY block
 * past its budget returns `memory_full` with the oldest fact ids as the hint, like `remember`.
 *
 * Slot coordinates carry a precision (D3.3): `EXACT` for `here:true` and a place ref, `HOUSE`
 * for a house-level geocode match. A house-number address whose match is weaker than HOUSE is
 * saved as address text only (no coordinates), so the navigator geocodes the full address
 * itself (D3.4). The `saved` result reports `has_coordinates` and, when the slot is not an
 * exact point, `approximate:true`.
 */
@Suppress("TooManyFunctions") // one function per source (ref, address, here) and per slot-write rule
class SetPlaceTool @Inject constructor(
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val location: LocationPort,
) : Tool {
    override val name: String = "set_place"

    override val description: String =
        "Save or change home, work or another named place. Give one of: ref (a place or address " +
            "ref), address (as the driver said it), here:true (the car's live GPS location; not " +
            "available from a stale fix). May return multiple address candidates: ask which, " +
            "then call again with its ref."

    override val schema: ToolSchema = ToolSchema {
        string("name", "home, work, or a short label such as gym", maxLength = 40)
        string("ref")
        string("address", maxLength = 160)
        boolean("here")
        required("name")
        exactlyOneOf("ref", "address", "here:true")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        timeoutMs = 10_000L,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        when (scope.memoryGuard.check(ctx.origin.toActionOrigin())) {
            MemoryWriteDecision.BLOCKED_UNTRUSTED ->
                return ToolResult.fail(SetPlaceStatus.BLOCKED_UNTRUSTED, hint = BLOCKED_UNTRUSTED_HINT)
            MemoryWriteDecision.DENIED_AUTOMATION ->
                return ToolResult.fail(SetPlaceStatus.NOT_IN_AUTOMATION, hint = NOT_IN_AUTOMATION_HINT)
            MemoryWriteDecision.ALLOWED -> Unit
        }
        val label = normalizePlaceSlotLabel(args.string("name").orEmpty())
        if (label.isEmpty()) return ToolResult.invalidArgs("Parameter \"name\" must not be blank.")
        val source = scope.driverSource.take(MAX_SOURCE_LENGTH).trim()
        val ref = args.string("ref")?.trim()
        val address = args.string("address")?.trim()
        return when {
            ref != null -> saveFromRef(label, ref, source, scope)
            address != null -> saveFromAddress(label, address, source, scope)
            args.boolean("here") == true -> saveHere(label, source)
            else -> ToolResult.invalidArgs("Provide exactly one of \"ref\", \"address\" or \"here:true\".")
        }
    }

    private suspend fun saveFromRef(
        label: String,
        rawRef: String,
        source: String,
        scope: CapabilityScope,
    ): ToolResult {
        val ref = EntityRef.parseOrNull(rawRef)
            ?: return ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = REF_HINT)
        val slotSave = when (val entity = scope.entities.get(ref)) {
            is Entity.Place -> placeWrite(label, entity, source)
            is Entity.Address -> addressWrite(label, entity, source)
            else -> return ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = REF_HINT)
        }
        return save(slotSave)
    }

    /** Uses the place address when known; a place without coordinates keeps its name as text. */
    private fun placeWrite(label: String, place: Entity.Place, source: String): SlotSave {
        val hasCoordinates = place.lat != null && place.lon != null
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (hasCoordinates) null else place.name.trim().takeIf { it.isNotEmpty() }
        val write = PlaceSlotWrite(
            label = label,
            address = address,
            lat = if (hasCoordinates) place.lat else null,
            lon = if (hasCoordinates) place.lon else null,
            source = source,
            coordPrecision = if (hasCoordinates) COORD_PRECISION_EXACT else null,
        )
        return SlotSave(write, approximate = !hasCoordinates)
    }

    /**
     * Slot save for an address ref (D3.3): the picked candidate's formatted text is the slot
     * address, and its precision drives the coordinate and `HOUSE` decisions via [addressSlotSave].
     */
    private fun addressWrite(label: String, address: Entity.Address, source: String): SlotSave {
        val formatted = address.formatted.trim().takeIf { it.isNotEmpty() }
        val match = AddressMatch(
            addressText = formatted,
            numberText = formatted.orEmpty(),
            lat = address.lat,
            lon = address.lon,
            precision = address.precision,
        )
        return addressSlotSave(label, source, match)
    }

    /**
     * The one slot-write rule for geocoded addresses (D3.2, D3.3). Coordinates are kept only
     * when both are present and [keepsSlotCoordinates] allows them, so a house-number
     * [AddressMatch.numberText] from a source weaker than `HOUSE` saves the address text only.
     * Kept coordinates carry `HOUSE` precision whenever the match itself is house-level
     * ([AddressPrecision.HOUSE]), independent of whether the text has a house number. The save
     * is exact only for a house-number text matched at `HOUSE`.
     */
    private fun addressSlotSave(label: String, source: String, match: AddressMatch): SlotSave {
        val keepCoordinates = keepsSlotCoordinates(match.numberText, match.precision.name)
        val hasCoordinates = keepCoordinates && match.lat != null && match.lon != null
        val houseMatch = hasCoordinates && match.precision == AddressPrecision.HOUSE
        val houseExact = houseMatch && hasHouseNumber(match.numberText)
        val write = PlaceSlotWrite(
            label = label,
            address = match.addressText,
            lat = if (hasCoordinates) match.lat else null,
            lon = if (hasCoordinates) match.lon else null,
            source = source,
            coordPrecision = if (houseMatch) COORD_PRECISION_HOUSE else null,
        )
        return SlotSave(write, approximate = !houseExact)
    }

    private suspend fun saveFromAddress(
        label: String,
        address: String,
        source: String,
        scope: CapabilityScope,
    ): ToolResult {
        if (address.isEmpty()) return ToolResult.invalidArgs("Parameter \"address\" must not be blank.")
        return when (val outcome = savedPlaces.lookupAddress(address)) {
            is AddressLookupOutcome.Failure -> failure(outcome.reason)
            is AddressLookupOutcome.Candidates -> candidatesResult(label, source, address, outcome, scope)
        }
    }

    private suspend fun candidatesResult(
        label: String,
        source: String,
        query: String,
        outcome: AddressLookupOutcome.Candidates,
        scope: CapabilityScope,
    ): ToolResult {
        val candidates = outcome.candidates.filter { it.formatted.isNotBlank() }
        return when {
            candidates.isEmpty() -> ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = ADDRESS_NOT_FOUND_HINT)
            candidates.size == 1 -> save(singleAddressWrite(label, source, query, candidates.single()))
            else -> {
                val entities = registerAddressCandidates(candidates, outcome.backend, name, scope)
                ToolResult.ok(
                    SetPlaceStatus.MULTIPLE,
                    "matches" to entities.map { ModelViews.addressView(it).toPayload() },
                    "total_found" to entities.size,
                )
            }
        }
    }

    /**
     * Slot save for one geocoded match of the driver's [query] (D3.2, D3.3). A house-number
     * query matched weaker than HOUSE is saved as its own address text, so the house number the
     * driver said is kept for the navigator to geocode (D3.4) instead of the coarser match text;
     * every other match saves the matched formatted address via [addressSlotSave].
     */
    private fun singleAddressWrite(
        label: String,
        source: String,
        query: String,
        match: AddressCandidate,
    ): SlotSave {
        val weakerHouseMatch = hasHouseNumber(query) && match.precision != AddressPrecision.HOUSE
        val addressText = if (weakerHouseMatch) query else match.formatted.trim()
        val addressMatch = AddressMatch(
            addressText = addressText,
            numberText = query,
            lat = match.lat,
            lon = match.lon,
            precision = match.precision,
        )
        return addressSlotSave(label, source, addressMatch)
    }

    private suspend fun saveHere(label: String, source: String): ToolResult =
        when (val outcome = location.currentFix()) {
            is LocationOutcome.Failure -> failure(outcome.reason)
            is LocationOutcome.Fix -> if (outcome.fix.isLive) {
                save(
                    SlotSave(
                        PlaceSlotWrite(
                            label = label,
                            address = null,
                            lat = outcome.fix.lat,
                            lon = outcome.fix.lon,
                            source = source,
                            coordPrecision = COORD_PRECISION_EXACT,
                        ),
                        approximate = false,
                    ),
                )
            } else {
                ToolResult.fail(SetPlaceStatus.NO_LOCATION, hint = NO_LIVE_LOCATION_HINT)
            }
        }

    private suspend fun save(request: SlotSave): ToolResult =
        when (val outcome = memory.savePlaceSlot(request.write)) {
            is PlaceSlotSaveOutcome.Failure -> failure(outcome.reason)
            is PlaceSlotSaveOutcome.MemoryFull -> ToolResult.fail(
                SetPlaceStatus.MEMORY_FULL,
                hint = memoryFullHint(outcome.oldestIds),
            )
            is PlaceSlotSaveOutcome.Saved -> ToolResult.ok(
                SetPlaceStatus.SAVED,
                "name" to outcome.slot.label,
                "address" to outcome.slot.address,
                "has_coordinates" to outcome.slot.hasCoordinates,
                "approximate" to true.takeIf { request.approximate },
            )
        }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = ADDRESS_NOT_FOUND_HINT)
        PortFailure.NO_LOCATION -> ToolResult.fail(SetPlaceStatus.NO_LOCATION, hint = NO_LOCATION_HINT)
        PortFailure.KEY_MISSING -> ToolResult.fail(SetPlaceStatus.KEY_MISSING)
        PortFailure.TIMEOUT -> ToolResult.fail(SetPlaceStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(SetPlaceStatus.UNAVAILABLE)
        else -> ToolResult.fail(SetPlaceStatus.FAILED)
    }

    /** One slot write plus whether the saved slot is an approximate point for `saved.approximate`. */
    private data class SlotSave(val write: PlaceSlotWrite, val approximate: Boolean)

    /**
     * A geocoded address source for a slot write: [addressText] is stored as the slot address,
     * [numberText] is the text tested for a house number, and [lat]/[lon] come from a match of
     * [precision].
     */
    private data class AddressMatch(
        val addressText: String?,
        val numberText: String,
        val lat: Double?,
        val lon: Double?,
        val precision: AddressPrecision,
    )

    private companion object {
        const val MAX_SOURCE_LENGTH = 160
        const val BLOCKED_UNTRUSTED_HINT =
            "Nothing was saved: memory can't be changed in this turn or the next after web results."
        const val NOT_IN_AUTOMATION_HINT = "Memory tools are not available in automation turns."
        const val REF_HINT = "The ref is not a place or address from an earlier result."
        const val ADDRESS_NOT_FOUND_HINT =
            "No address matched. Ask the driver to repeat the address, or save the current location with here:true."
        const val NO_LOCATION_HINT = "The car's location is unknown. Ask for the address instead."
        const val NO_LIVE_LOCATION_HINT =
            "The car's position is not a live GPS fix, so nothing was saved. Ask for the address instead."
    }
}
