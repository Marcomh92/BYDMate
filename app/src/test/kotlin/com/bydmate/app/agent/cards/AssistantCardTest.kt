package com.bydmate.app.agent.cards

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract of the card-core model: default TTL, unique emission ids, the
 * weather builder's null-conditions and location precedence, day parsing,
 * and the place builder's passthrough.
 */
class AssistantCardTest {

    @Test
    fun `card ttl is fifteen seconds`() {
        assertEquals(15_000L, AssistantCard.CARD_TTL_MS)
    }

    @Test
    fun `weather defaults to the card ttl and no actions`() {
        val card = weatherCard("w-1")

        assertEquals(AssistantCard.CARD_TTL_MS, card.ttlMs)
        assertTrue(card.actions.isEmpty())
    }

    @Test
    fun `place defaults to the card ttl`() {
        val card = AssistantCard.Place(
            cardId = "p-1",
            name = "Depot",
            address = null,
            hours = null,
            travelSeconds = null,
            travelMeters = null,
            travelBasis = null,
            source = "",
            destination = "Depot",
            actions = emptyList(),
        )

        assertEquals(AssistantCard.CARD_TTL_MS, card.ttlMs)
    }

    @Test
    fun `travel basis wire names match the tool result json`() {
        assertEquals("traffic_aware", TravelBasis.TRAFFIC_AWARE.wire)
        assertEquals("estimate", TravelBasis.ESTIMATE.wire)
        assertEquals("distance_unknown", TravelBasis.DISTANCE_UNKNOWN.wire)
    }

    @Test
    fun `weather emissions carry unique ids`() {
        val first = CardPayloads.weather(forecastJson(), location = null)
        val second = CardPayloads.weather(forecastJson(), location = null)

        assertTrue(first!!.cardId.isNotBlank())
        assertTrue(second!!.cardId.isNotBlank())
        assertNotEquals(first.cardId, second.cardId)
    }

    @Test
    fun `place emissions carry unique ids`() {
        val first = CardPayloads.place(placeData(), actions = emptyList())
        val second = CardPayloads.place(placeData(), actions = emptyList())

        assertTrue(first.cardId.isNotBlank())
        assertTrue(second.cardId.isNotBlank())
        assertNotEquals(first.cardId, second.cardId)
    }

    @Test
    fun `weather returns null for malformed json`() {
        assertNull(CardPayloads.weather("not-json{", location = null))
    }

    @Test
    fun `weather returns null without a now block`() {
        assertNull(CardPayloads.weather(JSONObject().put("location", "Riga").toString(), location = null))
    }

    @Test
    fun `weather returns null for blank now text`() {
        assertNull(CardPayloads.weather(forecastJson(now = NowFields(text = "   ")), location = null))
    }

    @Test
    fun `weather returns null without a numeric now temp`() {
        assertNull(CardPayloads.weather(forecastJson(now = NowFields(tempC = null)), location = null))
    }

    @Test
    fun `explicit location argument wins over the json location`() {
        val card = CardPayloads.weather(forecastJson(location = "London"), location = "Paris")

        assertEquals("Paris", card!!.location)
    }

    @Test
    fun `blank location argument falls back to the json location`() {
        val card = CardPayloads.weather(forecastJson(location = "London"), location = "  ")

        assertEquals("London", card!!.location)
    }

    @Test
    fun `location is null when neither argument nor json provides one`() {
        val json = forecastJson(location = null)

        val card = CardPayloads.weather(json, location = null)

        assertNull(card!!.location)
    }

    @Test
    fun `weather rounds fractional readings and keeps optionals`() {
        val card = CardPayloads.weather(
            forecastJson(now = NowFields(tempC = 21.6, feelsC = 20.4, windMs = 3.2, humidity = 55.0)),
            location = null,
        )

        assertEquals(22, card!!.tempC)
        assertEquals(20, card.feelsC)
        assertEquals(3, card.windMs)
        assertEquals(55, card.humidityPct)
        assertEquals("Sunny intervals", card.summary)
    }

    @Test
    fun `non-numeric optionals are dropped while the card still emits`() {
        val json = JSONObject(forecastJson()).apply {
            getJSONObject("now").put("humidity", "high")
        }.toString()

        val card = CardPayloads.weather(json, location = null)

        assertNull(card!!.humidityPct)
        assertEquals(22, card.tempC)
    }

