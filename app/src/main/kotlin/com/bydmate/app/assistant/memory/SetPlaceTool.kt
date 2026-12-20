package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.navigation.registerAddressCandidates
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SavedPlacesPort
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
 */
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
        val write = when (val entity = scope.entities.get(ref)) {
            is Entity.Place -> placeWrite(label, entity, source)
            is Entity.Address -> addressWrite(label, entity, source)
            else -> return ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = REF_HINT)
        }
        return save(write)
    }

    /** Uses the place address when known; a place without coordinates keeps its name as text. */
    private fun placeWrite(label: String, place: Entity.Place, source: String): PlaceSlotWrite {
        val hasCoordinates = place.lat != null && place.lon != null
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (hasCoordinates) null else place.name.trim().takeIf { it.isNotEmpty() }
        return PlaceSlotWrite(
            label = label,
            address = address,
            lat = if (hasCoordinates) place.lat else null,
            lon = if (hasCoordinates) place.lon else null,
            source = source,
        )
    }

    /** Keeps coordinates only when both are present, so a slot is never stored with half a coordinate. */
    private fun addressWrite(label: String, address: Entity.Address, source: String): PlaceSlotWrite {
        val hasCoordinates = address.lat != null && address.lon != null
        return PlaceSlotWrite(
            label = label,
            address = address.formatted.trim().takeIf { it.isNotEmpty() },
            lat = if (hasCoordinates) address.lat else null,
            lon = if (hasCoordinates) address.lon else null,
            source = source,
        )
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
            is AddressLookupOutcome.Candidates -> candidatesResult(label, source, outcome, scope)
        }
    }

    private suspend fun candidatesResult(
        label: String,
        source: String,
        outcome: AddressLookupOutcome.Candidates,
        scope: CapabilityScope,
    ): ToolResult {
        val candidates = outcome.candidates.filter { it.formatted.isNotBlank() }
        return when {
            candidates.isEmpty() -> ToolResult.fail(SetPlaceStatus.NOT_FOUND, hint = ADDRESS_NOT_FOUND_HINT)
            candidates.size == 1 -> {
                val only = candidates.single()
                save(PlaceSlotWrite(label, only.formatted.trim(), only.lat, only.lon, source))
            }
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

    private suspend fun saveHere(label: String, source: String): ToolResult =
        when (val outcome = location.currentFix()) {
            is LocationOutcome.Failure -> failure(outcome.reason)
            is LocationOutcome.Fix -> if (outcome.fix.isLive) {
                save(
                    PlaceSlotWrite(
                        label = label,
                        address = null,
                        lat = outcome.fix.lat,
                        lon = outcome.fix.lon,
                        source = source,
                    ),
                )
            } else {
                ToolResult.fail(SetPlaceStatus.NO_LOCATION, hint = NO_LIVE_LOCATION_HINT)
            }
        }

    private suspend fun save(write: PlaceSlotWrite): ToolResult =
        when (val outcome = memory.savePlaceSlot(write)) {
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
