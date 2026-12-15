package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U4: ephemeral [AssistantMessage] snapshots emitted by [AgentOrchestrator.ask].
 * Adversary angles: stable id per round, kind retag FINAL only for content-only rounds,
 * unterminated tool-round tail flushed/spoken, filler CONFIRMATION once, short-circuit and
 * forgot-all FINAL, spoken-preamble regression, history/AgentResult byte-stability.
 */
class AgentOrchestratorOutputMessageTest {

    private class FakeBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
        val deltasPerReply: ArrayDeque<List<String>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages
            deltasPerReply.removeFirstOrNull()?.forEach { d -> onDelta?.invoke(d) }
            return replies.removeFirstOrNull() ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private val tools = mockk<AgentTools>()
    private val repo = mockk<SettingsRepository>()
    private var clock = 1_000_000L

    private fun orchestrator(backend: AgentBackend): AgentOrchestrator {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        coEvery { tools.schemas() } returns JSONArray()
        return AgentOrchestrator(backend, tools, repo).also { it.nowMs = { clock } }
    }

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String, args: String = "{}") =
        Result.success(AgentReply(null, listOf(AgentToolCall("c1", name, args))))

    @Test fun `content-only round streams snapshots under one stable id ending FINAL`() = runTest {
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(AgentReply("Заряд 80. Хватит до дома", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Заряд 80. ", "Хватит до дома"))),
        )
        val messages = mutableListOf<AssistantMessage>()
        val sentences = mutableListOf<String>()
        val result = orchestrator(backend).ask(
            "заряд",
            onMessage = { messages += it },
            onSentence = { sentences += it },
        )
        assertEquals("Заряд 80. Хватит до дома", (result as AgentResult.Answer).text)
        assertEquals(2, messages.size)
        assertEquals(AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "Заряд 80.", false), messages[0])
        assertEquals(setOf(0), messages.map { it.id }.toSet())
        val last = messages.last()
        assertTrue(last.complete)
        assertEquals(AssistantMessageKind.FINAL, last.kind)
        assertEquals("Заряд 80. Хватит до дома", last.text)
        assertEquals(listOf("Заряд 80.", "Хватит до дома"), sentences)
    }

    @Test fun `tool round preamble plus unterminated tail is spoken and completed INTERMEDIATE`() = runTest {
        coEvery { tools.execute(any(), any()) } returns "{}"
        val toolReply = AgentReply(null, listOf(AgentToolCall("c1", "get_vehicle_state", "{}")))
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(toolReply), Result.success(AgentReply("Готово.", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Секунду"), listOf("Готово."))),
        )
        val messages = mutableListOf<AssistantMessage>()
        val sentences = mutableListOf<String>()
        orchestrator(backend).ask(
            "проверь",
            onMessage = { messages += it },
            onSentence = { sentences += it },
        )
        assertEquals(listOf("Секунду", "Готово."), sentences)
        val completes = messages.filter { it.complete }
        assertEquals(2, completes.size)
        assertEquals(0, completes[0].id)
        assertEquals(AssistantMessageKind.INTERMEDIATE, completes[0].kind)
        assertEquals("Секунду", completes[0].text)
        assertEquals(1, completes[1].id)
        assertEquals(AssistantMessageKind.FINAL, completes[1].kind)
        assertEquals("Готово.", completes[1].text)
    }

    @Test fun `filler fires once and is emitted as CONFIRMATION with next id`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"results":[]}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("web_search"), answer("Нашёл."))))
        val fillers = mutableListOf<String>()
        val messages = mutableListOf<AssistantMessage>()
        orchestrator(backend).ask(
            "что там",
            onFiller = { fillers += it },
            onMessage = { messages += it },
            onSentence = {},
        )
        assertEquals(1, fillers.size)
        val confirmations = messages.filter { it.kind == AssistantMessageKind.CONFIRMATION }
        assertEquals(1, confirmations.size)
        assertTrue(confirmations.single().complete)
        assertEquals(fillers.single(), confirmations.single().text)
        // Filler confirmation is its own message id, distinct from the final id.
        // (The tool round streamed no text, so it emits no message.)
        assertEquals(2, messages.filter { it.complete }.map { it.id }.toSet().size)
    }

    @Test fun `short-circuit canned answer emits FINAL and keeps single request`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"))))
        val messages = mutableListOf<AssistantMessage>()
        val sentences = mutableListOf<String>()
        val result = orchestrator(backend).ask(
            "открой окно",
            onMessage = { messages += it },
            onSentence = { sentences += it },
        )
        assertTrue(result is AgentResult.Answer)
        assertEquals(1, backend.requests.size)
        assertEquals(1, messages.size)
        assertEquals(AssistantMessageKind.FINAL, messages.single().kind)
        assertTrue(messages.single().complete)
        assertEquals((result as AgentResult.Answer).text, messages.single().text)
        // Single-speak path only: the canned answer is not streamed as sentences.
        assertTrue(sentences.isEmpty())
    }

    @Test fun `forgot-all emits FINAL and does not speak when nothing was spoken`() = runTest {
        val backend = FakeBackend(
            ArrayDeque(listOf(Result.success(AgentReply(null, listOf(AgentToolCall("c1", "forget_fact", """{"all":true}""")))))),
        )
        // Drive the orchestrator's forgot-all latch through the mocked tools seam:
        // the strict mock cannot back the latch property itself, so capture the
        // callback the orchestrator registers in init (production swallows the
        // setter miss in runCatching) and fire it from the tool result.
        var forgetAllCallback: (() -> Unit)? = null
        every { tools.onForgetAllHistory = any() } answers { forgetAllCallback = firstArg() }
        every { tools.onForgetAllHistory } answers { forgetAllCallback }
        coEvery { tools.execute(any(), any()) } answers {
            forgetAllCallback?.invoke()
            """{"ok":true}"""
        }
        val messages = mutableListOf<AssistantMessage>()
        val sentences = mutableListOf<String>()
        val result = orchestrator(backend).ask(
            "забудь всё",
            onMessage = { messages += it },
            onSentence = { sentences += it },
        )
        assertTrue(result is AgentResult.Answer)
        assertEquals(1, messages.size)
        assertEquals(AssistantMessageKind.FINAL, messages.single().kind)
        assertTrue(messages.single().complete)
        assertEquals((result as AgentResult.Answer).text, messages.single().text)
        // Legacy single-speak path: the canned answer is NOT pre-spoken via onSentence.
        assertTrue(sentences.isEmpty())
    }

    @Test fun `forgot-all after spoken preamble delivers canned FINAL to onSentence first`() = runTest {
        val toolReply = AgentReply(null, listOf(AgentToolCall("c1", "forget_fact", """{"all":true}""")))
        val backend = FakeBackend(
            ArrayDeque(listOf(Result.success(toolReply))),
            ArrayDeque(listOf(listOf("Секунду, ищу. "))),
        )
        // Same latch capture as above: the strict mock cannot back the property itself.
        var spokenForgetAllCallback: (() -> Unit)? = null
        every { tools.onForgetAllHistory = any() } answers { spokenForgetAllCallback = firstArg() }
        every { tools.onForgetAllHistory } answers { spokenForgetAllCallback }
        coEvery { tools.execute(any(), any()) } answers {
            spokenForgetAllCallback?.invoke()
            """{"ok":true}"""
        }
        val messages = mutableListOf<AssistantMessage>()
        // One event list across both callbacks pins the delivery order.
        val events = mutableListOf<String>()
        // Stream the preamble as a complete sentence so `spoken` is true before the tool executes.
        val orch = orchestrator(backend)
        val result = orch.ask(
            "забудь всё",
            onMessage = { messages += it; events += "message:${it.id}:${it.kind}:${it.complete}:${it.text}" },
            onSentence = { events += "sentence:$it" },
        )
        assertTrue(result is AgentResult.Answer)
        val done = (result as AgentResult.Answer).text
        assertTrue(done.isNotBlank())
        // Regression: the streamed preamble was spoken, so the canned FINAL is queued
        // through onSentence BEFORE its completing snapshot (speak runs ahead of emitMessage).
        assertEquals(listOf("sentence:$done", "message:1:FINAL:true:$done"), events.takeLast(2))
        // The tool-round preamble was spoken and completed as its own INTERMEDIATE first.
        assertTrue(events.dropLast(2).any { it == "message:0:INTERMEDIATE:true:Секунду, ищу." })
        assertEquals(AssistantMessageKind.FINAL, messages.last().kind)
        assertEquals(done, messages.last().text)
    }

    @Test fun `history and AgentResult stay unchanged by ephemeral snapshots`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"results":[]}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("web_search"), answer("Нашёл."), answer("Ещё"))))
        val orch = orchestrator(backend)
        val messages = mutableListOf<AssistantMessage>()
        val fillers = mutableListOf<String>()
        val first = orch.ask("что там", onFiller = { fillers += it }, onMessage = { messages += it }, onSentence = {}) as AgentResult.Answer
        assertEquals("Нашёл.", first.text)
        assertEquals(listOf(AgentToolOutcome("web_search", true)), first.tools)
        assertEquals(1, fillers.size)
        assertTrue(messages.isNotEmpty())
        orch.ask("а ещё")
        val replayed = backend.requests[2]
        // No ephemeral text (filler or snapshot id) leaks into the replayed history.
        assertTrue(replayed.any { it is AgentMessage.Assistant && it.content == "Нашёл." })
        val filler = fillers.single()
        replayed.filterIsInstance<AgentMessage.Assistant>().forEach { msg ->
            assertFalse(msg.content?.contains(filler) == true)
        }
        replayed.filterIsInstance<AgentMessage.Tool>().forEach { msg ->
            assertFalse(msg.content.contains(filler))
        }
    }
}
