package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmEvent
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmRequest
import com.bydmate.app.assistant.llm.LlmRoute
import com.bydmate.app.assistant.llm.LlmStripPolicy
import com.bydmate.app.assistant.llm.LlmTimeoutStage
import com.bydmate.app.assistant.llm.LlmTool
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.llm.LlmUsage
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolClock
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Smoke tests of the P1-T0 kit itself: each fake is driven the way P1-T1/P1-T2 tests will drive
 * it, so a broken kit fails here instead of inside an unrelated production-unit test.
 *
 * Logic verified: virtual-clock movement and its guard rails; scripted streaming (text, tool
 * calls, usage, Gemini/OpenRouter metadata, typed errors, holds, cancellation, exhaustion);
 * request recording; speech-sink manual and scheduled event order; fake screen visibility,
 * ordinals and event draining; and a real executor run over a kit-built registry.
 * Bugs documented: none. Fakes updated: this is the kit. Review status: compile + run in SOLO.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TestKitTest {

    // --- FakeClock ---

    @Test
    fun `fakeClock advance moves nowMs and rejects backward movement except explicit set`() {
        val clock = FakeClock()
        clock.advance(1_500L)
        assertEquals(1_500L, clock.nowMs())
        assertThrows(IllegalArgumentException::class.java) { clock.advance(-1L) }
        assertThrows(IllegalArgumentException::class.java) { clock.advanceTo(1_000L) }
        clock.advanceTo(2_000L)
        assertEquals(2_000L, clock.now())
        clock.setNowMs(500L)
        assertEquals(500L, clock.nowMs())
        clock.reset()
        assertEquals(0L, clock.nowMs())
    }

    @Test
    fun `fakeClock serves both ToolClock and function-clock call sites`() {
        val clock = FakeClock.wall()
        val asToolClock: ToolClock = clock
        val asLambda: () -> Long = clock::nowMs
        clock.advance(10L)
        assertEquals(FakeClock.DEFAULT_WALL_EPOCH_MS + 10L, asToolClock.nowMs())
        assertEquals(FakeClock.DEFAULT_WALL_EPOCH_MS + 10L, asLambda())
    }

    // --- ScriptedLlm ---

    @Test
    fun `scriptedLlm streams text deltas usage and finish in order`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueText("Hel", "lo", usage = LlmUsage(promptTokens = 11, completionTokens = 3, cachedTokens = 5))

        val events = llm.stream(request()).toList()

        assertEquals(
            listOf<LlmEvent>(
                LlmEvent.TextDelta("Hel"),
                LlmEvent.TextDelta("lo"),
                LlmEvent.Usage(LlmUsage(11, 3, 5)),
                LlmEvent.Finish("stop", null),
            ),
            events,
        )
    }

    @Test
    fun `scriptedLlm streams tool calls with gemini and openrouter metadata`() = runTest {
        val route = LlmRoute("openrouter", "google/gemini-test")
        val llm = ScriptedLlm(route)
        llm.enqueue {
            text("Looking it up")
            toolCall("call-1", "place_details", """{"query":"cafe"}""")
            toolCall("call-2", "find_chargers", "{}")
            usage(20, 8)
            geminiThoughtSignature("call-1", "sig-1")
            openRouterReasoningDetails("""[{"type":"reasoning.text","text":"thinking"}]""")
        }

        val events = llm.stream(request()).toList()
        val finish = events.filterIsInstance<LlmEvent.Finish>().single()
        val toolCalls = events.filterIsInstance<LlmEvent.ToolCallsComplete>().single().toolCalls
        val metadata = finish.metadata

        assertEquals("tool_calls", finish.finishReason)
        assertEquals(listOf("call-1", "call-2"), toolCalls.map { it.id })
        assertNotNull(metadata)
        metadata!!
        assertEquals(route, metadata.route)
        val signature = metadata.toolCallFields.getValue("call-1")
            .getJSONObject("extra_content").getJSONObject("google").getString("thought_signature")
        assertEquals("sig-1", signature)
        assertFalse(metadata.toolCallFields.containsKey("call-2"))
        assertEquals(1, metadata.messageFields!!.getJSONArray("reasoning_details").length())
    }

    @Test
    fun `scriptedLlm records every request with tools choice session and route`() = runTest {
        val llm = ScriptedLlm(LlmRoute("google-direct", "gemini-test"))
        llm.enqueueText("one")
        llm.enqueueText("two")
        val first = request(toolChoice = LlmToolChoice.Auto, sessionId = "conv-1")
        val second = request(toolChoice = LlmToolChoice.None, sessionId = "conv-1")
        llm.stream(first).toList()
        llm.route = LlmRoute("openrouter", "fallback-model")
        llm.stream(second).toList()

        assertEquals(2, llm.requestCount)
        assertEquals("google-direct", llm.requestAt(0).route.connectionId)
        assertEquals(LlmToolChoice.Auto, llm.requestAt(0).toolChoice)
        assertEquals("conv-1", llm.requestAt(0).request.sessionId)
        assertEquals(listOf("place_details"), llm.requestAt(0).toolNames)
        assertEquals("fallback-model", llm.requestAt(1).route.model)
        assertEquals(LlmToolChoice.None, llm.lastRequest().toolChoice)
        llm.verifyExhausted()
    }

    @Test
    fun `scriptedLlm throws typed error after partial deltas`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueError(LlmError.Timeout(LlmTimeoutStage.Idle), listOf("par", "tial"), afterDeltas = 2)

        val events = mutableListOf<LlmEvent>()
        var caught: LlmError.Timeout? = null
        try {
            llm.stream(request()).toList(events)
        } catch (timeout: LlmError.Timeout) {
            caught = timeout
        }

        assertNotNull(caught)
        assertEquals(LlmTimeoutStage.Idle, caught!!.stage)
        assertEquals(
            listOf<LlmEvent>(LlmEvent.TextDelta("par"), LlmEvent.TextDelta("tial")),
            events,
        )
    }

    @Test
    fun `scriptedLlm fails loudly when the script is exhausted`() = runTest {
        val llm = ScriptedLlm()
        var caught: AssertionError? = null
        try {
            llm.stream(request()).toList()
        } catch (failure: AssertionError) {
            caught = failure
        }
        assertNotNull(caught)
        assertTrue(caught!!.message!!.contains("no scripted response"))
        assertEquals(1, llm.requestCount)
    }

    @Test
    fun `scriptedLlm hold suspends the stream until released and cancellation wins`() = runTest {
        val llm = ScriptedLlm()
        var hold: CompletableDeferred<Unit>? = null
        llm.enqueue {
            hold = holdBeforeFirstEvent()
            text("after hold")
        }
        val events = mutableListOf<LlmEvent>()
        val job = launch { llm.stream(request()).toList(events) }
        runCurrent()

        assertEquals(1, llm.requestCount)
        assertTrue(events.isEmpty())
        assertNotNull(hold)

        hold!!.complete(Unit)
        runCurrent()
        assertEquals(
            listOf("after hold"),
            events.filterIsInstance<LlmEvent.TextDelta>().map { it.text },
        )
        job.join()

        // A fresh held round cancelled mid-hold never emits.
        var secondHold: CompletableDeferred<Unit>? = null
        llm.enqueue {
            secondHold = holdBeforeFirstEvent()
            text("never")
        }
        val job2 = launch { llm.stream(request()).toList(events) }
        runCurrent()
        job2.cancel()
        runCurrent()
        assertTrue(job2.isCancelled)
        assertNotNull(secondHold)
    }

    @Test
    fun `scriptedLlm delays are virtual and stripOnCommit follows the injected policy`() = runTest {
        val route = LlmRoute("google-direct", "gemini-test")
        val llm = ScriptedLlm(route, LlmStripPolicy { it == route })
        llm.enqueue(
            ScriptedResponse.text(
                "slow ",
                "reply",
                metadata = geminiProviderMetadata(route, "call-1" to "sig"),
                delayBeforeMs = 60_000L,
                delayBetweenDeltasMs = 60_000L,
            ),
        )

        val events = llm.stream(request()).toList()

        assertEquals(
            listOf("slow ", "reply"),
            events.filterIsInstance<LlmEvent.TextDelta>().map { it.text },
        )
        val assistant = LlmMessage.Assistant(
            content = "slow reply",
            metadata = geminiProviderMetadata(route, "call-1" to "sig"),
        )
        assertNull(llm.stripOnCommit(assistant).metadata)
        val otherRoute = LlmMessage.Assistant(
            content = "x",
            metadata = geminiProviderMetadata(LlmRoute("openrouter", "m"), "c" to "s"),
        )
        assertEquals(otherRoute, llm.stripOnCommit(otherRoute))
    }

    // --- FakeSpeechSink ---

    @Test
    fun `fakeSpeechSink manual stepping delivers start end drained in order`() {
        val sink = FakeSpeechSink(FakeClock())
        val observed = mutableListOf<String>()
        sink.observer = object : FakeSpeechSink.Observer {
            override fun onMessageAudioStart(id: Int) {
                observed += "start:$id"
            }

            override fun onMessageAudioEnd(id: Int) {
                observed += "end:$id"
            }

            override fun onDrained() {
                observed += "drained"
            }
        }
        val first = sink.enqueue("first")
        val second = sink.enqueue("second")
        assertEquals(0, first)
        assertEquals(1, second)
        assertThrows(IllegalStateException::class.java) { sink.endAudio(first) }

        sink.startAudio(first)
        sink.endAudio(first)
        assertTrue(sink.startNextPending())
        sink.endNextPlaying()
        sink.drainQueue()

        assertEquals(listOf("start:0", "end:0", "start:1", "end:1", "drained"), observed)
        assertEquals(
            listOf(
                FakeSpeechSink.EventKind.ENQUEUED,
                FakeSpeechSink.EventKind.ENQUEUED,
                FakeSpeechSink.EventKind.AUDIO_START,
                FakeSpeechSink.EventKind.AUDIO_END,
                FakeSpeechSink.EventKind.AUDIO_START,
                FakeSpeechSink.EventKind.AUDIO_END,
                FakeSpeechSink.EventKind.DRAINED,
            ),
            sink.events.map { it.kind },
        )
        assertTrue(sink.isDrained)
        assertThrows(IllegalStateException::class.java) { sink.drainQueue() }
    }

    @Test
    fun `fakeSpeechSink scheduled playback fires due events in production order`() {
        val clock = FakeClock()
        val sink = FakeSpeechSink(clock, interMessagePauseMs = 300L)
        sink.enqueue("first", audioDurationMs = 1_000L)
        sink.enqueue("second", audioDurationMs = 500L)

        sink.advanceTime(1_000L)
        assertEquals(
            listOf(
                FakeSpeechSink.EventKind.ENQUEUED,
                FakeSpeechSink.EventKind.ENQUEUED,
                FakeSpeechSink.EventKind.AUDIO_START,
                FakeSpeechSink.EventKind.AUDIO_END,
            ),
            sink.events.map { it.kind },
        )
        assertTrue(sink.playingIds.isEmpty())
        assertEquals(listOf(1), sink.pendingIds)

        sink.advanceTime(300L)
        assertEquals(listOf(1), sink.playingIds)
        sink.advanceTime(500L)
        assertTrue(sink.playingIds.isEmpty())
        sink.finishAndDrain()
        assertEquals(FakeSpeechSink.EventKind.DRAINED, sink.events.last().kind)
        assertEquals(1_300L, sink.message(1).startedAtMs)
        assertEquals(1_800L, sink.message(1).endedAtMs)
    }

    @Test
    fun `fakeSpeechSink stop suppresses scheduled events`() {
        val sink = FakeSpeechSink(FakeClock())
        sink.enqueue("never plays", audioDurationMs = 10L)
        sink.stop()
        sink.advanceTime(1_000L)
        assertEquals(
            listOf(FakeSpeechSink.EventKind.ENQUEUED, FakeSpeechSink.EventKind.STOPPED),
            sink.events.map { it.kind },
        )
    }

    // --- FakeScreen ---

    @Test
    fun `fakeScreen list ordinals map rows and draining returns driver-close event`() {
        val screen = FakeScreen(FakeClock())
        val p4 = FakeScreen.placeRef(4)
        val p5 = FakeScreen.placeRef(5)
        val card = screen.showList(
            refs = listOf(p4, p5),
            labels = mapOf(p4 to "Damrak", p5 to "Centraal"),
            title = "Which one?",
        )

        assertEquals("k1", card.id)
        assertEquals(VisibleCardKind.LIST, card.kind)
        assertEquals(card, screen.visibleCard())
        assertEquals(mapOf(1 to p4, 2 to p5), screen.visibleListOrdinals())
        assertTrue(screen.isIdleExpirySuspended())

        val closed = screen.closeByDriver()
        assertEquals(card, closed)
        assertTrue(screen.isClear())
        val drained = screen.drainEvents()
        assertEquals(listOf("card k1 (list) closed by the driver"), drained.map { it.text })
        assertTrue(screen.drainEvents().isEmpty())
    }

    @Test
    fun `fakeScreen entity and confirmation kinds derive idle suspension from the port defaults`() {
        val screen = FakeScreen(FakeClock())
        screen.showEntity(FakeScreen.placeRef(2), title = "Cafe")
        assertEquals("place p2", screen.visibleCard()!!.tag())
        assertFalse(screen.isIdleExpirySuspended())
        assertTrue(screen.visibleListOrdinals().isEmpty())

        screen.showConfirmation(title = "Call Anna?")
        assertEquals(VisibleCardKind.CONFIRMATION, screen.visibleCard()!!.kind)
        assertTrue(screen.isIdleExpirySuspended())

        val expired = screen.expireVisible()
        assertEquals(VisibleCardKind.CONFIRMATION, expired!!.kind)
        assertEquals(
            listOf("card k2 (confirmation) expired unanswered"),
            screen.drainEvents().map { it.text },
        )
    }

    // --- TestToolRegistry / FakeTool ---

    @Test
    fun `testToolRegistry builds a real registry and the executor records the fake tool call`() = runTest {
        val tool = fakeTool(
            "place_details",
            schema = ToolSchema {
                string("query")
                required("query")
            },
            policy = ToolPolicy(ToolRisk.READ),
        ) {
            returnsFound("ref" to "p1")
        }
        val registry = TestToolRegistry.build(tool)
        val executor = TestToolRegistry.executor(registry, clock = FakeClock())
        val ctx = TestToolRegistry.toolContext()

        val outcomes = executor.execute(
            listOf(ToolCall(id = "c1", name = "place_details", argumentsJson = """{"query":"cafe"}""")),
            ctx,
        )

        assertTrue(outcomes.single().ok)
        assertTrue(outcomes.single().result.json.contains(""""ref":"p1""""))
        assertEquals(1, tool.executionCount)
        assertEquals("cafe", tool.argsAt(0).string("query"))
        assertSame(tool, registry.find("place_details"))
    }

    @Test
    fun `testToolRegistry rejects duplicates and empty builds`() {
        assertThrows(IllegalArgumentException::class.java) {
            TestToolRegistry.build(fakeTool("same_tool"), fakeTool("same_tool"))
        }
        assertThrows(IllegalArgumentException::class.java) { TestToolRegistry.build() }
    }

    private fun request(
        toolChoice: LlmToolChoice = LlmToolChoice.Auto,
        sessionId: String? = "conv-test",
    ): LlmRequest = LlmRequest(
        messages = listOf(
            LlmMessage.System("system"),
            LlmMessage.User("find a cafe"),
        ),
        tools = listOf(
            LlmTool(
                name = "place_details",
                description = "Find places",
                parameters = JSONObject("""{"type":"object","properties":{}}"""),
            ),
        ),
        toolChoice = toolChoice,
        sessionId = sessionId,
    )
}
