package com.bydmate.app.agent.cards

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.choice.ChoiceClock
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Per-turn emission switch: a fresh gate allows cards, an automation turn
 * suppresses them until [CardEmissionGate.endTurn], and [CardEmissionGate.publish]
 * returns the honest [CardDisposition] from the broker — never throwing into
 * the tool-result path and never acquiring a lease itself.
 *
 * Tier T2 (gate honesty/eligibility branches), with the U2 disposition
 * propagation vectors (queued/failed) that prevent a queued card being
 * reported to the model as on screen.
 */
class CardEmissionGateTest {

    private lateinit var lease: SessionSurfaceLease
    private lateinit var gate: CardEmissionGate
    private lateinit var presenter: FakeCardPresenter

    @Before
    fun setup() {
        lease = SessionSurfaceLease(ChoiceClock { 0L })
        gate = testCardEmissionGate(testCardSurfaceArbiter(lease))
        presenter = FakeCardPresenter()
    }

    @After
    fun tearDown() {
        com.bydmate.app.data.automation.ConfirmOverlayManager.clearSurfaceListeners()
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
    fun `publish returns unavailable for a null presenter without leasing`() {
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", null, weatherCard()))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `publish returns unavailable for a null card`() {
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, null))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test
    fun `publish returns unavailable on a suppressed turn without touching the presenter`() {
        gate.beginTurn(userPresent = false)

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
        assertEquals(0, presenter.isAvailableCalls)
    }

    @Test
    fun `publish returns unavailable for an ineligible tool`() {
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("web_search", presenter, weatherCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("navigation_start", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns unavailable when the card kind mismatches the tool`() {
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, placeCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("place_details", presenter, weatherCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("call_contact", presenter, placeCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("call_place", presenter, contactCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("call_contact", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish returns unavailable when the presenter is unavailable and checks availability once`() {
        presenter.available = false

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
        assertEquals(1, presenter.isAvailableCalls)
    }

    @Test
    fun `publish returns failed when the presenter refuses the card`() {
        presenter.showResult = false

        assertEquals(CardDisposition.FAILED, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `publish returns shown and forwards the matching card when allowed`() {
        val card = weatherCard()

        assertEquals(CardDisposition.SHOWN, gate.publish("get_weather", presenter, card))
        assertEquals(listOf(card), presenter.shown)
        assertTrue("wire value must stay shown", CardDisposition.SHOWN.isOnScreen)
        assertEquals("shown", CardDisposition.SHOWN.wire)
    }

    @Test
    fun `publish returns shown for a place card for the place emitter`() {
        val card = placeCard()

        assertEquals(CardDisposition.SHOWN, gate.publish("place_details", presenter, card))
        assertEquals(listOf(card), presenter.shown)
    }

    @Test
    fun `publish forwards a contact card only for call_contact and never on an automation turn`() {
        val card = contactCard()

        assertEquals(CardDisposition.SHOWN, gate.publish("call_contact", presenter, card))
        assertEquals(listOf(card), presenter.shown)

        gate.beginTurn(userPresent = false)
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("call_contact", presenter, contactCard()))
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `publish turns a throwing show into failed and never throws`() {
        presenter.showThrows = IllegalStateException("overlay gone")

        assertEquals(CardDisposition.FAILED, gate.publish("get_weather", presenter, weatherCard()))
    }

    @Test
    fun `publish turns a throwing availability check into unavailable and never throws`() {
        presenter.availableThrows = IllegalStateException("permission check failed")

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish propagates queued from the broker without claiming on screen`() {
        val arbiter = mockk<CardSurfaceArbiter>()
        val queuedGate = CardEmissionGate(arbiter)
        every { arbiter.publishCard(any(), any()) } returns CardDisposition.QUEUED

        val result = queuedGate.publish("get_weather", presenter, weatherCard())

        assertEquals(CardDisposition.QUEUED, result)
        assertFalse("only shown is on screen", result.isOnScreen)
        verify(exactly = 1) { arbiter.publishCard(any(), any()) }
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish turns a broker exception into failed and never throws`() {
        val arbiter = mockk<CardSurfaceArbiter>()
        val failingGate = CardEmissionGate(arbiter)
        every { arbiter.publishCard(any(), any()) } throws IllegalStateException("broker gone")

        assertEquals(CardDisposition.FAILED, failingGate.publish("get_weather", presenter, weatherCard()))
    }

    @Test
    fun `dispositions carry exactly the four wire values and only shown is on screen`() {
        assertEquals(listOf("shown", "queued", "unavailable", "failed"), CardDisposition.entries.map { it.wire })
        assertEquals(
            listOf(true, false, false, false),
            CardDisposition.entries.map { it.isOnScreen },
        )
    }

    @Test
    fun `shared surface hints are the exact English texts`() {
        assertEquals(
            "The card is queued and will appear after the driver answers the current list; " +
                "do not say it is on screen and do not ask a second question now.",
            CardSurfaceHints.QUEUED,
        )
        assertEquals(
            "The card could not be shown; do not say it is on screen.",
            CardSurfaceHints.FAILED,
        )
        assertEquals(
            "Screen unavailable: no card is on screen.",
            CardSurfaceHints.UNAVAILABLE,
        )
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
