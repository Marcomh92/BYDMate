package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceSearchPort

/**
 * Upgrades a summary entity on `show_card` through the place and contact ports: a place with a
 * backend id fetches its details, a contact with a lookup key fetches its numbers and
 * addresses. Unknown provider keys, missing records or port failures return null so the card
 * shows what is already known.
 */
class PortDetailUpgrader(
    private val places: PlaceSearchPort,
    private val contacts: ContactsPort,
) : EntityDetailUpgrader {

    override suspend fun upgrade(entity: Entity): Entity? = when (entity) {
        is Entity.Place -> upgradePlace(entity)
        is Entity.Contact -> upgradeContact(entity)
        is Entity.Address, is Entity.Weather, is Entity.Event, is Entity.Reminder, is Entity.Thread -> null
    }

    private suspend fun upgradePlace(place: Entity.Place): Entity? {
        val providerId = place.providerId?.takeIf { it.isNotBlank() } ?: return null
        val request = PlaceDetailsRequest(providerId, place.name, place.address, place.lat, place.lon)
        val found = places.details(request) as? PlaceDetailsOutcome.Found ?: return null
        val record = found.place
        return place.copy(
            level = EntityLevel.DETAIL,
            provenance = Provenance(SHOW_CARD_TOOL, found.backend, place.provenance.turnId),
            address = record.address ?: place.address,
            lat = record.lat ?: place.lat,
            lon = record.lon ?: place.lon,
            phone = record.phone ?: place.phone,
            hours = record.hours ?: place.hours,
            openNow = record.openNow ?: place.openNow,
            closesAt = record.closesAt ?: place.closesAt,
            opensAt = record.opensAt ?: place.opensAt,
            distanceKm = record.distanceKm ?: place.distanceKm,
            travelMin = record.travelMin ?: place.travelMin,
            detourMin = record.detourMin ?: place.detourMin,
        )
    }

    private suspend fun upgradeContact(contact: Entity.Contact): Entity? {
        val lookupKey = contact.lookupKey?.takeIf { it.isNotBlank() } ?: return null
        val found = contacts.details(lookupKey) as? ContactDetailsOutcome.Found ?: return null
        val record = found.contact
        return contact.copy(
            level = EntityLevel.DETAIL,
            provenance = Provenance(SHOW_CARD_TOOL, found.backend, contact.provenance.turnId),
            name = record.name.takeIf { it.isNotBlank() } ?: contact.name,
            numbers = record.numbers.ifEmpty { contact.numbers },
            addresses = record.addresses.ifEmpty { contact.addresses },
            photoUri = record.photoUri ?: contact.photoUri,
        )
    }

    private companion object {
        const val SHOW_CARD_TOOL = "show_card"
    }
}
