package com.bydmate.app.assistant.entities

import com.bydmate.app.agent.place.AddressPrecision

/** How much is known about an entity: a [SUMMARY] from a `multiple` match list, or a [DETAIL] from `found`/`ref`. */
enum class EntityLevel {
    SUMMARY,
    DETAIL,
}

/** Where an entity came from: the tool that produced it, its backend, and the turn it was registered in. */
data class Provenance(
    val tool: String,
    val backend: String,
    val turnId: Long,
)

/**
 * One conversation entity reachable by its [ref] (AV-05, Section 4.8).
 *
 * Entities are immutable: use `copy`, [withLevel] or [withProvenance] to change one. A place
 * entity also covers charging stations and route POIs; a contact's raw numbers stay on the device
 * and are masked by [ModelViews] (INV-311). Each variant requires a ref of its own kind.
 */
sealed interface Entity {
    val ref: EntityRef
    val level: EntityLevel
    val provenance: Provenance

    /** Returns a copy of this entity at [level]. */
    fun withLevel(level: EntityLevel): Entity

    /** Returns a copy of this entity with [provenance] replaced. */
    fun withProvenance(provenance: Provenance): Entity

    /** One labeled phone number of a contact; [number] is raw and never model-facing. */
    data class ContactNumber(val label: String?, val number: String)

    /** A place, charging station or route POI. */
    data class Place(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val name: String,
        val address: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        /** Dialable backend phone; null when the backend gave none or the number is undialable. */
        val phone: String? = null,
        /** Today's opening hours as the backend returned or parsed them; null when unknown. */
        val hours: String? = null,
        val openNow: Boolean? = null,
        val closesAt: String? = null,
        val opensAt: String? = null,
        val distanceKm: Double? = null,
        val travelMin: Int? = null,
        /** Extra driving minutes for a route search when the place lies off the route. */
        val detourMin: Int? = null,
        /** Backend identifier used to fetch details; never model-facing. */
        val providerId: String? = null,
        val isCharger: Boolean = false,
        val chargerPowerKw: Double? = null,
        val freeConnectors: Int? = null,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.PLACE) { "a place entity requires a p ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** A phone-book contact; raw numbers, addresses and photo URI stay on the device (INV-311). */
    data class Contact(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val name: String,
        /** Device provider lookup key used to fetch details and reuse the contact; never model-facing. */
        val lookupKey: String? = null,
        val numbers: List<ContactNumber> = emptyList(),
        val addresses: List<String> = emptyList(),
        val photoUri: String? = null,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.CONTACT) { "a contact entity requires a c ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** A street address or location candidate; text only when no coordinates are known. */
    data class Address(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        /** Single-line formatted address as the geocoder or the driver gave it. */
        val formatted: String,
        val lat: Double? = null,
        val lon: Double? = null,
        /** How precisely the geocoder matched the address (D3.1); unknown when unclassified. */
        val precision: AddressPrecision = AddressPrecision.UNKNOWN,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.ADDRESS) { "an address entity requires an a ref" }
        }

        /** True when the address has no coordinates and navigation must pass [formatted] as text. */
        val isTextOnly: Boolean get() = lat == null || lon == null

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** Current weather conditions; [text] is the condition in the driver's language. */
    data class WeatherNow(
        val tempC: Double,
        val text: String,
        val feelsC: Double? = null,
        val windMs: Double? = null,
        val humidityPct: Int? = null,
        val precipChancePct: Int? = null,
    )

    /** One weather forecast day; [date] is ISO `YYYY-MM-DD`. */
    data class WeatherDay(
        val date: String,
        val text: String,
        val minC: Double? = null,
        val maxC: Double? = null,
        val precipChancePct: Int? = null,
    )

    /** A weather report: [location] and current conditions [now], plus a short [forecast]. */
    data class Weather(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        /** Where the report applies, e.g. `here`, `home` or a town name. */
        val location: String,
        val now: WeatherNow,
        val forecast: List<WeatherDay> = emptyList(),
    ) : Entity {
        init {
            require(ref.kind == EntityKind.WEATHER) { "a weather entity requires a w ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }
}
