package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolResult
import java.util.concurrent.Executor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1-B core instrumentation on [TurnRunner]: live and detached turns record exactly once under
 * explicit session/chain ids, a detached turn never finalizes or steals the live chain, and
 * fallback outputs produced outside the runner get explicit ids instead of relying on the
 * recorder's active-chain resolution.
 */
class TurnRunnerTranscriptTest {

    private enum class ProbeStatus { BROKEN }

    /** Runner wiring with the real recorder bound into both the store and the runner. */
    private class Fixture(tools: List<Tool> = listOf(fakeTool("probe_read"))) {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        private val prefs = FakeSharedPreferences()
        val settings: AssistantSettings = AssistantSettings(prefs)
        val screen = FakeScreen()
        val transcriptStore = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(transcriptStore, clock = { wall.nowMs() })
        val llm = ScriptedLlm()
        private var conversationCounter = 0
        val assembler = ContextAssembler(
            settings = settings,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            screenState = screen,
            powertrainProvider = { Powertrain.ELECTRIC },
            carPassportProvider = { "" },
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, RunnerFixture.UTC),
        )
        val store = ConversationStore(
            settings = settings,
            screenState = screen,
            assembler = assembler,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            clock = { mono.nowMs() },
            wallClock = { wall.nowMs() },
            idGenerator = { "conv-${++conversationCounter}" },
            transcript = recorder,
        )
        val registry = TestToolRegistry.build(tools)
        val executor = TestToolRegistry.executor(registry, clock = mono)
        val runner = TurnRunner(
            store = store,
            assembler = assembler,
            llm = llm,
            registry = registry,
            executor = executor,
            settings = settings,
            clock = { mono.nowMs() },
            wallClock = { wall.nowMs() },
            transcript = recorder,
        )
    }

    @Test
    fun `live turn is recorded once with the conversation session and chain ids`() = runTest {
        val fixture = Fixture()
        fixture.llm.enqueueText("Live reply.")

        val output = fixture.runner.run(TurnInput.voice("Hello?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("conv-1", output.sessionId)
        assertEquals("conv-1", output.chainId)
        val chain = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertFalse("a live chain stays open", chain.finalized)
        assertEquals(listOf("conv-1"), chain.sessionIds)
        val turn = chain.turns.single()
        assertEquals("Live reply.", turn.llmOutput.text)
        assertEquals("Hello?", turn.input.text)
    }

    @Test
    fun `detached turn after a live turn leaves the live chain active and unfinalized`() = runTest {
        val fixture = Fixture()
        fixture.llm.enqueueText("Live reply.")
        val live = fixture.runner.run(TurnInput.voice("Hello?"))
        fixture.llm.enqueueText("Detached reply.")
        val detached = fixture.runner.runDetached("Automation ping?")

        assertTrue(detached.sessionId.isNotEmpty())
        assertEquals(detached.sessionId, detached.chainId)
        assertNotEquals("conv-1", detached.chainId)
        assertNull(detached.turnId)
        val liveChain = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertFalse("detached recording must not finalize the live chain", liveChain.finalized)
        assertEquals(1, liveChain.turns.size)
        val detachedChain = checkNotNull(fixture.transcriptStore.getChain(detached.chainId))
        assertTrue("a finished detached chain is marked finished", detachedChain.finalized)
        assertEquals("Detached reply.", detachedChain.turns.single().llmOutput.text)

        // Explicit session ids route stage traces to their own chain even though the live
        // chain owns the recorder's active slot.
        live.trace.messageEnqueued("m-live", 3, atMs = 90L)
        detached.trace.messageEnqueued("m-detached", 3, atMs = 100L)
        fixture.recorder.onStageTrace(detached.sessionId, detached.trace)
        fixture.recorder.onStageTrace("conv-1", live.trace)
        val liveChainAfterTrace = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertEquals(90L, liveChainAfterTrace.turns.single().stageEvents.single().atMs)
        assertEquals(
            100L,
            checkNotNull(fixture.transcriptStore.getChain(detached.chainId)).turns.single().stageEvents.single().atMs,
        )

        // Reply lines (no session parameter) still resolve to the live active chain.
        fixture.recorder.onSpokenLine("live spoken line")
        assertEquals(
            listOf("live spoken line"),
            checkNotNull(fixture.transcriptStore.getChain("conv-1")).turns.single().tts.spoken,
        )
        assertTrue(checkNotNull(fixture.transcriptStore.getChain(detached.chainId)).turns.single().tts.spoken.isEmpty())
    }

    @Test
    fun `detached turn does not touch the live conversation`() = runTest {
        val fixture = Fixture()
        fixture.llm.enqueueText("Live reply.")
        fixture.runner.run(TurnInput.voice("Hello?"))
        val live = checkNotNull(fixture.store.current())
        val historyBefore = live.history
        fixture.llm.enqueueText("Detached reply.")

        val detached = fixture.runner.runDetached("Automation ping?")

        assertEquals("conv-1", fixture.store.current()?.id)
        assertEquals(historyBefore, live.history)
        assertNull(detached.cardStager)
        assertNull(detached.capabilityScope)
        assertTrue(detached.surfaces.isEmpty())
    }

    @Test
    fun `live fallback recording uses the live conversation ids`() = runTest {
        val fixture = Fixture()
        fixture.store.acquire(fixture.mono.nowMs())

        val resolved = fixture.runner.recordFallbackTurn(
            TurnInput.voice("Hello?"),
            TurnOutput.failed(TurnOrigin.VOICE, AssistantFailure.DISABLED),
        )

        assertEquals("conv-1", resolved.sessionId)
        assertEquals("conv-1", resolved.chainId)
        val chain = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertEquals(TurnOutcome.FAILED.name.lowercase(), chain.turns.single().outcome)
        assertFalse(chain.finalized)
    }

    @Test
    fun `detached fallback recording gets a fresh isolated chain beside the live one`() = runTest {
        val fixture = Fixture()
        fixture.llm.enqueueText("Live reply.")
        fixture.runner.run(TurnInput.voice("Hello?"))

        val resolved = fixture.runner.recordFallbackTurn(
            TurnInput.Automation("Automation ping?"),
            TurnOutput.cancelled(TurnOrigin.AUTOMATION),
        )

        assertTrue(resolved.sessionId.isNotEmpty())
        assertEquals(resolved.sessionId, resolved.chainId)
        assertNotEquals("conv-1", resolved.chainId)
        val liveChain = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertFalse("a detached fallback must not finalize the live chain", liveChain.finalized)
        assertEquals(1, liveChain.turns.size)
        val detachedChain = checkNotNull(fixture.transcriptStore.getChain(resolved.chainId))
        assertTrue(detachedChain.finalized)
        assertEquals(TurnOutcome.CANCELLED.name.lowercase(), detachedChain.turns.single().outcome)
    }

    @Test
    fun `fallback without a live conversation keeps empty ids on the returned output`() {
        val fixture = Fixture()

        val resolved = fixture.runner.recordFallbackTurn(
            TurnInput.voice("Hello?"),
            TurnOutput.failed(TurnOrigin.VOICE, AssistantFailure.INTERNAL_ERROR),
        )

        assertEquals("", resolved.sessionId)
        assertEquals("", resolved.chainId)
        assertEquals(1, fixture.transcriptStore.current().sumOf { it.turns.size })
        assertNotNull(fixture.transcriptStore.current().single())
    }

    @Test
    fun `tool failure during a live turn reaches the transcript once with no duplicate tool row`() = runTest {
        val tool = fakeTool("broken_read") { handler = { _, _ -> ToolResult.fail(ProbeStatus.BROKEN) } }
        val fixture = Fixture(tools = listOf(tool))
        fixture.llm.enqueue { toolCall("broken_read", "{}") }
        fixture.llm.enqueueText("Sorry, that failed.")

        val output = fixture.runner.run(TurnInput.voice("Run the probe."))

        assertEquals(1, output.toolOutcomes.size)
        assertFalse(output.toolOutcomes.single().ok)
        val turn = checkNotNull(fixture.transcriptStore.getChain("conv-1")).turns.single()
        assertEquals("pending failure and outcome merge by call id", 1, turn.tools.size)
        assertEquals("broken", turn.tools.single().status)
        assertTrue(
            "the forwarded failure is consumed by this session's turn: ${turn.errors}",
            turn.errors.any { it.kind == "tool" && it.message.contains("broken") },
        )
    }

    @Test
    fun `contacts_loading during a live turn is recorded as a tool result but never as an error`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val fixture = Fixture(tools = listOf(ContactDetailsTool(ports.contacts)))
        fixture.llm.enqueue { toolCall("contact_details", """{"query":"Anna"}""") }
        fixture.llm.enqueueText("The contacts are still loading.")

        val output = fixture.runner.run(TurnInput.voice("How do I reach Anna?"))

        assertEquals("contacts_loading", output.toolOutcomes.single().status)
        val turn = checkNotNull(fixture.transcriptStore.getChain("conv-1")).turns.single()
        assertEquals("contacts_loading", turn.tools.single().status)
        assertTrue(
            "a deliberate loading answer is not a transcript error: ${turn.errors}",
            turn.errors.none { it.kind == "tool" },
        )
    }
}
