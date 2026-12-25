package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.ScriptedResponse
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Model turns over the real tools and Stage (PAT-013): an action or `close_card` takes the card
 * off the screen while the tool runs, and a confirmation card stays with its own flow.
 *
 * Speech is off, so a card is on screen as soon as its turn completed.
 */
class CardCloseForActionTurnTest {

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        harness.speech.enabled = false
        // Rounds a scenario does not script (a follow-up after a tool result) end the turn.
        harness.llm.onExhausted = { ScriptedResponse.text("OK.") }
    }

    @After
    fun tearDown() {
        harness.close()
    }

    /** Runs a turn that shows the entity card of a seeded place and returns the card. */
    private fun showPlaceCard(ref: String): EntityCard {
        harness.llm.enqueue {
            text("Here it is.")
            toolCall("show_card", """{"ref":"$ref"}""")
        }
        harness.port.say("Show it.")
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }
        return harness.surface.shownCards.filterIsInstance<EntityCard>().single()
    }

    private fun seedPlaceRef(phone: String? = null): String =
        harness.seedPlace("Albert Heijn Damrak", phone = phone).value

    /** Runs a by-name `call` turn to the shown two-number confirmation card. */
    private fun showConfirmation(): ConfirmationCard {
        harness.llm.enqueue { toolCall("call", """{"name":"Anna de Vries"}""") }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        return harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
    }

    private fun hideReasonsOf(cardId: String): List<CardHideReason> =
        harness.surface.hidden.filter { it.first == cardId }.map { it.second }

    private fun nextTurnText(): String {
        val before = harness.llm.requestCount
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > before }
        return harness.llm.lastRequest().messages.last().toString()
    }

    @Test
    fun `navigate closes the visible card before the launch and tells the next turn`() {
        val ref = seedPlaceRef()
        val card = showPlaceCard(ref)
        var hiddenAtLaunch: List<CardHideReason>? = null
        harness.ports.routeLauncher.onLaunch = { hiddenAtLaunch = hideReasonsOf(card.id) }
        harness.llm.enqueue { toolCall("navigate", """{"to":"$ref"}""") }

        harness.port.say("Drive there.")

        P2Harness.awaitTrue { hiddenAtLaunch != null }
        assertEquals(listOf(CardHideReason.ACTION), hiddenAtLaunch)
        assertTrue(nextTurnText().contains("card ${card.id} (entity) closed for the action"))
    }

    @Test
    fun `navigate that launches nothing leaves the card for the driver`() {
        listOf("ambiguous kerkstraat", "p99").forEach { destination ->
            val target = P2Harness()
            try {
                target.bridge.attachSession(target.port)
                target.speech.enabled = false
                target.llm.onExhausted = { ScriptedResponse.text("Which one?") }
                val info = InfoCard("k9", "Battery")
                assertTrue(target.stage.showHeldCard(info))
                target.llm.enqueue { toolCall("navigate", """{"to":"$destination"}""") }

                target.port.say("Drive there.")
                P2Harness.awaitTrue { target.replyPresentations.isNotEmpty() }

                assertTrue("$destination launched", target.ports.routeLauncher.launches.isEmpty())
                assertFalse(
                    "$destination closed the card for an action",
                    target.surface.hidden.any { it.second == CardHideReason.ACTION },
                )
            } finally {
                target.close()
            }
        }
    }

    @Test
    fun `an action turn gets no default card even for the place it looked up`() {
        harness.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"}""")
            toolCall("navigate", """{"to":"Central Station"}""")
        }

        harness.port.say("Look up the Jumbo and drive to the station.")

        P2Harness.awaitTrue { harness.replyPresentations.isNotEmpty() }
        assertEquals(1, harness.ports.routeLauncher.launches.size)
        assertTrue("shown: ${harness.surface.shownCards}", harness.surface.shownCards.isEmpty())
    }

    @Test
    fun `an explicit show_card after the action still shows`() {
        val ref = seedPlaceRef()
        harness.llm.enqueue {
            text("On the way.")
            toolCall("navigate", """{"to":"$ref"}""")
            toolCall("show_card", """{"ref":"$ref"}""")
        }

        harness.port.say("Drive there and keep it on screen.")

        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }
        assertEquals(harness.surface.shownCards.single().id, harness.stage.visibleCard()?.id)
    }

    @Test
    fun `a claimed call closes the card and still passes the gate on its presentation`() {
        val ref = seedPlaceRef(phone = "+31 20 555 0102")
        val card = showPlaceCard(ref)
        harness.llm.enqueue { toolCall("call", """{"ref":"$ref"}""") }

        harness.port.say("Call them.")

        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)
        assertEquals(listOf(CardHideReason.ACTION), hideReasonsOf(card.id))
        assertFalse(harness.surface.shownCards.any { it is ConfirmationCard })
    }

    @Test
    fun `a call that only needs confirmation closes nothing for an action`() {
        val card = showPlaceCard(seedPlaceRef())

        showConfirmation()

        assertEquals(listOf(CardHideReason.REPLACED), hideReasonsOf(card.id))
        assertTrue(harness.dialerRequests.isEmpty())
        assertFalse(nextTurnText().contains("closed for the action"))
    }

    @Test
    fun `close_card closes the card while the turn is still running`() {
        val card = showPlaceCard(seedPlaceRef())
        lateinit var reply: CompletableDeferred<Unit>
        harness.llm.enqueue { toolCall("close_card") }
        harness.llm.enqueue {
            reply = holdBeforeFirstEvent()
            text("Closed.")
        }
        val before = harness.llm.requestCount

        harness.port.say("Close it.")

        P2Harness.awaitTrue { harness.llm.requestCount == before + 2 }
        assertEquals(listOf(CardHideReason.CLOSED), hideReasonsOf(card.id))
        reply.complete(Unit)
    }

    @Test
    fun `close_card leaves a confirmation card up until the reply`() {
        val card = showConfirmation()
        lateinit var reply: CompletableDeferred<Unit>
        harness.llm.enqueue { toolCall("close_card") }
        harness.llm.enqueue {
            reply = holdBeforeFirstEvent()
            text("Closed.")
        }
        val before = harness.llm.requestCount

        harness.port.say("Close it.")

        P2Harness.awaitTrue { harness.llm.requestCount == before + 2 }
        assertEquals("not closed at tool execution", emptyList<CardHideReason>(), hideReasonsOf(card.id))
        reply.complete(Unit)
        P2Harness.awaitTrue { hideReasonsOf(card.id) == listOf(CardHideReason.CLOSED) }
    }

    // An old card may still be on screen or named in an event line: its id is never handed out again.
    @Test
    fun `card ids keep counting in a new conversation`() {
        val first = showPlaceCard(seedPlaceRef())
        val firstStore = harness.conversation().entityStore
        harness.advance(harness.settings.idleMinutes() * 60_000L + 1)
        val ref = seedPlaceRef()
        assertTrue("premise: a new conversation", harness.conversation().entityStore !== firstStore)
        harness.llm.enqueue {
            text("Here it is.")
            toolCall("show_card", """{"ref":"$ref"}""")
        }

        harness.port.say("Show it.")

        P2Harness.awaitTrue { harness.surface.shownCards.size == 2 }
        assertEquals(listOf("k1", "k2"), listOf(first.id, harness.surface.shownCards.last().id))
    }

    @Test
    fun `close_card also removes a card staged earlier in the same turn`() {
        val ref = seedPlaceRef()
        harness.llm.enqueue {
            text("Nothing to see.")
            toolCall("show_card", """{"ref":"$ref"}""")
            toolCall("close_card")
        }

        harness.port.say("Show it and close it.")

        P2Harness.awaitTrue { harness.replyPresentations.isNotEmpty() }
        assertNull(harness.stage.visibleCard())
    }
}
