package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import javax.inject.Inject
import javax.inject.Singleton

/** A place resolved for a car or place reminder: its centre, its human label and an optional saved place id. */
data class ResolvedPlace(
    val lat: Double,
    val lon: Double,
    val label: String,
    val placeId: Long? = null,
)

/** Outcome of resolving a `<reminder>.place` argument (Section 4.5.3). */
sealed interface PlaceResolution {
    /** The place was found with coordinates to geofence. */
    data class Found(val place: ResolvedPlace) : PlaceResolution

    /** Nothing matched, or the match was too ambiguous to geofence. */
    data object NotFound : PlaceResolution
}

/**
 * Resolves the `place` of an arrive or leave reminder (Section 4.5.3): the Home and Work slots,
 * a saved place, an entity ref (a place, a contact's address, an event location or an address
 * entity), or an address geocoded at creation. The resolved coordinates and label are stored on
 * the reminder row, so the trigger needs no lookup later.
 *
 * An address is accepted only for a single candidate with coordinates, so an ambiguous text is
 * never geofenced to the wrong point. An event place is resolved through the event's effective
 * calendar detail level, read from the [CalendarReadPort] (D-13): a `busy` event hides its place
 * and resolves as not found.
 *
 * The label is stored with the reminder and goes into backups, so a place taken from phone
 * content gets a neutral one (D-9): an event's is `Appointment` and a contact's `Destination`,
 * never the title, the name or the address.
 */
@Singleton
class ReminderPlaceResolver @Inject constructor(
    private val memory: MemoryStore,
    private val savedPlaces: SavedPlacesPort,
    private val calendar: CalendarReadPort,
) {
    /** Resolves [query] with the helpers of the current conversation's [entities]. */
    suspend fun resolve(query: String, entities: EntityStore): PlaceResolution {
        val raw = query.trim()
        if (raw.isEmpty()) return PlaceResolution.NotFound
        EntityRef.parseOrNull(raw)?.let { ref ->
            return refPlace(ref, entities) ?: PlaceResolution.NotFound
        }
        homeWorkSlotLabel(raw)?.let { slotLabel ->
            // An unset Home/Work slot is reported as not found, never geocoded by its literal word.
            return slotPlace(slotLabel) ?: PlaceResolution.NotFound
        }
        when (val saved = savedPlaces.findSavedPlace(raw)) {
            is SavedPlaceOutcome.Found -> {
                val place = saved.place
                return PlaceResolution.Found(
                    ResolvedPlace(place.lat, place.lon, place.name.ifBlank { raw }, place.id),
                )
            }
            SavedPlaceOutcome.NotFound, is SavedPlaceOutcome.Failure -> Unit
        }
        return geocode(raw, raw)
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun refPlace(ref: EntityRef, entities: EntityStore): PlaceResolution? {
        return when (val entity = entities.get(ref)) {
            is Entity.Place -> {
                val lat = entity.lat
                val lon = entity.lon
                when {
                    lat != null && lon != null ->
                        PlaceResolution.Found(ResolvedPlace(lat, lon, entity.name.ifBlank { ref.value }))
                    else -> entity.address?.trim()?.takeIf { it.isNotEmpty() }?.let { address ->
                        geocode(address, entity.name.ifBlank { address })
                    }
                }
            }
            is Entity.Address -> {
                val lat = entity.lat
                val lon = entity.lon
                when {
                    lat != null && lon != null ->
                        PlaceResolution.Found(ResolvedPlace(lat, lon, entity.formatted.ifBlank { ref.value }))
                    else -> entity.formatted.trim().takeIf { it.isNotEmpty() }?.let { text ->
                        geocode(text, text)
                    }
                }
            }
            is Entity.Event -> {
                if (entity.online) return null
                val projected = CalendarEventProjection.project(
                    event = entity,
                    detailLevel = calendar.detailLevel(entity.calendarId),
                    zone = calendar.phoneZone(),
                )
                // D-13: a busy event hides its place, so it can't be geofenced.
                if (projected.isBusyOnly) return null
                val location = projected.location?.trim()?.takeIf { it.isNotEmpty() }
                val lat = entity.lat
                val lon = entity.lon
                when {
                    lat != null && lon != null ->
                        PlaceResolution.Found(ResolvedPlace(lat, lon, APPOINTMENT_ROUTE_LABEL))
                    else -> location?.let { geocode(it, APPOINTMENT_ROUTE_LABEL) }
                }
            }
            is Entity.Contact -> {
                val address = entity.addresses.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                geocode(address, DESTINATION_ROUTE_LABEL)
            }
            else -> null
        }
    }

    private suspend fun slotPlace(label: String): PlaceResolution? {
        val slot = memory.placeSlotResolved(label) ?: return null
        val lat = slot.lat
        val lon = slot.lon
        if (lat != null && lon != null) {
            return PlaceResolution.Found(ResolvedPlace(lat, lon, label, slot.placeId))
        }
        val address = slot.address?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return geocode(address, label)
    }

    private suspend fun geocode(query: String, label: String): PlaceResolution =
        when (val outcome = savedPlaces.lookupAddress(query)) {
            is AddressLookupOutcome.Candidates -> {
                val withCoordinates = outcome.candidates.filter { it.lat != null && it.lon != null }
                val chosen = withCoordinates.singleOrNull() ?: return PlaceResolution.NotFound
                val lat = chosen.lat ?: return PlaceResolution.NotFound
                val lon = chosen.lon ?: return PlaceResolution.NotFound
                val resolvedLabel = label.ifBlank { chosen.formatted.ifBlank { query } }
                PlaceResolution.Found(ResolvedPlace(lat, lon, resolvedLabel))
            }
            is AddressLookupOutcome.Failure -> PlaceResolution.NotFound
        }
}
