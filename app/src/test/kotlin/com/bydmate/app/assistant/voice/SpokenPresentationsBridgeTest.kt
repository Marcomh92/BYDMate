package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.PresentationHow
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.stage.ReplyPresentation
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * B4 (Sections 4.8/4.9/4.10, AV-04) through the real Stage/bridge wire ([P2Harness] passes
 * `onReplyPresented` to the bridge, exactly as production wiring must): a `found` entity named
 * in a played or displayed reply is recorded `SPOKEN_SINGLE`, unspoken or unnamed text is not,
 * list picks record `PICKED`, and with cards off the options a `multiple` reply names count as
 * presented list items for a follow-up sensitive action — unnamed ones do not.
 *
 * Adversary angles: presentations recorded before the audio starts, after an interrupt or
 * session end, from intermediate (non-final) model text, duplicated by a repeated audio-start
 * callback, or granted by a stray reply event — each would let the gate allow a sensitive
 * action on an entity the driver never actually heard presented.
 */
class SpokenPresentationsBridgeTest {

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private fun log() = harness.conversation().presentationLog

    private fun placeRef(id: Int) = EntityRef.of(EntityKind.PLACE, id)
    private fun contactRef(id: Int) = EntityRef.of(EntityKind.CONTACT, id)

    /**
     * Waits until [reply] reached the driver: queued for speech with TTS on, or displayed on
     * the transcript with TTS off (no speech queue exists then — waiting on `speech.allTexts()`
     * would time out before any assertion runs).
     */
    private fun awaitReplyReachedDriver(reply: String) {
        if (harness.speech.enabled) {
            P2Harness.awaitTrue { harness.speech.allTexts().contains(reply) }
        } else {
            P2Harness.awaitTrue { harness.transcript.replyLines.contains(reply) }
        }
    }

    /** A `found` place turn whose final reply is [reply]; speech queued, nothing played yet. */
    private fun foundPlaceTurn(reply: String) {
        harness.llm.enqueue { toolCall("place_details", """{"query":"Albert Heijn Damrak"}""") }
        harness.llm.enqueueText(reply)
        harness.port.say("Is the Albert Heijn on Damrak open?")
        awaitReplyReachedDriver(reply)
    }

    /** A `multiple` call turn for "Jan" (c1 de Vries, c2 Bakker, c3 Smit); nothing played yet. */
    private fun multipleJanTurn(reply: String) {
        harness.llm.enqueue { toolCall("call", """{"name":"Jan"}""") }
        harness.llm.enqueueText(reply)
        harness.port.say("Call Jan.")
        awaitReplyReachedDriver(reply)
    }

    private fun cardsOffMultipleJanNamedTwo() {
        harness.settings.setCardsEnabled(false)
        multipleJanTurn("Jan de Vries or Jan Bakker?")
        harness.speech.lastHandle().fireStart(0)
    }

    @Test
    fun `found entity named in the played reply records SPOKEN_SINGLE once at audio start`() {
        val ref = placeRef(1)
        foundPlaceTurn("Yes, Albert Heijn Damrak is open until ten.")
        assertTrue("enqueued but unplayed text presents nothing", log().presentations(ref).isEmpty())

        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireStart(0)

        val spoken = log().presentations(ref).filter { it.how == PresentationHow.SPOKEN_SINGLE }
        assertEquals("exactly one spoken-single record, fireStart twice", 1, spoken.size)
        assertEquals("recorded under the reply turn's id (first turn of a fresh harness)", 1L, spoken.single().turnId)
        assertTrue(
            "the gate may use it from the next turn on",
            log().wasPresented(ref, currentTurnId = 2L, nowMs = harness.mono.nowMs()),
        )
        assertFalse(
            "the presenting turn itself may not use it",
            log().wasPresented(ref, currentTurnId = 1L, nowMs = harness.mono.nowMs()),
        )
    }

    @Test
    fun `found entity not named in the played final reply records no SPOKEN_SINGLE`() {
        val ref = placeRef(1)
        foundPlaceTurn("Yes, it is open until ten.")

        harness.speech.lastHandle().fireStart(0)

        assertTrue(
            "the reply never named the entity",
            log().presentations(ref).none { it.how == PresentationHow.SPOKEN_SINGLE },
        )
    }

