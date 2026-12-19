package com.bydmate.app.assistant.capabilities.places

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.ChargerRecord
import com.bydmate.app.assistant.ports.PlaceRecord

/** Builds a place entity from a place search record with the given ref, level and provenance. */
internal fun PlaceRecord.toEntity(
    ref: EntityRef,
    level: EntityLevel,
    tool: String,
    backend: String,
    turnId: Long,
): Entity.Place = Entity.Place(
    ref = ref,
    level = level,
    provenance = Provenance(tool, backend, turnId),
    name = name,
    address = address,
    lat = lat,
    lon = lon,
    phone = phone,
    hours = hours,
    openNow = openNow,
    closesAt = closesAt,
    opensAt = opensAt,
    distanceKm = distanceKm,
    travelMin = travelMin,
    detourMin = detourMin,
    providerId = providerId,
)

/** Builds a charger place entity from a charger search record; chargers are place entities. */
internal fun ChargerRecord.toEntity(
    ref: EntityRef,
    level: EntityLevel,
    tool: String,
    backend: String,
    turnId: Long,
): Entity.Place = Entity.Place(
    ref = ref,
    level = level,
    provenance = Provenance(tool, backend, turnId),
    name = name,
    address = address,
    lat = lat,
    lon = lon,
    distanceKm = distanceKm,
    detourMin = detourMin,
    providerId = providerId,
    isCharger = true,
    chargerPowerKw = powerKw,
    freeConnectors = freeConnectors,
)
