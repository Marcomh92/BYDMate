package com.bydmate.app.agent.cards

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Builds [AssistantCard] payloads from the structured values a tool already has.
 *
 * Builders never throw: a malformed or partial payload yields `null` (for weather) or absent
 * fields, so a card bug can never change a tool's LLM-visible result. Every emission gets a fresh
 * [AssistantCard.cardId] so replacing a card restarts its countdown ring.
 */
internal object CardPayloads {
    private val sequence = AtomicLong()

    /**
     * Parses the `get_weather` result JSON (`now` + `days`) into a weather card; returns null when
     * the JSON has no `now`, no non-blank `now.text`, or no numeric `now.temp_c`. A non-blank
     * [location] argument wins over the JSON's top-level `location`.
     */
    fun weather(forecastJson: String, location: String?): AssistantCard.Weather? {
        val json = runCatching { JSONObject(forecastJson) }.getOrNull() ?: return null
        val now = json.optJSONObject("now") ?: return null
        val summary = now.optString("text").trim()
        if (summary.isEmpty()) return null
        val temp = now.optDouble("temp_c", Double.NaN)
        if (temp.isNaN()) return null
        val resolvedLocation = location?.takeIf { it.isNotBlank() }
            ?: json.optString("location").takeIf { it.isNotBlank() }
        return AssistantCard.Weather(
            cardId = nextId("weather"),
            location = resolvedLocation,
            tempC = temp.roundToInt(),
            feelsC = intOrNull(now, "feels_c"),
            summary = summary,
            windMs = intOrNull(now, "wind_ms"),
            humidityPct = intOrNull(now, "humidity"),
            days = daysOf(json),
        )
    }

    /** Builds a place card; [actions] are the context-aware buttons the emitter resolved. */
    fun place(data: PlaceCardData, actions: List<CardAction>): AssistantCard.Place =
        AssistantCard.Place(
            cardId = nextId("place"),
            name = data.name,
            address = data.address,
            hours = data.hours,
            travelSeconds = data.travelSeconds,
            travelMeters = data.travelMeters,
            travelBasis = data.travelBasis,
            source = data.source,
            destination = data.destination,
            actions = actions,
            phone = data.phone,
        )

    /**
     * Builds a contact card from phone-book details; each phone row keeps its per-number Call
     * action and the card-level [AssistantCard.Contact.actions] list mirrors those same row
     * actions in display order. The mirror carries no independent buttons: the Contact body
     * renders each row's own action, while generic actionable-card checks can inspect the
     * card-level list.
     */
    fun contact(data: ContactCardData): AssistantCard.Contact {
        val phones = data.phones.map { phone ->
            AssistantCard.Contact.Phone(
                label = phone.label,
                number = phone.number,
                action = phone.callAction,
            )
        }
        return AssistantCard.Contact(
            cardId = nextId("contact"),
            name = data.name,
            photoUri = data.photoUri,
            phones = phones,
            addresses = data.addresses,
            emails = data.emails,
            note = data.note,
            actions = phones.mapNotNull { it.action },
        )
    }

    private fun daysOf(json: JSONObject): List<AssistantCard.Weather.Day> {
        val array = json.optJSONArray("days") ?: return emptyList()
        return (0 until minOf(array.length(), MAX_FORECAST_DAYS)).mapNotNull { index ->
            val day = array.optJSONObject(index) ?: return@mapNotNull null
            val min = intOrNull(day, "min_c") ?: return@mapNotNull null
            val max = intOrNull(day, "max_c") ?: return@mapNotNull null
            AssistantCard.Weather.Day(
                date = day.optString("date"),
                minC = min,
                maxC = max,
                summary = day.optString("text"),
                precipPct = intOrNull(day, "precip_prob"),
            )
        }
    }

    private fun intOrNull(obj: JSONObject, key: String): Int? {
        val value = obj.optDouble(key, Double.NaN)
        return if (value.isNaN()) null else value.roundToInt()
    }

    private fun nextId(prefix: String): String = "$prefix-${sequence.incrementAndGet()}"

    private const val MAX_FORECAST_DAYS = 3
}