    @Test
    fun `entity named only in intermediate non-final text records no SPOKEN_SINGLE`() {
        val ref = placeRef(1)
        harness.llm.enqueue {
            text("Albert Heijn Damrak is open until ten.")
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        harness.llm.enqueueText("It closes at ten.")
        harness.port.say("Is the Albert Heijn on Damrak open?")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("It closes at ten.") }

        harness.speech.lastHandle().fireStart(0)

        assertTrue(
            "only the final played reply counts, was: ${log().presentations(ref)}",
            log().presentations(ref).none { it.how == PresentationHow.SPOKEN_SINGLE },
        )
    }

    @Test
    fun `found entity named in a displayed reply with TTS off records SPOKEN_SINGLE with no audio`() {
        val ref = placeRef(1)
        harness.speech.enabled = false
        foundPlaceTurn("Yes, Albert Heijn Damrak is open until ten.")

        assertTrue("TTS off starts no speech queue", harness.speech.handles.isEmpty())
        P2Harness.awaitTrue {
            log().presentations(ref).any { it.how == PresentationHow.SPOKEN_SINGLE }
        }
    }

    @Test
    fun `barge-in clears the reply lookups so a replayed reply event records nothing`() {
        val ref = placeRef(1)
        foundPlaceTurn("Yes, Albert Heijn Damrak is open until ten.")
        val handle = harness.speech.lastHandle()
        handle.fireStart(0)
        P2Harness.awaitTrue {
            log().presentations(ref).any { it.how == PresentationHow.SPOKEN_SINGLE }
        }
        // The exact event the bridge accepted for this turn, with its live token and turn id.
        // Replaying it after the cleanup must be inert; a late Stage callback alone cannot
        // prove the bridge cleanup ran, because the Stage already drops stale batches.
        val accepted = harness.replyPresentations.single()
        val stopsBefore = harness.speech.stopCalls

        harness.port.bargeIn()
        P2Harness.awaitTrue { harness.speech.stopCalls > stopsBefore }
        handle.fireStart(0)
        harness.bridge.onReplyPresented(accepted)

        assertEquals(
            "no second spoken-single record after the barge-in cleared the lookups",
            1,
            log().presentations(ref).count { it.how == PresentationHow.SPOKEN_SINGLE },
        )
    }

    @Test
    fun `session end clears the reply lookups so a replayed reply event records nothing`() {
        val ref = placeRef(1)
        foundPlaceTurn("Yes, Albert Heijn Damrak is open until ten.")
        val handle = harness.speech.lastHandle()
        handle.fireStart(0)
        P2Harness.awaitTrue {
            log().presentations(ref).any { it.how == PresentationHow.SPOKEN_SINGLE }
        }
        val accepted = harness.replyPresentations.single()
        val stopsBefore = harness.speech.stopCalls

        harness.port.endSession()
        P2Harness.awaitTrue { harness.speech.stopCalls > stopsBefore }
        handle.fireStart(0)
        harness.bridge.onReplyPresented(accepted)

        assertEquals(
            "no second spoken-single record after the session end cleared the lookups",
            1,
            log().presentations(ref).count { it.how == PresentationHow.SPOKEN_SINGLE },
        )
    }

    @Test
    fun `a stray reply event mismatching token or turn id records nothing`() {
        val ref = placeRef(1)
        foundPlaceTurn("Yes, Albert Heijn Damrak is open until ten.")
        harness.speech.lastHandle().fireStart(0)
        val accepted = harness.replyPresentations.single()
        val before = log().presentations(ref).count { it.how == PresentationHow.SPOKEN_SINGLE }
        assertEquals(1, before)

        // Each guard isolated on its own: right turn id with a wrong token, right token with a
        // wrong (or null) turn id. An observer checking only one field would still record here.
        harness.bridge.onReplyPresented(accepted.copy(turnToken = accepted.turnToken + 1))
        harness.bridge.onReplyPresented(accepted.copy(turnId = 9999L))
        harness.bridge.onReplyPresented(accepted.copy(turnId = null))

        assertEquals(before, log().presentations(ref).count { it.how == PresentationHow.SPOKEN_SINGLE })
    }

    @Test
    fun `multiple reply records no SPOKEN_SINGLE and the shown cards-on list presents every row`() {
        multipleJanTurn("Jan de Vries?")

        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }

