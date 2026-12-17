package com.bydmate.app.agent.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Per-turn emission switch: a fresh gate allows cards, an automation turn
 * suppresses them until [CardEmissionGate.endTurn], and [CardEmissionGate.publish]
 * only forwards an eligible tool's matching card through a live presenter —
 * never throwing into the tool result path.
 */
class CardEmissionGateTest {

    private lateinit var gate: CardEmissionGate
    private lateinit var presenter: FakeCardPresenter

    @Before
    fun setup() {
        gate = CardEmissionGate()
        presenter = FakeCardPresenter()
    }

    @Test
    fun `a fresh gate allows cards`() {
        assertTrue(gate.allows())
    }

    @Test
    fun `beginTurn with no user present suppresses cards`() {
        gate.beginTurn(userPresent = false)

        assertFalse(gate.allows())
    }

    @Test
    fun `beginTurn with a user present keeps cards allowed`() {
        gate.beginTurn(userPresent = false)
        gate.beginTurn(userPresent = true)

        assertTrue(gate.allows())
    }

    @Test
    fun `endTurn restores the allowed default`() {
        gate.beginTurn(userPresent = false)
        gate.endTurn()

        assertTrue(gate.allows())
    }

    @Test
    fun `publish returns false for a null presenter`() {
        assertFalse(gate.publish("get_weather", null, weatherCard()))
    }

    @Test
    fun `publish returns false for a null card`() {
        assertFalse(gate.publish("get_weather", presenter, null))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test
    fun `publish returns false on a suppressed turn without touching the presenter`() {
        gate.beginTurn(userPresent = false)

        assertFalse(gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns false for an ineligible tool`() {
        assertFalse(gate.publish("web_search", presenter, weatherCard()))
        assertFalse(gate.publish("navigation_start", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns false when the card kind mismatches the tool`() {
        assertFalse(gate.publish("get_weather", presenter, placeCard()))
        assertFalse(gate.publish("place_details", presenter, weatherCard()))
        assertFalse(gate.publish("call_contact", presenter, placeCard()))
        assertFalse(gate.publish("call_place", presenter, contactCard()))
        assertFalse(gate.publish("call_contact", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns false when the presenter is unavailable`() {
        presenter.available = false

        assertFalse(gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns false when the presenter refuses the card`() {
        presenter.showResult = false

        assertFalse(gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `publish forwards the matching card when allowed`() {
        val card = weatherCard()

        assertTrue(gate.publish("get_weather", presenter, card))
        assertEquals(listOf(card), presenter.shown)
    }

    @Test
    fun `publish forwards a place card for the place emitter`() {
        val card = placeCard()

        assertTrue(gate.publish("place_details", presenter, card))
        assertEquals(listOf(card), presenter.shown)
    }

    @Test
    fun `publish forwards a contact card only for call_contact and never on an automation turn`() {
        val card = contactCard()

        assertTrue(gate.publish("call_contact", presenter, card))
        assertEquals(listOf(card), presenter.shown)

        gate.beginTurn(userPresent = false)
        assertFalse(gate.publish("call_contact", presenter, contactCard()))
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `publish swallows a throwing show and returns false`() {
        presenter.showThrows = IllegalStateException("overlay gone")

        assertFalse(gate.publish("get_weather", presenter, weatherCard()))
    }

    @Test
    fun `publish swallows a throwing availability check and returns false`() {
        presenter.availableThrows = IllegalStateException("permission check failed")

        assertFalse(gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    private fun weatherCard() = AssistantCard.Weather(
        cardId = "weather-1",
        location = "Riga",
        tempC = 18,
        feelsC = null,
        summary = "Clear",
        windMs = null,
        humidityPct = null,
        days = emptyList(),
    )

    private fun contactCard() = AssistantCard.Contact(
        cardId = "contact-1",
        name = "Маша",
        photoUri = null,
        phones = listOf(AssistantCard.Contact.Phone("мобильный", "+79161234567", CardAction.CallContact("contact-call-1", 1))),
        addresses = emptyList(),
        emails = emptyList(),
        note = null,
        actions = listOf(CardAction.CallContact("contact-call-1", 1)),
    )

    private fun placeCard() = AssistantCard.Place(
        cardId = "place-1",
        name = "Depot",
        address = null,
        hours = null,
        travelSeconds = null,
        travelMeters = null,
        travelBasis = null,
        source = "osm",
        destination = "Depot",
        actions = listOf(CardAction.StartRoute("Depot")),
    )
}
