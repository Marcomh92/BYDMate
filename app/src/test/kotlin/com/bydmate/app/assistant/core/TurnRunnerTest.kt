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
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.ScriptedResponse
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.testkit.geminiProviderMetadata
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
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
@Suppress("LargeClass") // one suite per turn-lifecycle rule, sharing the RunnerFixture wiring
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
        assertEquals("+31 20 555 0140", output.pendingDial!!.number)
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
        val burning = com.bydmate.app.assistant.testkit.fakeTool(
            "place_details",
            schema = ToolSchema { string("query") },
        ) {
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
        val burning = com.bydmate.app.assistant.testkit.fakeTool(
            "place_details",
            schema = ToolSchema { string("query") },
        ) {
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
        // One fresh session id per detached run, stable across its rounds: the OpenCode Go
        // session header and OpenRouter sticky routing follow the run, never the live
        // conversation id.
        val detachedSessionIds = fixture.llm.requests.map { it.request.sessionId }
        assertTrue("expected 2 rounds, got $detachedSessionIds", detachedSessionIds.size == 2)
        assertTrue(
            "session id must be a fresh UUID, got $detachedSessionIds",
            detachedSessionIds.all { !it.isNullOrBlank() && runCatching { java.util.UUID.fromString(it) }.isSuccess },
        )
        assertEquals("one session id across the run's rounds", 1, detachedSessionIds.toSet().size)
    }

    @Test
    fun `two detached runs get different session ids`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueueText("One.")
        fixture.llm.enqueueText("Two.")

        fixture.engine.runDetached("First?")
        fixture.engine.runDetached("Second?")

        val sessionIds = fixture.llm.requests.map { it.request.sessionId }
        assertEquals(2, sessionIds.size)
        assertTrue(sessionIds.all { !it.isNullOrBlank() })
        assertEquals("each run mints its own id", 2, sessionIds.toSet().size)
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
            schema = ToolSchema { string("query") },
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

    // --- A1: provider arguments, truncation and HTTP diagnostics (follow-up) -------

    @Test
    fun `truncated provider arguments execute as invalid_args and history resends an empty object`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        // Truncated JSON: the object never closes.
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"""")
        }
        fixture.llm.enqueueText("I could not check that.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("invalid_args", output.toolOutcomes.single().status)
        assertFalse("malformed arguments never reach the tool", output.toolOutcomes.single().ok)
        assertTrue("the place port was never called", ports.places.searchRequests.isEmpty())
        // The next round re-sends the assistant call with normalized arguments and the
        // paired invalid_args result carrying the not-valid-JSON hint.
        val resent = fixture.llm.requestAt(1).messages
        val resentCall = resent.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }.toolCalls.single()
        assertEquals("history carries {} instead of the raw malformed arguments", "{}", resentCall.arguments)
        val toolResult = resent.filterIsInstance<LlmMessage.Tool>().single()
        assertTrue(toolResult.content.contains("\"status\":\"invalid_args\""))
        assertTrue(
            "the hint says the arguments were not valid JSON: ${toolResult.content}",
            toolResult.content.contains("arguments were not valid JSON"),
        )
        // The raw provider arguments survive only in the trace.
        assertTrue(
            "trace keeps the raw arguments: ${output.trace.toolCalls}",
            output.trace.toolCalls.any { it.args.contains("Jumbo") },
        )
        val committed = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }
        assertEquals("committed history is normalized too", "{}", committed.toolCalls.single().arguments)
    }

    @Test
    fun `blank and trailing-garbage provider arguments normalize to an empty object`() = runTest {
        // Blank arguments used to mean {}; trailing garbage used to parse leniently.
        // Both are invalid now and must resend as {} with an invalid_args result.
        for (rawArgs in listOf("", "   ", """{"query":"Jumbo"} xyz""", """{"query":"Jumbo"}{}""")) {
            val ports = FakePorts()
            val fixture = fixture(ports)
            fixture.llm.enqueue {
                toolCall("place_details", rawArgs)
            }
            fixture.llm.enqueueText("I could not check that.")

            val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

            assertEquals("args <$rawArgs> status", "invalid_args", output.toolOutcomes.single().status)
            assertTrue("args <$rawArgs> never reach the tool", ports.places.searchRequests.isEmpty())
            val resentCall = fixture.llm.requestAt(1).messages.filterIsInstance<LlmMessage.Assistant>()
                .first { it.toolCalls.isNotEmpty() }.toolCalls.single()
            assertEquals("args <$rawArgs> history", "{}", resentCall.arguments)
        }
    }

    @Test
    fun `valid provider arguments canonicalize in history and execute normally`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            toolCall("place_details", """{ "query" : "Jumbo" }""")
        }
        fixture.llm.enqueueText("Jumbo Centrum is open until 21:00.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals("found", output.toolOutcomes.single().status)
        assertEquals(1, ports.places.searchRequests.size)
        val resentCall = fixture.llm.requestAt(1).messages.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }.toolCalls.single()
        assertEquals(
            "history carries the canonical compact serialization, not the raw spaced text",
            """{"query":"Jumbo"}""",
            resentCall.arguments,
        )
        val committed = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }
        assertEquals("""{"query":"Jumbo"}""", committed.toolCalls.single().arguments)
    }

    @Test
    fun `blank provider arguments on a tool without required parameters execute as empty object`() = runTest {
        // Round-3 contrast to the place_details blank case above (required query):
        // blank arguments count as {} when nothing is required, so the call runs.
        val tool = fakeTool("ping_read")
        val fixture = RunnerFixture(listOf(tool))
        fixture.llm.enqueue {
            toolCall("ping_read", "")
        }
        fixture.llm.enqueueText("Pong.")

        val output = fixture.runner.run(TurnInput.voice("Ping?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("found", output.toolOutcomes.single().status)
        assertEquals("blank arguments reach the handler", 1, tool.executionCount)
        val committed = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }
        assertEquals("history carries the normalized empty object", "{}", committed.toolCalls.single().arguments)
    }

    // --- C1: forced-final round (soft deadline, tool_choice none) ------------------

    @Test
    fun `forced final round executes no call pairs cancelled results and speaks the text`() = runTest {
        val ports = FakePorts()
        val mono = com.bydmate.app.assistant.testkit.FakeClock()
        val burning = com.bydmate.app.assistant.testkit.fakeTool(
            "place_details",
            schema = ToolSchema { string("query") },
        ) {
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
        // Forced-final round: the model still emits a call despite tool_choice none.
        fixture.llm.enqueue {
            text("Centraal is nearest and open until 23:00.")
            toolCall("place_details", """{"query":"Second"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Centraal is nearest and open until 23:00.", output.finalReply)
        assertEquals(LlmToolChoice.None, fixture.llm.requestAt(1).toolChoice)
        assertEquals(listOf("found", "cancelled"), output.toolOutcomes.map { it.status })
        assertEquals("the forced-final call is never executed", 1, burning.executionCount)
        val toolResults = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>()
        assertEquals("paired results for both calls", 2, toolResults.size)
        assertTrue(toolResults[1].content.contains("\"status\":\"cancelled\""))
        assertEquals("the cancelled call keeps its id pairing", "call_1", toolResults[1].toolCallId)
    }

    @Test
    fun `forced final round with blank text fails as timeout and executes no call`() = runTest {
        val mono = com.bydmate.app.assistant.testkit.FakeClock()
        val burning = com.bydmate.app.assistant.testkit.fakeTool(
            "place_details",
            schema = ToolSchema { string("query") },
        ) {
            handler = { _, _ ->
                mono.advance(11_000L)
                com.bydmate.app.assistant.tools.ToolResult.ok(
                    BurnStatus.FOUND,
                    "place" to mapOf("ref" to "p1", "name" to "Albert Heijn Centraal Station"),
                )
            }
        }
        val fixture = RunnerFixture(listOf(burning), mono = mono)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueue {
            text("   ")
            toolCall("place_details", """{"query":"Second"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.TIMEOUT, output.failure)
        assertNull(output.finalReply)
        assertEquals(listOf("found", "cancelled"), output.toolOutcomes.map { it.status })
        assertEquals("the forced-final call is never executed", 1, burning.executionCount)
        val toolResults = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>()
        assertEquals(2, toolResults.size)
        assertTrue(toolResults[1].content.contains("\"status\":\"cancelled\""))
    }

    // --- C2: blank-name tool call is dropped ---------------------------------------

    @Test
    fun `blank-name tool call is dropped and the round is treated as text-only`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            text("Just an answer.")
            toolCall("call_1", "", """{}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Anything?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Just an answer.", output.finalReply)
        assertTrue("no tool outcome for a dropped call", output.toolOutcomes.isEmpty())
        assertEquals("a text-only round takes no extra round", 1, fixture.llm.requestCount)
        val history = fixture.store.current()!!.history
        assertTrue(
            "history carries no tool calls for the blank name",
            history.filterIsInstance<LlmMessage.Assistant>().none { it.toolCalls.isNotEmpty() },
        )
        assertTrue("no paired tool result is committed", history.filterIsInstance<LlmMessage.Tool>().isEmpty())
    }

    @Test
    fun `whitespace-name tool call with no text is an empty reply`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("call_1", "   ", """{}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Anything?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.EMPTY_REPLY, output.failure)
        assertTrue(output.toolOutcomes.isEmpty())
        assertTrue(
            fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>().isEmpty(),
        )
    }

    @Test
    fun `length finish with tool calls executes none and retries with the cut-off note`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            text("Let me look that up for you.")
            toolCall("place_details", """{"query":"Jumbo"}""")
            finishReason("length")
        }
        fixture.llm.enqueueText("Jumbo Centrum is open until 21:00.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Jumbo Centrum is open until 21:00.", output.finalReply)
        assertEquals(listOf("truncated"), output.toolOutcomes.map { it.status })
        assertTrue("a cut-off call is never executed", ports.places.searchRequests.isEmpty())
        assertTrue(
            "the lead-in text of the cut-off round is unspoken",
            output.trace.unspokenTexts.any { it.text == "Let me look that up for you." },
        )
        // The next round carries the paired truncated result and the cut-off note.
        val resent = fixture.llm.requestAt(1).messages
        val toolResult = resent.filterIsInstance<LlmMessage.Tool>().single()
        assertTrue(toolResult.content.contains("\"status\":\"truncated\""))
        assertTrue(toolResult.content.contains("cut off"))
        assertTrue(
            "the cut-off note rides as its own user message",
            resent.filterIsInstance<LlmMessage.User>().any { it.content == ContextAssembler.TRUNCATED_OUTPUT_NOTE },
        )
        assertEquals(
            "<note>your output was cut off; be brief.</note>",
            ContextAssembler.TRUNCATED_OUTPUT_NOTE,
        )
    }

    @Test
    fun `length finish with malformed arguments pairs an invalid_args result`() = runTest {
        val ports = FakePorts()
        val fixture = fixture(ports)
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Jumbo"""")
            finishReason("length")
        }
        fixture.llm.enqueueText("I could not check that.")

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(listOf("invalid_args"), output.toolOutcomes.map { it.status })
        assertTrue(ports.places.searchRequests.isEmpty())
        val resentCall = fixture.llm.requestAt(1).messages.filterIsInstance<LlmMessage.Assistant>()
            .first { it.toolCalls.isNotEmpty() }.toolCalls.single()
        assertEquals("{}", resentCall.arguments)
    }

    @Test
    fun `http failure body is redacted and truncated in the round trace`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueueError(
            LlmError.Http(
                400,
                // Secrets first, padding second: truncation alone cannot remove them,
                // so only the redaction rules can make these assertions pass.
                body = "sk-live-secret-123456 Bearer abcdefghij ${"x".repeat(400)}",
            ),
        )

        val output = fixture.runner.run(TurnInput.voice("Anything?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertEquals(AssistantFailure.BAD_REQUEST, output.failure)
        val round = output.trace.rounds.single()
        val body = round.httpBody
        assertNotNull("the round trace carries the redacted body", body)
        assertFalse("bearer tokens never reach the trace", body!!.contains("abcdefghij"))
        assertFalse("api keys never reach the trace", body.contains("sk-live"))
        assertTrue("the body is truncated to the 240 char bound: ${body.length}", body.length <= 240)
        assertTrue(output.trace.dump().contains("httpBody="))
        assertFalse(output.trace.dump().contains("sk-live"))
    }

    // --- A2: non-terminal results never end the turn -------------------------------

    private enum class FinalPendingStatus {
        NEEDS_CONFIRMATION, CHOOSE_NUMBER, MULTIPLE, BLOCKED_UNTRUSTED, BLOCKED_ANYTHING,
        NEEDS_FINAL_DESTINATION,
    }

    @Test
    fun `non-terminal final-when-ok results never end the turn even when endsTurn is set`() = runTest {
        val expectedWire = mapOf(
            FinalPendingStatus.NEEDS_CONFIRMATION to "needs_confirmation",
            FinalPendingStatus.CHOOSE_NUMBER to "choose_number",
            FinalPendingStatus.MULTIPLE to "multiple",
            FinalPendingStatus.BLOCKED_UNTRUSTED to "blocked_untrusted",
            // An arbitrary blocked_* status pins the prefix branch, not one constant.
            FinalPendingStatus.BLOCKED_ANYTHING to "blocked_anything",
            // D2.6: the model must get another round to ask for the final destination.
            FinalPendingStatus.NEEDS_FINAL_DESTINATION to "needs_final_destination",
        )
        for ((status, wire) in expectedWire) {
            val tool = fakeTool(
                "final_card",
                policy = ToolPolicy(ToolRisk.UI, finalWhenOk = true),
            ) {
                handler = { _, _ -> ToolResult.ok(status, endsTurn = true, hint = "Ask first.") }
            }
            val fixture = RunnerFixture(listOf(tool))
            fixture.llm.enqueue {
                text("Jumbo, calling now.")
                toolCall("final_card", """{}""")
            }
            fixture.llm.enqueueText("What would you like?")

            val output = fixture.runner.run(TurnInput.voice("Call the Jumbo."))

            assertEquals("$wire: the model gets another round", 2, fixture.llm.requestCount)
            val round2Tool = fixture.llm.requestAt(1).messages.filterIsInstance<LlmMessage.Tool>().single()
            assertTrue("$wire: the next round carries the result hint", round2Tool.content.contains("Ask first."))
            assertEquals("$wire: the reply comes from the next round", "What would you like?", output.finalReply)
            assertEquals(wire, output.toolOutcomes.single().status)
            assertTrue(
                "$wire: text spoken too soon in the tool round stays unspoken",
                output.trace.unspokenTexts.any { it.text == "Jumbo, calling now." },
            )
            assertNull("$wire: no call was started", output.pendingDial)
        }
    }

    private enum class FinalDoneStatus { STAGED }

    @Test
    fun `terminal final-when-ok result still ends the turn in the same round`() = runTest {
        val tool = fakeTool(
            "final_card",
            policy = ToolPolicy(ToolRisk.UI, finalWhenOk = true),
        ) {
            handler = { _, _ -> ToolResult.ok(FinalDoneStatus.STAGED, endsTurn = true) }
        }
        val fixture = RunnerFixture(listOf(tool))
        fixture.llm.enqueue {
            text("Jumbo Centrum, open until 21:00.")
            toolCall("final_card", """{}""")
        }

        val output = fixture.runner.run(TurnInput.voice("Is the Jumbo open?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("terminal results keep the fast finish", 1, fixture.llm.requestCount)
        assertEquals("Jumbo Centrum, open until 21:00.", output.finalReply)
    }

    // --- spoken=false partial commits (cancelled and failed turns) -----------------

    @Test
    fun `failed round commits its partial text unspoken so digests drop it`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueueError(
            LlmError.Network(),
            partialDeltas = listOf("Partial answer"),
            afterDeltas = 1,
        )

        val output = fixture.runner.run(TurnInput.voice("Anything?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        val history = fixture.store.current()!!.history
        val partial = history.filterIsInstance<LlmMessage.Assistant>().single { it.content == "Partial answer" }
        assertFalse("a failed turn's partial text was never spoken", partial.spoken)
        assertNull("earlier-today never surfaces the partial", Compactor().lastExchange(history))
        assertFalse(Compactor().digest(fixture.store.current()!!).contains("Partial answer"))
    }

    @Test
    fun `cancelled round commits its streamed partial unspoken`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            text("Draft reply")
            holdBeforeFinish()
        }
        val job = async { fixture.runner.run(TurnInput.voice("Anything?")) }
        testScheduler.runCurrent()
        job.cancel()
        runCatching { job.await() }

        val history = fixture.store.current()!!.history
        val partial = history.filterIsInstance<LlmMessage.Assistant>().single { it.content == "Draft reply" }
        assertFalse("a cancelled turn's partial text was never spoken", partial.spoken)
        assertNull(Compactor().lastExchange(history))
    }

    // --- A3: harness battery default card ------------------------------------------

    /**
     * A copy of the fixture's runner with a live context injected: `RunnerFixture`
     * wires no live context (empty), and the live-only battery-card rule takes the
     * charge/range only from there — never from the vehicle_status tool readings.
     */
    private fun RunnerFixture.runnerWithLive(batteryPercent: Int?, rangeKm: Int?): TurnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = executor,
        settings = settings,
        liveContext = LiveContextProvider { LiveContext(batteryPercent = batteryPercent, rangeKm = rangeKm) },
        clock = { mono.nowMs() },
        wallClock = { wall.nowMs() },
    )

    @Test
    fun `vehicle battery answer with no agent card gets the harness battery card`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("vehicle_status", """{"topics":["battery"]}""")
        }
        fixture.llm.enqueueText("Battery is at 78 percent.")

        val output = fixture.runnerWithLive(batteryPercent = 78, rangeKm = 312)
            .run(TurnInput.voice("How is the battery?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val show = output.surfaces.single() as SurfaceRequest.Show
        assertTrue("the battery card is a default surface", show.isDefault)
        val card = show.card as InfoCard
        assertEquals("Battery", card.title)
        assertEquals("Charge", card.metrics[0].label)
        assertEquals("78", card.metrics[0].value)
        assertEquals("%", card.metrics[0].unit)
        assertEquals("Range", card.metrics[1].label)
        assertEquals("312", card.metrics[1].value)
        assertEquals("km", card.metrics[1].unit)
        assertEquals("Find charger", card.buttons.single().label)
        assertEquals("Find a charger", card.buttons.single().say)
    }

    @Test
    fun `vehicle battery answer gets no harness card when both live values are null`() = runTest {
        // Live-only rule (round 3): the vehicle_status tool result carries 78/312
        // readings, but with no live battery/range the harness card must not fall
        // back to them — the reply is spoken with no card at all.
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("vehicle_status", """{"topics":["battery"]}""")
        }
        fixture.llm.enqueueText("Battery is at 78 percent.")

        val output = fixture.runner.run(TurnInput.voice("How is the battery?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Battery is at 78 percent.", output.finalReply)
        assertTrue("no live values, no harness battery card", output.surfaces.isEmpty())
    }

    @Test
    fun `agent composed info card wins over the harness battery card`() = runTest {
        val fixture = fixture()
        fixture.llm.enqueue {
            toolCall("vehicle_status", """{"topics":["battery"]}""")
        }
        fixture.llm.enqueue {
            text("Battery is at 78 percent.")
            toolCall(
                "show_info",
                """{"title":"My battery card","metrics":[{"label":"Charge","value":"78","unit":"%"}],""" +
                    """"buttons":[{"label":"Find charger","say":"Find a charger"}]}""",
            )
        }

        val output = fixture.runner.run(TurnInput.voice("How is the battery?"))

        val show = output.surfaces.single() as SurfaceRequest.Show
        assertFalse("an agent card is not a default surface", show.isDefault)
        assertEquals("My battery card", (show.card as InfoCard).title)
    }
}
