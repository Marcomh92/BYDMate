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
 * reported to the model as on screen, and the U4 SpeechHold vectors
 * (DEFERRED wire value, epoch-gated release, seal-acceptance immediate
 * publish, cancel tombstone, finish flush/supersede) that keep a held card
 * honestly "not on screen yet" until speech actually starts.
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
    fun `dispositions carry exactly the five wire values and only shown is on screen`() {
        assertEquals(
            listOf("shown", "deferred", "queued", "unavailable", "failed"),
            CardDisposition.entries.map { it.wire },
        )
        assertEquals(
            listOf(true, false, false, false, false),
            CardDisposition.entries.map { it.isOnScreen },
        )
        assertFalse(CardDisposition.DEFERRED.isOnScreen)
    }

    @Test
    fun `shared surface hints are the exact English texts`() {
        assertEquals(
            "The card is not on screen yet; it is held and appears when the assistant starts " +
                "speaking this reply (or when the turn ends without audio). Do not say it is on " +
                "screen yet.",
            CardSurfaceHints.DEFERRED,
        )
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

    // --- SpeechHold: cards held until the turn's speech starts ---

    /** Captures dispatched release blocks instead of running them, so tests assert that
     *  speech-start itself never publishes inline (nothing runs under the gate lock). */
    private class DispatchCapture {
        val blocks = mutableListOf<() -> Unit>()
        val dispatch: (() -> Unit) -> Unit = { blocks += it }
        fun runAll() {
            val pending = blocks.toList()
            blocks.clear()
            pending.forEach { it() }
        }
    }

    @Test
    fun `publish during an accepting hold returns deferred and shows nothing until speech starts`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        val card = weatherCard()

        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, card))
        assertTrue(presenter.shown.isEmpty())
        assertEquals("held card owns its queue lease", 1, lease.activeCount())

        hold.onSpeechStarted()
        assertTrue("release must be dispatched, not run inline", presenter.shown.isEmpty())
        assertEquals(1, capture.blocks.size)

        capture.runAll()
        assertEquals(listOf(card), presenter.shown)
    }

    @Test
    fun `publish after sealAcceptance is not held and publishes immediately ahead of held cards`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        val held = weatherCard("weather-held")
        val late = weatherCard("weather-late")
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, held))

        hold.sealAcceptance()

        // Documented policy: a post-seal publish races ahead of still-held cards.
        assertEquals(CardDisposition.SHOWN, gate.publish("get_weather", presenter, late))
        assertEquals(listOf(late), presenter.shown)

        hold.onSpeechStarted()
        capture.runAll()
        assertEquals(listOf(late, held), presenter.shown)
    }

    @Test
    fun `speech start releases only cards accepted before it and later cards wait for the next start`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        val first = weatherCard("weather-first")
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, first))

        hold.onSpeechStarted()
        capture.runAll()
        assertEquals(listOf(first), presenter.shown)

        val second = weatherCard("weather-second")
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, second))
        assertEquals(listOf(first), presenter.shown)

        hold.onSpeechStarted()
        capture.runAll()
        assertEquals(listOf(first, second), presenter.shown)
        assertEquals("each card shown exactly once", 2, presenter.showCalls)
    }

    @Test
    fun `cancel discards held cards and rejects publishes until finish clears the tombstone`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, weatherCard()))

        hold.cancel()

        assertTrue(presenter.shown.isEmpty())
        assertEquals("discarded hold releases its lease", 0, lease.activeCount())
        assertEquals(
            CardDisposition.UNAVAILABLE,
            gate.publish("get_weather", presenter, weatherCard("weather-late")),
        )

        // A cancelled hold discards even when finished with flush=true.
        hold.finish(flush = true)
        assertTrue(presenter.shown.isEmpty())

        assertEquals(
            CardDisposition.SHOWN,
            gate.publish("get_weather", presenter, weatherCard("weather-after")),
        )
    }

    @Test
    fun `finish with flush publishes still-held cards when no speech ever started`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        val card = weatherCard()
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, card))

        hold.finish(flush = true)

        assertEquals(listOf(card), presenter.shown)
    }

    @Test
    fun `finish without flush discards held cards and later publishes are immediate again`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, weatherCard()))

        hold.finish(flush = false)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
        assertEquals(
            CardDisposition.SHOWN,
            gate.publish("get_weather", presenter, weatherCard("weather-next")),
        )
    }

    @Test
    fun `begin supersedes the previous hold discarding its cards and ignoring its stale speech starts`() {
        val firstCapture = DispatchCapture()
        val firstHold = gate.beginSpeechHold(firstCapture.dispatch)
        val stale = weatherCard("weather-stale")
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, stale))

        val secondCapture = DispatchCapture()
        val secondHold = gate.beginSpeechHold(secondCapture.dispatch)

        assertTrue("superseded held card is discarded", presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())

        val fresh = weatherCard("weather-fresh")
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, fresh))

        firstHold.onSpeechStarted()
        assertTrue("stale hold must not dispatch a release", firstCapture.blocks.isEmpty())
        assertTrue(presenter.shown.isEmpty())

        secondHold.onSpeechStarted()
        secondCapture.runAll()
        assertEquals(listOf(fresh), presenter.shown)

        // Finishing the superseded hold afterwards is a no-op for the new turn.
        firstHold.finish(flush = true)
        assertEquals(listOf(fresh), presenter.shown)
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `finish and cancel are idempotent so a held card is never shown twice`() {
        val capture = DispatchCapture()
        val hold = gate.beginSpeechHold(capture.dispatch)
        val card = weatherCard()
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, card))

        hold.finish(flush = true)
        hold.finish(flush = true)
        hold.finish(flush = false)
        hold.cancel()
        hold.onSpeechStarted()
        capture.runAll()

        assertEquals(listOf(card), presenter.shown)
        assertEquals(1, presenter.showCalls)
    }

    @Test
    fun `ineligible publishes during a hold stay unavailable and lease nothing`() {
        val capture = DispatchCapture()
        gate.beginSpeechHold(capture.dispatch)

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("web_search", presenter, weatherCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, placeCard()))
        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("call_contact", presenter, weatherCard()))
        assertEquals(0, lease.activeCount())
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `publish during a hold on a suppressed turn stays unavailable`() {
        val capture = DispatchCapture()
        gate.beginSpeechHold(capture.dispatch)
        gate.beginTurn(userPresent = false)

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, lease.activeCount())

        gate.endTurn()
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, weatherCard()))
    }

    @Test
    fun `unavailable presenter during a hold is unavailable not deferred and leases nothing`() {
        val capture = DispatchCapture()
        gate.beginSpeechHold(capture.dispatch)
        presenter.available = false

        assertEquals(CardDisposition.UNAVAILABLE, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(0, lease.activeCount())

        presenter.available = true
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, weatherCard()))
        assertEquals(1, lease.activeCount())
    }

    @Test
    fun `a throwing release dispatch is contained and the hold still flushes on finish`() {
        val hold = gate.beginSpeechHold { throw IllegalStateException("scope gone") }
        val card = weatherCard()
        assertEquals(CardDisposition.DEFERRED, gate.publish("get_weather", presenter, card))

        hold.onSpeechStarted() // must not throw into the TTS callback

        assertTrue(presenter.shown.isEmpty())
        hold.finish(flush = true)
        assertEquals(listOf(card), presenter.shown)
    }

    private fun weatherCard(id: String = "weather-1") = AssistantCard.Weather(
        cardId = id,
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
