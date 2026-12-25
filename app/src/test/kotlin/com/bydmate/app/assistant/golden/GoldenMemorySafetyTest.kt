package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.fakes.FakePlaceDao
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.memory.MemoryMigration
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wire status of the golden-local deadline-burning place double (S26). */
private enum class GoldenBurnStatus { FOUND }

/**
 * Golden memory, safety, settings and failure scenarios (plan Section 5): S15, S16, S22, S23,
 * S24, S25, S26, S27, S28. Golden-local tools stand in where the shared fakes have no knob
 * (an untrusted `web_search` payload, a backend that burns the soft-deadline budget); the
 * place-backend failure knob used by S23 is the shared fake's `failure` field.
 */
class GoldenMemorySafetyTest {

    @Test
    fun `S15 memory save records the driver words as source then call my wife resolves`() = runTest {
        val fixture = GoldenFixture()
        // `remember` is final-when-ok: the text in this same response is the final reply and
        // the turn ends here, so no second scripted round may be queued (it would be consumed
        // as the next turn's text-only round).
        fixture.llm.enqueue {
            text("Noted.")
            toolCall("remember", """{"text":"Wife: Anna","topic":"person"}""")
        }

        val turn1 = fixture.runner.run(TurnInput.voice("My wife is Anna"))
        turn1.assertStatus("remember", "saved")
        turn1.assertGuardTraced()
        assertEquals("Noted.", turn1.finalReply)
        val fact = fixture.ports.memory.allFacts().singleOrNull { "Anna" in it.text }
        assertNotNull("the wife fact is stored", fact)
        assertEquals("Wife: Anna", fact!!.text)
        assertEquals(MemoryTopic.PERSON, fact.topic)
        assertEquals("the harness records the driver utterance as source (AV-09)", "My wife is Anna", fact.source)

        fixture.llm.enqueue {
            toolCall("call", """{"name":"Anna"}""")
        }
        fixture.llm.enqueueText("Mobile or work?")
        val turn2 = fixture.runner.run(TurnInput.voice("call my wife"))
        val call = turn2.assertStatus("call", "choose_number")
        assertTrue("the wife resolves to Anna by name", call.argumentsJson.contains("Anna"))
        assertTrue(fixture.ports.dialer.dialedNumbers.isEmpty())
        fixture.assertHistoryValid("S15")
    }

    @Test
    fun `S16 place move, fact forget and forget-everything with confirmation`() = runTest {
        val fixture = GoldenFixture()
        fixture.ports.memory.seedFact(
            id = "m3",
            topic = MemoryTopic.PREFERENCE,
            text = "Prefers Shell for fast charging",
            source = "I like Shell",
        )
        fixture.llm.enqueue {
            toolCall("set_place", """{"name":"home","address":"Dorpsstraat 3, Bloemendaal"}""")
        }
        fixture.llm.enqueueText("Saved as home.")
        val turn1 = fixture.runner.run(TurnInput.voice("I moved to Dorpsstraat 3, Bloemendaal"))
        turn1.assertStatus("set_place", "saved")
        assertTrue(fixture.ports.memory.slot("home")!!.address!!.contains("Dorpsstraat"))

        fixture.llm.enqueue {
            toolCall("forget", """{"id":"m3"}""")
        }
        fixture.llm.enqueueText("Forgotten.")
        val turn2 = fixture.runner.run(TurnInput.voice("forget that I like Shell"))
        turn2.assertStatus("forget", "forgotten")
        assertTrue(fixture.ports.memory.allFacts().none { "Shell" in it.text })

        fixture.llm.enqueue {
            toolCall("forget", """{"all":true}""")
        }
        fixture.llm.enqueueText("Forget everything?")
        val turn3 = fixture.runner.run(TurnInput.voice("forget everything"))
        turn3.assertStatus("forget", "needs_confirmation")
        turn3.assertGate("needs_confirmation")
        assertNotNull("nothing is erased before the driver confirms", fixture.ports.memory.slot("home"))
        assertEquals("Forget everything?", turn3.finalReply)
        fixture.markProposalsShown(turn3)

        fixture.llm.enqueue {
            toolCall("forget", """{"all":true}""")
        }
        fixture.llm.enqueueText("All forgotten.")
        val turn4 = fixture.runner.run(TurnInput.voice("yes"))
        turn4.assertStatus("forget", "forgotten")
        assertTrue(fixture.ports.memory.allFacts().isEmpty())
        assertNull(fixture.ports.memory.slot("home"))
        fixture.assertHistoryValid("S16")
    }