        val refs = listOf(contactRef(1), contactRef(2), contactRef(3))
        refs.forEach { ref ->
            assertTrue(
                "a multiple result never records SPOKEN_SINGLE for $ref",
                log().presentations(ref).none { it.how == PresentationHow.SPOKEN_SINGLE },
            )
            assertTrue(
                "cards-on LIST_ITEM comes from the shown card, even for options the reply did not name ($ref)",
                log().presentations(ref).any { it.how == PresentationHow.LIST_ITEM },
            )
        }
    }

    @Test
    fun `cards off options named in the played multiple reply record LIST_ITEM and unnamed do not`() {
        cardsOffMultipleJanNamedTwo()

        assertTrue("no list card is shown with cards off", harness.surface.shownCards.none { it is ListCard })
        assertTrue(log().presentations(contactRef(1)).any { it.how == PresentationHow.LIST_ITEM })
        assertTrue(log().presentations(contactRef(2)).any { it.how == PresentationHow.LIST_ITEM })
        assertTrue("Jan Smit was not named", log().presentations(contactRef(3)).isEmpty())
        listOf(contactRef(1), contactRef(2), contactRef(3)).forEach { ref ->
            assertTrue(log().presentations(ref).none { it.how == PresentationHow.SPOKEN_SINGLE })
        }
    }

    @Test
    fun `cards off options named in a displayed multiple reply record LIST_ITEM with TTS off`() {
        harness.speech.enabled = false
        harness.settings.setCardsEnabled(false)
        multipleJanTurn("Jan de Vries?")

        P2Harness.awaitTrue {
            log().presentations(contactRef(1)).any { it.how == PresentationHow.LIST_ITEM }
        }
        assertTrue(log().presentations(contactRef(2)).isEmpty())
        assertTrue(log().presentations(contactRef(3)).isEmpty())
    }

    @Test
    fun `cards off follow-up call to a named option dials without confirmation`() {
        cardsOffMultipleJanNamedTwo()
        harness.llm.enqueue { toolCall("call", """{"ref":"c2"}""") }
        harness.port.say("Call Jan Bakker.")

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Jan Bakker") }
        }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)

        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals("+31 6 5555 3302", harness.dialerRequests.single().number)
    }

    @Test
    fun `cards off follow-up call to an unnamed option still needs confirmation and does not dial`() {
        cardsOffMultipleJanNamedTwo()
        harness.llm.enqueue { toolCall("call", """{"ref":"c3"}""") }
        harness.llm.enqueueText("Shall I call Jan Smit?")
        harness.port.say("Call Jan Smit.")

        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Shall I call Jan Smit?")
        }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        assertTrue("an unpresented target must never dial directly", harness.dialerRequests.isEmpty())
        assertEquals(
            ProposalState.STAGED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `tapping a list ref row records PICKED at the pick turn`() {
        val damrak = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val centraal = harness.seedPlace("Albert Heijn Centraal Station", phone = null)
        harness.llm.enqueue {
            text("Which one?")
            toolCall("show_list", """{"title":"Which one?","refs":["${damrak.value}","${centraal.value}"]}""")
        }
        harness.port.say("Find an Albert Heijn.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }
        val list = harness.surface.shownCards.filterIsInstance<ListCard>().single()
        val listTurnId = log().presentations(damrak).first().turnId
        harness.llm.enqueueText("You picked Albert Heijn Centraal Station.")
        val row = list.rows.filterIsInstance<ListCardRow.Ref>().first { it.ref == centraal }

        harness.runner.onListRowTapped(list, row)

        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("You picked Albert Heijn Centraal Station.")
        }
        val picked = log().presentations(centraal).filter { it.how == PresentationHow.PICKED }
        assertEquals(1, picked.size)
        assertTrue("the pick belongs to its own later turn", picked.single().turnId > listTurnId)
        assertTrue(
            "the pick satisfies the gate from the following turn",
            log().wasPresented(centraal, currentTurnId = picked.single().turnId + 1, nowMs = harness.mono.nowMs()),
        )
        assertTrue(log().presentations(damrak).none { it.how == PresentationHow.PICKED })
    }

    @Test
    fun `tapping an option row without a ref records no PICKED`() {
        harness.llm.enqueue {
            text("Pick one.")
            toolCall("show_list", """{"title":"Pick one","options":["Alpha","Beta"]}""")
        }
        harness.port.say("Choose something.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }
        val list = harness.surface.shownCards.filterIsInstance<ListCard>().single()
        harness.llm.enqueueText("You picked Alpha.")
        val row = list.rows.filterIsInstance<ListCardRow.Option>().first { it.text == "Alpha" }

        harness.runner.onListRowTapped(list, row)

        P2Harness.awaitTrue { harness.speech.allTexts().contains("You picked Alpha.") }
        assertTrue(
            "an option pick carries no ref and records nothing",
            log().all().none { it.how == PresentationHow.PICKED },
        )
    }
}
