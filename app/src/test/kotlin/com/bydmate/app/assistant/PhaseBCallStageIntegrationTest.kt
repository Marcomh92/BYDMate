package com.bydmate.app.assistant

import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase B Stage C integration (B3 + B4): the by-name call two-step and the spoken-presentation
 * gate exercised through the whole wired harness — utterance -> engine -> real `CallTool` /
 * `EntityStore` / gate -> Stage speech and confirmation card -> voice "yes" -> dial.
 *
 * Workstream tests already pin the tool alone (`CallToolTest`, by-name reuse against a manual
 * card presentation) and the bridge alone (voice yes retried by ref, `AssistantVoiceBridgeTest`).
 * What neither covers is the composition: a by-name retry after a real spoken confirmation, a
 * contacts failure falling through to a place dial, and a `found` entity whose only presentation
 * is the played reply satisfying the gate for a follow-up `call{ref}`.
 *
 * Adversary angles: the second turn re-searches contacts and allocates a duplicate entity
 * (B3 broken), the voice yes confirms a stale or wrong-target proposal, a permission denial
 * silently falls through to places and dials, or a merely displayed/printed name grants the
 * gate without audio.
 */
class PhaseBCallStageIntegrationTest {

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

    private fun entities() = harness.conversation().entityStore.all()

    private fun contacts() = entities().filterIsInstance<Entity.Contact>()

    private fun places() = entities().filterIsInstance<Entity.Place>()

    /** Plays and drains the current speech handle's first message. */
    private fun playAndDrainFirstMessage() {
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
    }

    @Test
    fun `by-name call asks then a spoken yes repeats the name, reuses the entity and dials once`() {
        harness.llm.enqueue { toolCall("call", """{"name":"Jan Bakker"}""") }
        harness.llm.enqueueText("Shall I call Jan Bakker?")
        harness.port.say("Call Jan Bakker.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Jan Bakker?") }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        assertEquals("turn 1 searched contacts exactly once", 1, harness.ports.contacts.searchQueries.size)
        assertEquals("turn 1 fetched the single match's details once", 1, harness.ports.contacts.detailsRequests.size)
        assertEquals(1, contacts().size)
        val ref = contacts().single().ref
        assertTrue("nothing dials before the driver answers", harness.dialerRequests.isEmpty())

        // The model repeats the call BY NAME (no ref retained): the retry re-looks-up the
        // contact but must land on the stored entity/ref (reuse by lookup key,
        // CallTool.kt:313-317), and the bridge's voice-yes arming must let it through the
        // gate and dial.
        harness.llm.enqueue { toolCall("call", """{"name":"Jan Bakker"}""") }
        harness.port.say("yes")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Jan Bakker") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }

        assertEquals("+31 6 5555 3302", harness.dialerRequests.single().number)
        // The by-name retry necessarily re-searches and re-fetches details to obtain the
        // provider id (CallTool registers/reuses by that key only afterwards,
        // CallTool.kt:221-224,313-317); the B3 contract it must keep — asserted below — is
        // that the retry lands on the same stored entity/ref and dials that target.
        assertEquals("still exactly the turn-1 entity, dialed by its ref", listOf(ref), contacts().map { it.ref })
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `contacts permission denial reaches the model as permission_denied and never falls through`() {
        harness.ports.contacts.failure = PortFailure.PERMISSION_DENIED
        harness.llm.enqueue { toolCall("call", """{"name":"Jan Bakker"}""") }
        harness.llm.enqueueText("I cannot access your contacts.")
        harness.port.say("Call Jan Bakker.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("I cannot access your contacts.") }

        val roundTwoTools = harness.llm.requestAt(1).messages
            .filterIsInstance<com.bydmate.app.assistant.llm.LlmMessage.Tool>()
            .joinToString("\n") { it.content }
        assertTrue(
            "the model sees the honest permission_denied status, was: $roundTwoTools",
            roundTwoTools.contains("permission_denied"),
        )
        assertTrue("no place fallback on permission denial", harness.ports.places.searchRequests.isEmpty())
        assertTrue("no contact entity registered", contacts().isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
    }

    @Test
    fun `non-permission contacts failure falls through to a place and the by-name yes dials the stored place`() {
        harness.ports.contacts.failure = PortFailure.FAILED
        harness.llm.enqueue { toolCall("call", """{"name":"Albert Heijn Damrak"}""") }
        harness.llm.enqueueText("Shall I call Albert Heijn Damrak?")
        harness.port.say("Call the Albert Heijn on Damrak.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Albert Heijn Damrak?") }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        assertEquals(
            "contacts were queried first with the spoken name",
            listOf("Albert Heijn Damrak"),
            harness.ports.contacts.searchQueries.map { it.first },
        )
        assertEquals(1, harness.ports.places.searchRequests.size)
        assertEquals("the fallthrough resolved a place, not a contact", 1, places().size)
        assertTrue(contacts().isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())

        harness.llm.enqueue { toolCall("call", """{"name":"Albert Heijn Damrak"}""") }
        harness.port.say("yes")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Albert Heijn Damrak") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }

        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)
        assertEquals(1, places().size)
        assertTrue(contacts().isEmpty())
    }