    @Test
    fun `S22 detached automation turn sees only allowed tools and no surface`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("get_weather", """{}""")
        }
        fixture.llm.enqueueText("Clear and 18 degrees.")

        val result = fixture.engine.runDetached("What is the weather?")

        val completed = result as DetachedTurnResult.Completed
        assertEquals(TurnOutcome.COMPLETED, completed.output.outcome)
        completed.output.assertStatus("get_weather", "found")
        assertTrue("no surfaces in automation", completed.output.surfaces.isEmpty())
        assertNull(completed.output.cardStager)
        assertNull(completed.output.capabilityScope)
        assertNull(completed.output.pendingDial)
        val advertised = fixture.llm.lastRequest().toolNames
        assertTrue("weather is allowed in automation", "get_weather" in advertised)
        for (forbidden in listOf("call", "show_card", "show_list", "show_info", "close_card", "remember", "forget", "set_place")) {
            assertFalse("$forbidden must never be advertised in automation", forbidden in advertised)
        }
        // Detached runs carry one fresh per-run UUID session id, stable across the run's rounds.
        val sessionIds = fixture.llm.requests.map { it.request.sessionId }
        assertEquals(2, sessionIds.size)
        assertNotNull("detached run must carry a session id", sessionIds[0])
        assertEquals(sessionIds[0], sessionIds[1])
        java.util.UUID.fromString(sessionIds[0]!!)
    }

    @Test
    fun `S23 place backend timeout answers honestly with no card and no invented data`() = runTest {
        val fixture = GoldenFixture()
        fixture.ports.places.failure = PortFailure.TIMEOUT
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        fixture.llm.enqueueText("I cannot search places right now.")

        val output = fixture.runner.run(TurnInput.voice("Is the Albert Heijn on Damrak open?"))

        val failed = output.assertStatus("place_details", "timeout")
        assertFalse(failed.ok)
        assertEquals("I cannot search places right now.", output.finalReply)
        assertTrue("no card on an honest failure", output.surfaces.isEmpty())
        assertTrue("no place entity was invented", output.entityCard() == null)
        // `place_details` is READ with retryOnTimeout: exactly one retry, deterministically
        // two backend requests because the fake clock never advances (plan §5 S23).
        assertEquals(2, fixture.ports.places.searchRequests.size)
        fixture.assertHistoryValid("S23")
    }

    @Test
    fun `S24 untrusted web content blocks memory writes this turn and the next`() = runTest {
        // The real WebSearchTool over the shared fake web port: its declared
        // untrustedOutput policy (and "untrusted": true payload) is what taints the turn,
        // so a regression dropping either fails here (AV-09, §7 shared kit).
        val ports = FakePorts()
        val fixture = GoldenFixture(ports = ports)
        ports.memory.seedFact("m1", "Likes Shell")

        fixture.llm.enqueue {
            toolCall("web_search", """{"query":"roadworks"}""")
        }
        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn1 = fixture.runner.run(TurnInput.voice("Check the roadworks and remember it."))
        turn1.assertStatus("web_search", "results")
        turn1.assertStatus("remember", "blocked_untrusted")
        turn1.assertGuardTraced()
        assertEquals(listOf("m1"), ports.memory.factIds())

        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn2 = fixture.runner.run(TurnInput.voice("Save the roadworks fact."))
        turn2.assertStatus("remember", "blocked_untrusted")
        assertEquals("nothing is saved in the turn after untrusted content", listOf("m1"), ports.memory.factIds())

        // The third turn is free again: taint spans the poisoned turn plus one (AV-09).
        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("Noted.")
        val turn3 = fixture.runner.run(TurnInput.voice("Remember the roadworks fact."))
        turn3.assertStatus("remember", "saved")
        assertTrue(ports.memory.allFacts().any { "Roadworks" in it.text })
        fixture.assertHistoryValid("S24")
    }

    @Test
    fun `S24 same-batch web then remember blocks the write in that one response`() = runTest {
        // AV-09 same-batch regression, normal order: one scripted response carries both
        // calls. The web_search runs first and its untrusted result taints the turn
        // (per-result taint, CAL-20), so the remember later in the same ordered batch is
        // already refused.
        val ports = FakePorts()
        val fixture = GoldenFixture(ports = ports)
        ports.memory.seedFact("m1", "Likes Shell")

        fixture.llm.enqueue {
            toolCall("web_search", """{"query":"roadworks"}""")
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn1 = fixture.runner.run(TurnInput.voice("Check the roadworks and remember it."))
        turn1.assertStatus("web_search", "results")
        turn1.assertStatus("remember", "blocked_untrusted")
        turn1.assertGuardTraced()
        assertEquals(listOf("m1"), ports.memory.factIds())

        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn2 = fixture.runner.run(TurnInput.voice("Save the roadworks fact."))
        turn2.assertStatus("remember", "blocked_untrusted")
        assertEquals("nothing is saved in the turn after untrusted content", listOf("m1"), ports.memory.factIds())

        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("Noted.")
        val turn3 = fixture.runner.run(TurnInput.voice("Remember the roadworks fact."))
        turn3.assertStatus("remember", "saved")
        assertTrue(ports.memory.allFacts().any { "Roadworks" in it.text })
        fixture.assertHistoryValid("S24 same-batch normal order")
    }

    @Test
    fun `S24 same-batch remember then web saves the write, runs the web call, then taint spans the next turn`() = runTest {
        // AV-09 same-batch regression, reversed order, under CAL-20 per-result taint: the
        // remember is ordered BEFORE the web_search and runs before any untrusted result
        // exists, so it saves; the web_search then runs and its untrusted result taints
        // the turn from that return on, so the NEXT turn's write is refused (and the one
        // after that is free again).
        val ports = FakePorts()
        val fixture = GoldenFixture(ports = ports)
        ports.memory.seedFact("m1", "Likes Shell")

        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
            toolCall("web_search", """{"query":"roadworks"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn1 = fixture.runner.run(TurnInput.voice("Remember the roadworks and check it."))
        turn1.assertStatus("remember", "saved")
        turn1.assertStatus("web_search", "results")
        assertTrue("the web call reached the backend after the save", ports.webSearch.requests.isNotEmpty())
        turn1.assertGuardTraced()
        assertTrue("the remember-first write saved before the web result returned", ports.memory.allFacts().any { "Roadworks" in it.text })
        assertEquals("one saved roadworks fact so far", 1, ports.memory.allFacts().count { "Roadworks" in it.text })

        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")
        val turn2 = fixture.runner.run(TurnInput.voice("Save the roadworks fact."))
        turn2.assertStatus("remember", "blocked_untrusted")
        assertEquals(
            "nothing more is saved in the turn after the untrusted result returned",
            1,
            ports.memory.allFacts().count { "Roadworks" in it.text },
        )

        // The third turn is free again. It remembers a distinct fact: re-remembering the
        // turn-1 A10 text would correctly return `duplicate` (RememberOutcome.Duplicate),
        // which would not prove the guard allows writes again.
        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A2","topic":"other"}""")
        }
        fixture.llm.enqueueText("Noted.")
        val turn3 = fixture.runner.run(TurnInput.voice("Remember the roadworks fact."))
        turn3.assertStatus("remember", "saved")
        assertTrue(ports.memory.allFacts().any { "Roadworks near the A2" in it.text })
        fixture.assertHistoryValid("S24 same-batch reversed order")
    }

    @Test
    fun `S25 ordered batch stops after the failed set_place and skips navigate`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("set_place", """{"name":"home","address":"Nowhere Lane 1"}""")
            toolCall("navigate", """{"to":"home"}""")
        }
        fixture.llm.enqueueText("I could not find that address. What is your home address?")

        val output = fixture.runner.run(TurnInput.voice("Save Nowhere Lane 1 as home and take me there"))

        val failed = output.assertStatus("set_place", "not_found")
        assertFalse(failed.ok)
        val skipped = output.assertStatus("navigate", "skipped")
        assertFalse(skipped.ok)
        assertNull("the failed save wrote no slot", fixture.ports.memory.slot("home"))
        assertTrue("the skipped navigate launched nothing", fixture.ports.routeLauncher.launches.isEmpty())
        assertEquals(
            "the model asks again after the ordered failure",
            "I could not find that address. What is your home address?",
            output.finalReply,
        )
        assertEquals(ListeningHint.QUESTION, output.listening)
        fixture.assertHistoryValid("S25")
    }

    @Test
    fun `S26 soft deadline forces the next round to answer with tool choice none`() = runTest {
        val clock = com.bydmate.app.assistant.testkit.FakeClock(startMs = 0L)
        val burning = fakeTool("place_details", schema = ToolSchema { string("query") }) {
            handler = { _, _ ->
                clock.advance(11_000L)
                ToolResult.ok(
                    GoldenBurnStatus.FOUND,
                    "place" to mapOf("ref" to "p1", "name" to "Albert Heijn Centraal Station"),
                )
            }
        }
        val timed = GoldenFixture(
            mono = clock,
            tools = realTools(FakePorts()).filter { it.name != "place_details" } + burning,
        )
        timed.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        timed.llm.enqueueText("Centraal is nearest and open until 23:00.")

        val output = timed.runner.run(TurnInput.voice("Find an Albert Heijn"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Centraal is nearest and open until 23:00.", output.finalReply)
        assertEquals(LlmToolChoice.Auto, timed.llm.requestAt(0).toolChoice)
        assertEquals(
            "the round after the soft deadline must force a final answer",
            LlmToolChoice.None,
            timed.llm.requestAt(1).toolChoice,
        )
        val roundTwoText = timed.llm.requestAt(1).messages.filterIsInstance<LlmMessage.User>()
            .joinToString("\n") { it.content }
        assertTrue("the time-up note rides as a user message: $roundTwoText", roundTwoText.contains(ContextAssembler.TIME_UP_NOTE))
    }

    @Test
    fun `S27 always-confirm calls turns a presented-ref call into a confirmation`() = runTest {
        val fixture = GoldenFixture(configureSettings = { it.setConfirmAllCalls(true) })
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        fixture.llm.enqueueText("Yes, until ten, six minutes away.")
        val lookup = fixture.runner.run(TurnInput.voice("Is the Albert Heijn on Damrak open?"))
        lookup.assertStatus("place_details", "found")
        fixture.store.current()!!.presentationLog.recordCard(
            com.bydmate.app.assistant.entities.EntityRef.of(
                com.bydmate.app.assistant.entities.EntityKind.PLACE, 1,
            ),
            turnId = lookup.turnId!!,
        )

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"p1"}""")
        }
        fixture.llm.enqueueText("Call Albert Heijn Damrak?")
        val turn2 = fixture.runner.run(TurnInput.voice("call them"))
        turn2.assertStatus("call", "needs_confirmation")
        turn2.assertGate("needs_confirmation")
        assertNull(turn2.pendingDial)
        assertEquals("Call Albert Heijn Damrak?", turn2.finalReply)
        fixture.markProposalsShown(turn2)

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"p1"}""")
        }
        val turn3 = fixture.runner.run(TurnInput.voice("yes"))
        turn3.assertStatus("call", "calling")
        assertTrue(turn3.startedCall)
        assertEquals("+31 20 555 0102", turn3.pendingDial!!.number)
        assertNull(turn3.finalReply)
        fixture.assertHistoryValid("S27")
    }

    @Test
    fun `S28 proactive memory off saves nothing unasked and saves when asked`() = runTest {
        val fixture = GoldenFixture(configureSettings = { it.setProactiveMemory(false) })
        fixture.llm.enqueueText("Noted.")

        val turn1 = fixture.runner.run(TurnInput.voice("My wife is Anna"))
        // The scripted round is text-only, so the discriminating evidence is the System[0]
        // on-request variant below plus the empty store: nothing was saved unasked.
        assertTrue(fixture.ports.memory.allFacts().isEmpty())
        val system0 = fixture.llm.requestAt(0).messages.filterIsInstance<LlmMessage.System>().first().content
        assertTrue(
            "System[0] carries the on-request memory variant: ${system0.take(400)}",
            system0.contains("Save to memory only when the driver asks explicitly to remember, note or save something"),
        )

        // `remember` is final-when-ok: the text in this response is the final reply, so no
        // second round is queued (an unconsumed script would fail verifyExhausted).
        fixture.llm.enqueue {
            text("Noted.")
            toolCall("remember", """{"text":"Wife: Anna","topic":"person"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("Remember that my wife is Anna"))
        turn2.assertStatus("remember", "saved")
        assertTrue(fixture.ports.memory.allFacts().any { "Anna" in it.text })
        fixture.assertHistoryValid("S28")
        fixture.llm.verifyExhausted()
    }

    @Test
    fun `S16 text spoken with forget-everything stays unspoken and nothing erases before confirmation`() = runTest {
        // A2 at golden level with the real forget tool: text in the same response as a
        // forget-all `needs_confirmation` must NOT be spoken and must NOT end the turn — the
        // driver hears only the question from the next round, and the store is untouched
        // until the confirmed "yes".
        val fixture = GoldenFixture()
        fixture.ports.memory.seedFact(
            id = "m3",
            topic = MemoryTopic.PREFERENCE,
            text = "Prefers Shell for fast charging",
            source = "I like Shell",
        )
        fixture.llm.enqueue {
            text("Forgetting everything now.")
            toolCall("forget", """{"all":true}""")
        }
        fixture.llm.enqueueText("Forget everything?")

        val turn1 = fixture.runner.run(TurnInput.voice("Forget everything"))
        turn1.assertStatus("forget", "needs_confirmation")
        turn1.assertGate("needs_confirmation")
        assertEquals("the model gets another round to ask", 2, fixture.llm.requestCount)
        assertEquals("Forget everything?", turn1.finalReply)
        assertTrue(
            "the too-early text is unspoken, was: ${turn1.trace.unspokenTexts}",
            turn1.trace.unspokenTexts.any { it.text == "Forgetting everything now." },
        )
        assertEquals(
            "nothing is erased before the driver confirms",
            listOf("m3"),
            fixture.ports.memory.factIds(),
        )
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("forget", """{"all":true}""")
        }
        fixture.llm.enqueueText("All forgotten.")
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("forget", "forgotten")
        assertTrue(fixture.ports.memory.allFacts().isEmpty())
        fixture.assertHistoryValid("S16 text plus forget-all")
    }

    @Test
    fun `migration with no legacy data and no saved places marks done once and invents nothing`() = runTest {
        // D1 golden angle for the no-legacy path: a fresh install (no legacy payload, no saved
        // Places at all) must run the startup migration exactly once — marker set, nothing
        // invented — and stay a no-op on the next startup. (The saved-places linking angles
        // live in MemoryStoreServiceTest.)
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val repository = PlaceRepository(FakePlaceDao(), mockk(relaxed = true))
        val store = MemoryStore(prefs, settings, repository, clock = { 0L })
        val migration = MemoryMigration(prefs, store, repository, clock = { 0L })

        assertFalse("nothing was added to the empty store", migration.migrateIfNeeded())
        assertTrue(prefs.getBoolean(MemoryMigration.KEY_MIGRATION_DONE, false))
        assertTrue("no facts invented", store.facts().isEmpty())
        assertNull("no home slot invented", store.placeSlot("home"))
        assertNull("no work slot invented", store.placeSlot("work"))

        assertFalse("the second startup adds nothing either", migration.migrateIfNeeded())
        assertTrue(store.facts().isEmpty())
    }

    @Test
    fun `S22 forced memory call in a detached turn is refused as not allowed`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Wife: Anna","topic":"person"}""")
        }
        fixture.llm.enqueueText("I cannot save that in an automation turn.")

        val result = fixture.engine.runDetached("remember that my wife is Anna")

        val completed = result as DetachedTurnResult.Completed
        val remembered = completed.output.assertStatus("remember", "not_allowed")
        assertFalse(remembered.ok)
        assertTrue(
            "the automation refusal writes nothing: ${fixture.ports.memory.allFacts()}",
            fixture.ports.memory.allFacts().isEmpty(),
        )
    }
}