    @Test
    fun `missing optionals stay null`() {
        val json = JSONObject().apply {
            put("location", "Riga")
            put("now", JSONObject().put("text", "Clear").put("temp_c", 18.0))
        }.toString()

        val card = CardPayloads.weather(json, location = null)

        assertNull(card!!.feelsC)
        assertNull(card.windMs)
        assertNull(card.humidityPct)
        assertTrue(card.days.isEmpty())
    }

    @Test
    fun `days are capped at three keeping the first entries`() {
        val days = (1..5).map { day(date = "2026-12-${10 + it}") }

        val card = CardPayloads.weather(forecastJson(days = days), location = null)

        assertEquals(3, card!!.days.size)
        assertEquals("2026-12-11", card.days[0].date)
        assertEquals("2026-12-13", card.days[2].date)
    }

    @Test
    fun `days without min or max are skipped`() {
        val broken = JSONObject().put("date", "2026-12-16").put("text", "Rain")
        val good = day()

        val card = CardPayloads.weather(forecastJson(days = listOf(broken, good)), location = null)

        assertEquals(listOf("2026-12-15"), card!!.days.map { it.date })
    }

    @Test
    fun `day fields pass through with optional precip`() {
        val card = CardPayloads.weather(
            forecastJson(days = listOf(day(), day(date = "2026-12-16", precip = null))),
            location = null,
        )

        assertEquals(AssistantCard.Weather.Day("2026-12-15", 12, 18, "Sunny", 10), card!!.days[0])
        assertNull(card.days[1].precipPct)
    }

    @Test
    fun `place builder passes every field through`() {
        val actions = listOf(
            CardAction.StartRoute("Depot, Riga"),
            CardAction.AddStop("Depot, Riga"),
        )

        val card = CardPayloads.place(placeData(), actions)

        assertEquals("Depot", card.name)
        assertEquals("Brivibas 1", card.address)
        assertEquals("Open till 22:00", card.hours)
        assertEquals(600, card.travelSeconds)
        assertEquals(4_500, card.travelMeters)
        assertEquals(TravelBasis.TRAFFIC_AWARE, card.travelBasis)
        assertEquals("google", card.source)
        assertEquals("Depot, Brivibas 1", card.destination)
        assertEquals(actions, card.actions)
    }

    @Test
    fun `place builder keeps nulls and defaults the source`() {
        val card = CardPayloads.place(
            PlaceCardData(name = "Depot", destination = "Depot"),
            actions = emptyList(),
        )

        assertNull(card.address)
        assertNull(card.hours)
        assertNull(card.travelSeconds)
        assertNull(card.travelMeters)
        assertNull(card.travelBasis)
        assertEquals("", card.source)
    }

    private fun weatherCard(cardId: String) = AssistantCard.Weather(
        cardId = cardId,
        location = null,
        tempC = 20,
        feelsC = null,
        summary = "Clear",
        windMs = null,
        humidityPct = null,
        days = emptyList(),
    )

    private fun placeData() = PlaceCardData(
        name = "Depot",
        address = "Brivibas 1",
        hours = "Open till 22:00",
        travelSeconds = 600,
        travelMeters = 4_500,
        travelBasis = TravelBasis.TRAFFIC_AWARE,
        source = "google",
        destination = "Depot, Brivibas 1",
    )

    private data class NowFields(
        val text: String? = "Sunny intervals",
        val tempC: Double? = 21.6,
        val feelsC: Double? = 20.4,
        val windMs: Double? = 3.2,
        val humidity: Double? = 55.0,
    )

    private fun forecastJson(
        location: String? = "London",
        now: NowFields = NowFields(),
        days: List<JSONObject> = emptyList(),
    ): String = JSONObject().apply {
        if (location != null) put("location", location)
        put("now", JSONObject().apply {
            if (now.text != null) put("text", now.text)
            if (now.tempC != null) put("temp_c", now.tempC)
            if (now.feelsC != null) put("feels_c", now.feelsC)
            if (now.windMs != null) put("wind_ms", now.windMs)
            if (now.humidity != null) put("humidity", now.humidity)
        })
        put("days", JSONArray(days))
    }.toString()

    private fun day(
        date: String = "2026-12-15",
        minC: Double? = 12.0,
        maxC: Double? = 18.0,
        text: String = "Sunny",
        precip: Double? = 10.0,
    ): JSONObject = JSONObject().apply {
        put("date", date)
        if (minC != null) put("min_c", minC)
        if (maxC != null) put("max_c", maxC)
        put("text", text)
        if (precip != null) put("precip_prob", precip)
    }
}