    @Test
    fun `a found place named in the played reply satisfies the gate for a direct follow-up call by ref`() {
        harness.settings.setCardsEnabled(false)
        harness.llm.enqueue { toolCall("place_details", """{"query":"Albert Heijn Damrak"}""") }
        harness.llm.enqueueText("Yes, Albert Heijn Damrak is open until ten.")
        harness.port.say("Is the Albert Heijn on Damrak open?")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Yes, Albert Heijn Damrak is open until ten.")
        }
        playAndDrainFirstMessage()

        // No card, no voice-yes window: the played reply naming the found place is the only
        // presentation (SPOKEN_SINGLE, B4). The follow-up call by ref must dial directly.
        harness.llm.enqueue { toolCall("call", """{"ref":"p1"}""") }
        harness.port.say("Call them.")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Albert Heijn Damrak") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }

        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)
        assertFalse(
            "a presented target must not be re-asked for confirmation",
            harness.speech.allTexts().any { it.contains("Shall I call") },
        )
        assertTrue(
            "no confirmation proposal was staged for the presented call",
            harness.conversation().gate.proposals().none { it.state == ProposalState.STAGED },
        )
    }

    @Test
    fun `a found place named in a displayed-only reply satisfies the gate for a direct follow-up call by ref`() {
        harness.settings.setCardsEnabled(false)
        harness.speech.enabled = false
        harness.llm.enqueue { toolCall("place_details", """{"query":"Albert Heijn Damrak"}""") }
        harness.llm.enqueueText("Yes, Albert Heijn Damrak is open until ten.")
        harness.port.say("Is the Albert Heijn on Damrak open?")
        P2Harness.awaitTrue {
            harness.transcript.replyLines.contains("Yes, Albert Heijn Damrak is open until ten.")
        }
        assertTrue("TTS off starts no speech queue", harness.speech.handles.isEmpty())

        // The displayed reply is the only presentation (SPOKEN_SINGLE from the displayed
        // text). The follow-up call by ref must dial directly, with no confirmation ask.
        val ref = com.bydmate.app.assistant.entities.EntityRef.parseOrNull("p1")!!
        assertTrue(
            "the displayed reply recorded a SPOKEN_SINGLE presentation",
            harness.conversation().presentationLog.presentations(ref)
                .any { it.how == com.bydmate.app.assistant.entities.PresentationHow.SPOKEN_SINGLE },
        )

        harness.llm.enqueue { toolCall("call", """{"ref":"p1"}""") }
        harness.port.say("Call them.")
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }

        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)
        assertTrue(
            "no confirmation proposal was staged for the presented call",
            harness.conversation().gate.proposals().none { it.state == ProposalState.STAGED },
        )
    }
}
