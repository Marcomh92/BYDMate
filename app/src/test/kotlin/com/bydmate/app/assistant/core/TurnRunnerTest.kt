package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmProviderMetadata
import com.bydmate.app.assistant.llm.LlmRoute
import com.bydmate.app.assistant.llm.LlmStripPolicy
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.ScriptedResponse
import com.bydmate.app.assistant.testkit.geminiProviderMetadata
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TurnRunner lifecycle against ScriptedLlm and the shared fakes (Section 4.3, P1-U5). */
class TurnRunnerTest {

    private fun fixture(ports: FakePorts = FakePorts(), llm: ScriptedLlm = ScriptedLlm()): RunnerFixture =
        RunnerFixture(realTools(ports), llm = llm)

    @Test
    fun `final-when-ok card reply completes without another round`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"}""")
        }
        fixture.llm.enqueue {
            text("Jumbo Centrum, open until 21:00.")
            toolCall("show_card", """{"ref":"p1"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Jumbo Centrum, open until 21:00.", output.finalReply)
        assertEquals("the card ends the turn; no third round", 2, fixture.llm.requestCount)
        assertEquals(1, output.surfaces.size)
        val surface = output.surfaces.single() as SurfaceRequest.Show
        assertEquals(SurfaceAnchor.FINAL_REPLY, surface.anchor)
        assertFalse(surface.isDefault)
        assertTrue(fixture.llm.lastRequest().messages.any { it is LlmMessage.Tool })
    }

    @Test
    fun `default card shows the found place when the agent shows nothing`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"}""")
        }
        fixture.llm.enqueueText("Jumbo Centrum is open until 21:00.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val surface = output.surfaces.single()
        assertTrue(surface is SurfaceRequest.Show)
        assertTrue((surface as SurfaceRequest.Show).isDefault)
        assertEquals(SurfaceAnchor.FINAL_REPLY, surface.anchor)
    }

    @Test
    fun `lead-in text before a non-final tool is recorded unspoken`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            text("Let me check that for you.")
            toolCall("place_details", """{"query":"Jumbo"}""")
        }
        fixture.llm.enqueueText("Jumbo Centrum is open until 21:00.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals("Jumbo Centrum is open until 21:00.", output.finalReply)
        assertTrue(
            "lead-in must be recorded unspoken in the trace",
            output.trace.unspokenTexts.any { it.text == "Let me check that for you." },
        )
    }

    @Test
    fun `started call ends the turn with pendingDial and no final reply`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        // Turn 1: look up the place and name it in the reply.
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"}""")
        }
        fixture.llm.enqueueText("Jumbo Centrum is open until 21:00.")
        fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))
        // Stage (P2) records the presentation when the reply plays; simulate that recording
        // here so the gate sees the target presented in the earlier completed turn.
        fixture.store.current()!!.presentationLog.recordCard(
            com.bydmate.app.assistant.entities.EntityRef.of(
                com.bydmate.app.assistant.entities.EntityKind.PLACE, 1,
            ),
            turnId = 1L,
        )
        // Turn 2: call the presented place.
        fixture.llm.enqueue {
            toolCall("call", """{"ref":"p1"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Call them."))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertTrue(output.startedCall)
        assertTrue("a started call ends the turn; the model stays silent", output.endsTurn)
        assertNull(output.finalReply)
        assertNotNull("pendingDial carries the dial after the announcement", output.pendingDial)
        assertEquals("+31205550140", output.pendingDial!!.number)
        assertEquals("Jumbo Centrum", output.callAnnouncement?.name)
        assertEquals(ListeningHint.CLOSE_AFTER_SPEECH, output.listening)
        assertEquals("calling", output.toolOutcomes.single().status)
        assertTrue("the harness dials, never the tool round", ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `call by name needs confirmation and surfaces the proposal`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Albert Heijn Damrak","kind":"place"}""")
        }
        fixture.llm.enqueueText("Call Albert Heijn Damrak?")

        val output = fixture.runner.run(TurnInput.voice("Call Albert Heijn Damrak."))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Call Albert Heijn Damrak?", output.finalReply)
        assertEquals(ListeningHint.QUESTION, output.listening)
        assertEquals("needs_confirmation", output.toolOutcomes.single().status)
        assertEquals(1, output.confirmationProposals.size)
        assertTrue("no card surface until the Stage shows the confirmation", output.surfaces.isEmpty())
        assertNull(output.pendingDial)
    }

    @Test
    fun `metadata rides on committed text-only replies`() = runTest {
        val route = LlmRoute("openrouter", "scripted-model")
        val llm = ScriptedLlm(route = route)
        val fixture = fixture(llm = llm)
        val metadata = LlmProviderMetadata(
            route = route,
            messageFields = JSONObject().put("reasoning_details", org.json.JSONArray().put(JSONObject().put("text", "thinking"))),
        )
        llm.enqueue(
            ScriptedResponse(
                textDeltas = listOf("All good."),
                metadata = metadata,
            ),
        )

        val output = fixture.runner.run(TurnInput.voice("Everything fine?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val assistant = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("All good.", assistant.content)
        assertNotNull("provider metadata is kept verbatim per message", assistant.metadata)
        assertEquals(route, assistant.metadata!!.route)
    }

    @Test
    fun `strip on commit removes metadata only for flagged routes`() = runTest {
        val route = LlmRoute("google", "gemini-3.5-flash-lite")
        val llm = ScriptedLlm(
            route = route,
            stripPolicy = LlmStripPolicy { candidate -> candidate.connectionId == "google" },
        )
        val fixture = fixture(llm = llm)
        llm.enqueue(
            ScriptedResponse(
                textDeltas = listOf("All good."),
                metadata = geminiProviderMetadata(route, "call_1" to "sig"),
            ),
        )

        fixture.runner.run(TurnInput.voice("Everything fine?"))

        val assistant = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>().last()
        assertNull("flagged route metadata is stripped at commit", assistant.metadata)
    }

    @Test
    fun `surfaces are empty and pendingDial null for cancelled and failed turns`() = runTest {
        val ports = FakePorts()
        ports.places.searchDelayMs = 60_000L
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        val job = async { fixture.runner.run(TurnInput.voice("Find an Albert Heijn.")) }
        testScheduler.runCurrent()
        job.cancel()
        // A cancelled job discards its result (await throws JobCancellationException); the
        // AV-07 commit is observable in the conversation history instead.
        runCatching { job.await() }
        val committed = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>()
        assertEquals(1, committed.size)
        assertTrue(
            "Unexecuted call must be committed as cancelled: $committed",
            committed.single().content.contains("\"status\":\"cancelled\""),
        )
        assertTrue(
            "no proposal may stay open after a cancelled turn",
            fixture.store.current()!!.gate.proposals().none { it.isOpen },
        )

        val failing = fixture()
        failing.llm.enqueueError(LlmError.Network())
        val failed = failing.runner.run(TurnInput.voice("Anything?"))
        assertEquals(TurnOutcome.FAILED, failed.outcome)
        assertTrue(failed.surfaces.isEmpty())
        assertNull(failed.pendingDial)
        assertNotNull(failed.failure)
    }

    private enum class BurnStatus { FOUND }

    @Test
    fun `soft deadline forces a final round with tool choice none and the note`() = runTest {
        val ports = FakePorts()
        val mono = com.bydmate.app.assistant.testkit.FakeClock()
        // A place_details stand-in that burns the whole soft budget on the turn clock.
        val burning = com.bydmate.app.assistant.testkit.fakeTool("place_details") {
            handler = { _, _ ->
                mono.advance(11_000L)
                com.bydmate.app.assistant.tools.ToolResult.ok(
                    BurnStatus.FOUND,
                    "place" to mapOf("ref" to "p1", "name" to "Albert Heijn Centraal Station"),
                )
            }
        }
        val tools = realTools(ports).filter { it.name != "place_details" } + burning
        val fixture = RunnerFixture(tools, mono = mono)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueText("Centraal is nearest and open until 23:00.")

        val output = fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals(LlmToolChoice.Auto, fixture.llm.requestAt(0).toolChoice)
        assertEquals(
            "the round after the soft deadline must force a final answer",
            LlmToolChoice.None,
            fixture.llm.requestAt(1).toolChoice,
        )
        val roundTwoText = fixture.llm.requestAt(1).messages.filterIsInstance<LlmMessage.User>()
            .joinToString("\n") { it.content }
        assertTrue(
            "the time-up note rides as a user message: $roundTwoText",
            roundTwoText.contains(ContextAssembler.TIME_UP_NOTE),
        )
    }

    @Test
    fun `hard deadline fails the turn with empty surfaces`() = runTest {
        val ports = FakePorts()
        val mono = com.bydmate.app.assistant.testkit.FakeClock()
        // A place_details stand-in that burns past the 20 s hard deadline on the turn clock.
        val burning = com.bydmate.app.assistant.testkit.fakeTool("place_details") {
            handler = { _, _ ->
                mono.advance(21_000L)
                com.bydmate.app.assistant.tools.ToolResult.ok(
                    BurnStatus.FOUND,
                    "place" to mapOf("ref" to "p1", "name" to "Albert Heijn Centraal Station"),
                )
            }
        }
        val tools = realTools(ports).filter { it.name != "place_details" } + burning
        val fixture = RunnerFixture(tools, mono = mono)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueText("never reached")

        val output = fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.HARD_DEADLINE, output.failure)
        assertNull(output.finalReply)
        assertNull(output.pendingDial)
        assertTrue("failed turns carry no surfaces", output.surfaces.isEmpty())
        assertEquals("found", output.toolOutcomes.single().status)
    }

    @Test
    fun `loop guard ends the turn as loop detected after two strikes`() = runTest {
        val fixture = fixture()
        repeat(4) {
            fixture.llm.enqueue {
                toolCall("get_weather", """{}""")
            }
        }
        fixture.llm.enqueueText("Weather in Amsterdam is clear, 18 degrees.")

        val output = fixture.runner.run(TurnInput.voice("Weather?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.LOOP_DETECTED, output.failure)
        assertEquals(
            listOf("found", "found", "repeated_call", "repeated_call"),
            output.toolOutcomes.map { it.status },
        )
    }

    @Test
    fun `round limit without progress fails as too many tool rounds`() = runTest {
        val fixture = fixture()
        // Eight advancing rounds: each names a different query, so the loop guard stays quiet.
        for (round in 1..8) {
            fixture.llm.enqueue {
                toolCall("place_details", """{"query":"Albert Heijn $round"}""")
            }
        }
        fixture.llm.enqueueText("never reached")

        val output = fixture.runner.run(TurnInput.voice("Find all of them."))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.TOO_MANY_TOOL_ROUNDS, output.failure)
        assertTrue(output.surfaces.isEmpty())
    }

    @Test
    fun `detached automation turn sees only allowed tools and no surfaces`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("get_weather", """{}""")
        }
        fixture.llm.enqueueText("Clear and 18 degrees.")

        val result = fixture.engine.runDetached("What is the weather?")

        val completed = result as DetachedTurnResult.Completed
        assertEquals(TurnOutcome.COMPLETED, completed.output.outcome)
        assertTrue(completed.output.surfaces.isEmpty())
        assertNull(completed.output.cardStager)
        assertNull(completed.output.capabilityScope)
        assertNull(completed.output.pendingDial)
        val advertised = fixture.llm.lastRequest().toolNames
        assertTrue("weather is allowed in automation", "get_weather" in advertised)
        assertFalse("call must never be advertised in automation", "call" in advertised)
        assertFalse("card tools must never be advertised in automation", "show_card" in advertised)
        assertFalse("memory tools must never be advertised in automation", "remember" in advertised)
        assertNull(fixture.llm.lastRequest().request.sessionId)
    }

    @Test
    fun `detached turn reports busy while a live turn runs`() = runTest {
        val ports = FakePorts()
        ports.places.searchDelayMs = 60_000L
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        val job = async { fixture.engine.startTurn(TurnInput.voice("Find an Albert Heijn.")) }
        testScheduler.runCurrent()

        val busy = fixture.engine.runDetached("What is the weather?")
        assertTrue("detached must report Busy during a live turn", busy is DetachedTurnResult.Busy)

        job.cancel()
        runCatching { job.await() }
    }

    @Test
    fun `engine rejects automation through startTurn`() = runTest {
        val fixture = fixture()
        var caught: IllegalArgumentException? = null
        try {
            fixture.engine.startTurn(TurnInput.automation("ping"))
        } catch (e: IllegalArgumentException) {
            caught = e
        }
        assertNotNull("engine must reject automation prompts on startTurn", caught)
    }

    @Test
    fun `question replies keep listening open and statements use the follow up hint`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueueText("Centraal, Damrak or Rokin?")
        val question = fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))
        assertEquals(ListeningHint.QUESTION, question.listening)

        fixture.llm.enqueueText("Centraal is open until 23:00.")
        val statement = fixture.runner.run(TurnInput.voice("the one at the station"))
        assertEquals(ListeningHint.STATEMENT, statement.listening)
    }

    private enum class WebStatus { RESULTS }

    @Test
    fun `untrusted web result blocks the memory write in the next round`() = runTest {
        val ports = FakePorts()
        ports.memory.seedFact("m1", "Likes Shell")
        val webSearch = com.bydmate.app.assistant.testkit.fakeTool(
            "web_search",
            policy = com.bydmate.app.assistant.tools.ToolPolicy(
                com.bydmate.app.assistant.tools.ToolRisk.READ,
                untrustedOutput = true,
            ),
        ) {
            handler = { _, _ ->
                com.bydmate.app.assistant.tools.ToolResult.ok(
                    WebStatus.RESULTS,
                    "untrusted" to true,
                    "results" to listOf(mapOf("title" to "Roadworks", "source" to "rijkswaterstaat.nl")),
                )
            }
        }
        val fixture = RunnerFixture(realTools(ports).filterNot { it.name == "web_search" } + webSearch)
        fixture.llm.enqueue {
            toolCall("web_search", """{"query":"roadworks"}""")
        }
        fixture.llm.enqueue {
            toolCall("remember", """{"text":"Roadworks near the A10","topic":"other"}""")
        }
        fixture.llm.enqueueText("I cannot save that right now.")

        val output = fixture.runner.run(TurnInput.voice("Check the roadworks and remember it."))

        assertEquals(
            "blocked_untrusted",
            output.toolOutcomes.first { it.name == "remember" }.status,
        )
        assertEquals("the poisoned fact was never written", listOf("m1"), ports.memory.factIds())
    }
}
