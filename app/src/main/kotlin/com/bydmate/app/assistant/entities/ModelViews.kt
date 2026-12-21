package com.bydmate.app.assistant.entities

import org.json.JSONArray
import org.json.JSONObject

/**
 * Model-facing JSON views of entities (AV-05, INV-311).
 *
 * Contact numbers are masked to `{index, label, last4}`, so a contact's raw number never reaches
 * the model, and only `has_address` reveals that a contact has an address. Contact addresses,
 * photo URIs and coordinates never reach the model. A place's `multiple` summary ([placeSummary])
 * carries `has_phone` only; the single-match/detail view ([placeDetail]) also carries the backend
 * business `phone` trimmed, because a business number is public and the model may read it while
 * calls still resolve a ref inside the service (AV-04). [summary] is the compact `multiple` match
 * shape; [detail] is the `found` / `ref` shape. A field is present only when its value is known.
 */
object ModelViews {
    /** The trailing digits of [number] the model may see: at most the last four. */
    fun last4(number: String): String = number.filter { it.isDigit() }.takeLast(LAST4_DIGITS)

    /** Masked number list: one `{index, label, last4}` object per stored number, 1-based [index]. */
    fun contactNumbers(numbers: List<Entity.ContactNumber>): JSONArray = JSONArray().apply {
        numbers.forEachIndexed { position, number ->
            put(
                JSONObject().apply {
                    put("index", position + 1)
                    put("label", number.label.orEmpty())
                    put("last4", last4(number.number))
                },
            )
        }
    }

    /** Compact place match row for a `multiple` result. */
    fun placeSummary(place: Entity.Place): JSONObject = JSONObject().apply {
        put("ref", place.ref.value)
        put("name", place.name)
        place.address?.let { put("address", it) }
        place.distanceKm?.let { put("distance_km", it) }
        place.openNow?.let { put("open_now", it) }
        place.closesAt?.let { put("closes_at", it) }
        place.opensAt?.let { put("opens_at", it) }
        put("has_phone", place.phone != null)
        place.travelMin?.let { put("travel_min", it) }
        place.detourMin?.let { put("detour_min", it) }
        if (place.isCharger) {
            place.chargerPowerKw?.let { put("power_kw", it) }
            place.freeConnectors?.let { put("free_connectors", it) }
        }
    }

    /**
     * Place detail view for a `found` result: the match fields, the backend business `phone`
     * (trimmed, only when known) and today's opening hours.
     */
    fun placeDetail(place: Entity.Place): JSONObject = placeSummary(place).apply {
        place.phone?.trim()?.takeIf { it.isNotEmpty() }?.let { put("phone", it) }
        place.hours?.let { put("hours", it) }
    }

    /** Compact contact match row for a `multiple` result. */
    fun contactSummary(contact: Entity.Contact): JSONObject = JSONObject().apply {
        put("ref", contact.ref.value)
        put("name", contact.name)
        put("has_address", contact.addresses.isNotEmpty())
    }

    /** Contact detail view for a `found` result: masked numbers and whether an address exists. */
    fun contactDetail(contact: Entity.Contact): JSONObject = JSONObject().apply {
        put("ref", contact.ref.value)
        put("name", contact.name)
        put("numbers", contactNumbers(contact.numbers))
        put("has_address", contact.addresses.isNotEmpty())
    }

    /** Address view used for `multiple` candidates and for a `found` address. */
    fun addressView(address: Entity.Address): JSONObject = JSONObject().apply {
        put("ref", address.ref.value)
        put("formatted", address.formatted)
        put("has_coordinates", !address.isTextOnly)
    }

    /** Weather view: current conditions and any forecast days. */
    fun weatherView(weather: Entity.Weather): JSONObject = JSONObject().apply {
        put("ref", weather.ref.value)
        put("where", weather.location)
        put(
            "now",
            JSONObject().apply {
                put("temp_c", weather.now.tempC)
                weather.now.feelsC?.let { put("feels_c", it) }
                put("text", weather.now.text)
                weather.now.windMs?.let { put("wind_ms", it) }
                weather.now.humidityPct?.let { put("humidity", it) }
                weather.now.precipChancePct?.let { put("precip_prob", it) }
            },
        )
        if (weather.forecast.isNotEmpty()) {
            put(
                "days",
                JSONArray().apply {
                    weather.forecast.forEach { day ->
                        put(
                            JSONObject().apply {
                                put("date", day.date)
                                day.minC?.let { put("min_c", it) }
                                day.maxC?.let { put("max_c", it) }
                                put("text", day.text)
                                day.precipChancePct?.let { put("precip_prob", it) }
                            },
                        )
                    }
                },
            )
        }
    }

    /** Summary-level view for `multiple` match rows; the caller passes a summary entity. */
    fun summary(entity: Entity): JSONObject = when (entity) {
        is Entity.Place -> placeSummary(entity)
        is Entity.Contact -> contactSummary(entity)
        is Entity.Address -> addressView(entity)
        is Entity.Weather -> weatherView(entity)
    }

    /** Detail-level view for `found` results and `ref` lookups; the caller passes a detail entity. */
    fun detail(entity: Entity): JSONObject = when (entity) {
        is Entity.Place -> placeDetail(entity)
        is Entity.Contact -> contactDetail(entity)
        is Entity.Address -> addressView(entity)
        is Entity.Weather -> weatherView(entity)
    }

    private const val LAST4_DIGITS = 4
}
