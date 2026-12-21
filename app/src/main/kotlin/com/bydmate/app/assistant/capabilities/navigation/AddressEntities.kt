package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.AddressCandidate

/** Allocates and stores one summary address entity per candidate, in the given order. */
internal fun registerAddressCandidates(
    candidates: List<AddressCandidate>,
    backend: String,
    tool: String,
    scope: CapabilityScope,
): List<Entity.Address> = candidates.map { candidate ->
    val ref = scope.entities.allocate(EntityKind.ADDRESS)
    val entity = Entity.Address(
        ref = ref,
        level = EntityLevel.SUMMARY,
        provenance = Provenance(tool, backend, scope.turnId),
        formatted = candidate.formatted,
        lat = candidate.lat,
        lon = candidate.lon,
        precision = candidate.precision,
    )
    scope.entities.put(entity)
    entity
}
