package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.entities.EntityRef
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden places + calls (plan Section 5): S1, S1b, S2, S2b, S3, S4, S5, S6, S6b at engine level.
 * Ref allocation in a fresh fixture is deterministic sequential (`p1`, `p2`, ... in backend
 * order), so scripted `show_card`/`show_list` rounds can name the refs the previous round will
 * allocate; every test also reads the refs back out of the tool results it asserts on.
 */
class GoldenPlacesCallsTest {

    @Test
    fun `S1 single place reply with explicit card ends the turn with no third round`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        fixture.llm.enqueue {
            text("Yes, until ten, six minutes away.")
            toolCall("show_card", """{"ref":"p1"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Is the Albert Heijn on Damrak open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Yes, until ten, six minutes away.", output.finalReply)
        assertEquals("the card ends the turn; no third round", 2, fixture.llm.requestCount)
        assertEquals("found", output.assertStatus("place_details", "found").status)
        output.assertStatus("show_card", "staged")
        val card = output.entityCard()
        assertNotNull("entity card for the found place", card)
        assertEquals("p1", card!!.ref.value)
        assertEquals(SurfaceAnchor.FINAL_REPLY, output.shows().single().anchor)
        assertFalse("explicit card, not the default policy", output.shows().single().isDefault)
        assertNull(output.listCard())
        assertTrue("nothing may dial in S1", fixture.ports.dialer.dialedNumbers.isEmpty())
        assertTrue("nothing may launch in S1", fixture.ports.routeLauncher.launches.isEmpty())
        fixture.assertHistoryValid("S1")
    }

    @Test
    fun `S1b default card policy shows the found place when the agent shows nothing`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        fixture.llm.enqueueText("Yes, until ten, six minutes away.")

        val output = fixture.runner.run(TurnInput.voice("Is the Albert Heijn on Damrak open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("found", output.assertStatus("place_details", "found").status)
        assertTrue("no show_card in the script", output.toolOutcomes.none { it.name == "show_card" })
        val card = output.entityCard()
        assertNotNull("default policy must show the found place", card)
        assertEquals("p1", card!!.ref.value)
        assertTrue("the card came from the default policy", output.usedDefaultCard())
        assertEquals(SurfaceAnchor.FINAL_REPLY, output.shows().single().anchor)
        fixture.assertHistoryValid("S1b")
    }

    @Test
    fun `S2 ambiguous place shows a list then a voice pick upgrades without re-fetch`() = runTest {
        val ports = com.bydmate.app.assistant.fakes.FakePorts()
        val fixture = GoldenFixture(
            ports = ports,
            tools = com.bydmate.app.assistant.fakes.realTools(
                ports,
                upgrader = com.bydmate.app.assistant.cards.PortDetailUpgrader(ports.places, ports.contacts),
            ),
        )
        // Backend order is nearest first: Centraal p1, Damrak p2, Rokin p3 (closed last).
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueue {
            text("Centraal, Damrak or Rokin?")
            toolCall("show_list", """{"title":"Which Albert Heijn?","refs":["p1","p2","p3"]}""")
        }

        val turn1 = fixture.runner.run(TurnInput.voice("Find an Albert Heijn"))
        val multiple = turn1.assertStatus("place_details", "multiple")
        assertEquals("three matches in backend order", listOf("p1", "p2", "p3"), matchRefs(multiple.resultJson))
        assertTrue(multiple.resultJson.indexOf("Centraal") < multiple.resultJson.indexOf("Damrak"))
        assertEquals("Centraal, Damrak or Rokin?", turn1.finalReply)
        assertEquals(ListeningHint.QUESTION, turn1.listening)
        turn1.assertStatus("show_list", "staged")
        val list = turn1.listCard()
        assertNotNull("list card with the question", list)
        assertEquals(
            listOf("p1", "p2", "p3"),
            list!!.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value },
        )
        // Stage stand-in: the shown list records its items as presented (turn 2 needs no re-fetch).
        fixture.store.current()!!.presentationLog.recordListItems(
            list.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref },
            turn1.turnId!!,
        )

        fixture.llm.enqueue {
            text("Centraal Station, three minutes away.")
            toolCall("show_card", """{"ref":"p1"}""")
        }
        val searchesBefore = fixture.ports.places.searchRequests.size
        val turn2 = fixture.runner.run(TurnInput.voice("the one at the station"))

        assertTrue("no re-fetch on the pick", turn2.toolOutcomes.none { it.name == "place_details" })
        assertEquals(searchesBefore, fixture.ports.places.searchRequests.size)
        // The SUMMARY place from the multiple upgrades its own details for the card (L4):
        // exactly one detail fetch, and the stored entity reaches DETAIL level.
        assertEquals(1, fixture.ports.places.detailsRequests.size)
        val upgraded = fixture.store.current()!!.entityStore.place(EntityRef.of(com.bydmate.app.assistant.entities.EntityKind.PLACE, 1))
        assertEquals(com.bydmate.app.assistant.entities.EntityLevel.DETAIL, upgraded!!.level)
        assertEquals("+31 20 555 0101", upgraded.phone)
        turn2.assertStatus("show_card", "staged")
        assertEquals("p1", turn2.entityCard()!!.ref.value)
        assertEquals("Centraal Station, three minutes away.", turn2.finalReply)
        fixture.assertHistoryValid("S2")
    }

    @Test
    fun `S2b self-resolve from a multiple shows the identified place card and no list`() = runTest {
        // Plan §5 S2b path: the lookup itself returns `multiple`; the driver's words
        // ("near Centraal station") identify p1, so the model continues with that ref and
        // shows its card with the reply - never a list (System[0] match rule).
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueue {
            text("Centraal Station, three minutes away.")
            toolCall("show_card", """{"ref":"p1"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Find the Albert Heijn near Centraal station"))

        val multiple = output.assertStatus("place_details", "multiple")
        assertEquals(listOf("p1", "p2", "p3"), matchRefs(multiple.resultJson))
        assertTrue(multiple.resultJson.indexOf("Centraal") < multiple.resultJson.indexOf("Damrak"))
        output.assertStatus("show_card", "staged")
        assertTrue("no show_list on a self-resolved pick", output.toolOutcomes.none { it.name == "show_list" })
        assertNull("a self-resolved pick must not show a list", output.listCard())
        assertEquals("p1", output.entityCard()!!.ref.value)
        assertFalse("explicit card, not the default policy", output.shows().single().isDefault)
        assertEquals("Centraal Station, three minutes away.", output.finalReply)
        fixture.assertHistoryValid("S2b")
    }

    @Test
    fun `S2b default policy shows a list for an unidentified multiple when the agent shows nothing`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueText("Centraal, Damrak or Rokin?")

        val output = fixture.runner.run(TurnInput.voice("Find an Albert Heijn"))

        output.assertStatus("place_details", "multiple")
        val list = output.listCard()
        assertNotNull("the default policy falls back to a list card", list)
        assertTrue("the list came from the default policy", output.usedDefaultCard())
        assertEquals(
            listOf("p1", "p2", "p3"),
            list!!.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value },
        )
        assertNull(output.entityCard())
        fixture.assertHistoryValid("S2b default list")
    }

    /** Runs the S1 lookup and records the card presentation the Stage would have recorded. */
    private suspend fun GoldenFixture.damrakPresented(): TurnOutput {
        llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        llm.enqueueText("Yes, until ten, six minutes away.")
        val lookup = runner.run(TurnInput.voice("Is the Albert Heijn on Damrak open?"))
        lookup.assertStatus("place_details", "found")
        store.current()!!.presentationLog.recordCard(
            EntityRef.of(com.bydmate.app.assistant.entities.EntityKind.PLACE, 1),
            turnId = lookup.turnId!!,
        )
        return lookup
    }

    @Test
    fun `S3 lookup then call by ref dials with the model silent`() = runTest {
        val fixture = GoldenFixture()
        fixture.damrakPresented()

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"p1"}""")
        }
        val output = fixture.runner.run(TurnInput.voice("call them"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val call = output.assertStatus("call", "calling")
        assertTrue("call by ref, not by name", call.argumentsJson.contains(""""ref":"p1""""))
        assertNull("the model stays silent when calling", output.finalReply)
        assertTrue(output.startedCall)
        assertTrue(output.endsTurn)
        assertNotNull(output.pendingDial)
        assertEquals("+31205550102", output.pendingDial!!.number)
        assertEquals("Albert Heijn Damrak", output.callAnnouncement?.name)
        assertEquals(ListeningHint.CLOSE_AFTER_SPEECH, output.listening)
        assertTrue("the harness dials, never the tool round", fixture.ports.dialer.dialedNumbers.isEmpty())
        assertTrue("no re-fetch for the call", output.toolOutcomes.none { it.name == "place_details" })
        fixture.assertHistoryValid("S3")
    }

    @Test
    fun `S4 call first asks confirmation then yes calls by ref`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Albert Heijn Damrak","kind":"place"}""")
        }
        fixture.llm.enqueueText("Call Albert Heijn Damrak?")

        val turn1 = fixture.runner.run(TurnInput.voice("Call Albert Heijn Damrak"))
        val asked = turn1.assertStatus("call", "needs_confirmation")
        turn1.assertGate("needs_confirmation")
        assertTrue("the gate stages a confirmation proposal", turn1.confirmationProposals.isNotEmpty())
        assertNull("no pending dial before confirmation", turn1.pendingDial)
        assertTrue(turn1.surfaces.isEmpty())
        assertTrue("nothing dials before yes", fixture.ports.dialer.dialedNumbers.isEmpty())
        assertEquals("Call Albert Heijn Damrak?", turn1.finalReply)
        assertEquals(ListeningHint.QUESTION, turn1.listening)
        val ref = refIn(asked.resultJson)
        assertNotNull("needs_confirmation carries the resolved ref", ref)
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"$ref"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("call", "calling")
        assertTrue(turn2.startedCall)
        assertNull("the model stays silent when calling", turn2.finalReply)
        assertEquals("+31205550102", turn2.pendingDial!!.number)
        fixture.assertHistoryValid("S4")
    }

    @Test
    fun `S5 contact with two numbers asks choose_number then mobile dials`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Anna"}""")
        }
        fixture.llm.enqueueText("Mobile or work?")

        val turn1 = fixture.runner.run(TurnInput.voice("Call Anna"))
        val asked = turn1.assertStatus("call", "choose_number")
        turn1.assertGate("choose_number")
        assertTrue("no dial before the number is chosen", fixture.ports.dialer.dialedNumbers.isEmpty())
        assertNull(turn1.pendingDial)
        assertEquals("Mobile or work?", turn1.finalReply)
        val ref = refIn(asked.resultJson)
        assertNotNull("choose_number carries the contact ref", ref)
        // Stage stand-in for the shown confirmation: the gate proposal becomes SHOWN (AV-04).
        fixture.store.current()!!.gate.markShown(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(EntityRef.parseOrNull(ref!!)!!),
        )

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"$ref","number":"mobile"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("mobile"))

        turn2.assertStatus("call", "calling")
        assertEquals("+31612344821", turn2.pendingDial!!.number)
        assertEquals("mobile", turn2.pendingDial!!.label)
        assertTrue(turn2.startedCall)
        fixture.assertHistoryValid("S5")
    }

    @Test
    fun `S6 several contacts list then voice pick calls without another confirmation`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Jan"}""")
        }
        fixture.llm.enqueue {
            text("Jan de Vries, Jan Bakker or Jan Smit?")
            toolCall("show_list", """{"title":"Which Jan?","refs":["c1","c2","c3"]}""")
        }

        val turn1 = fixture.runner.run(TurnInput.voice("Call Jan"))
        val multiple = turn1.assertStatus("call", "multiple")
        assertEquals(listOf("c1", "c2", "c3"), matchRefs(multiple.resultJson))
        assertTrue(multiple.resultJson.indexOf("Bakker") in 0 until multiple.resultJson.indexOf("Smit"))
        assertTrue("no dial while unpicked", fixture.ports.dialer.dialedNumbers.isEmpty())
        val list = turn1.listCard()
        assertNotNull("list card with the three Jans", list)
        assertEquals(listOf("c1", "c2", "c3"), list!!.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value })
        fixture.store.current()!!.presentationLog.recordListItems(
            list.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref },
            turn1.turnId!!,
        )

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"c2"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("Bakker"))

        turn2.assertStatus("call", "calling")
        assertEquals("+31655553302", turn2.pendingDial!!.number)
        assertEquals("Jan Bakker", turn2.callAnnouncement?.name)
        assertTrue(turn2.startedCall)
        fixture.assertHistoryValid("S6")
    }

    @Test
    fun `S6b spoken multiple without a list still needs confirmation`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Jan"}""")
        }
        fixture.llm.enqueueText("Jan de Vries, Jan Bakker or Jan Smit?")

        val turn1 = fixture.runner.run(TurnInput.voice("Call Jan"))
        turn1.assertStatus("call", "multiple")
        assertNull("no list card was shown", turn1.listCard())
        // No presentation is recorded: the names were only spoken (no list, no card, no pick).

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"c2"}""")
        }
        fixture.llm.enqueueText("Call Jan Bakker?")
        val turn2 = fixture.runner.run(TurnInput.voice("Bakker"))

        turn2.assertStatus("call", "needs_confirmation")
        turn2.assertGate("needs_confirmation")
        assertNull(turn2.pendingDial)
        assertTrue(fixture.ports.dialer.dialedNumbers.isEmpty())
        fixture.assertHistoryValid("S6b")
    }
}
