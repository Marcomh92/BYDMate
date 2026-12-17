package com.bydmate.app.agent

import com.bydmate.app.agent.cards.testCardEmissionGate
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Turn-origin card gating: [AgentOrchestrator] must bracket every turn with
 * `beginTurn(userPresent)`/`endTurn()` in a `try/finally`, so automation-origin
 * turns suppress cards while live turns allow them. Failure-path restoration is
 * proven on automation turns (suppression active, so the post-turn `allows()`
 * assertion is non-vacuous). Also pins `place_details` membership in SLOW_TOOLS
 * through the observable filler rule and in FOLLOW_UP_ALLOWED_TOOLS through
 * `expectsFollowUp()`.
 */
class AgentOrchestratorCardOriginTest {

    private class FakeBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
        var throwOnChat: RuntimeException? = null,
        /** Throw only once this many chat calls have completed (lets a tool round run first). */
        var throwAfterCalls: Int = 0,
    ) : AgentBackend {
        var calls = 0
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            calls++
            if (throwOnChat != null && calls > throwAfterCalls) throw throwOnChat!!
            return replies.removeFirstOrNull() ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private val tools = mockk<AgentTools>()
    private val repo = mockk<SettingsRepository>()
    private val gate = testCardEmissionGate()
    private var clock = 1_000_000L

    @Before
    fun setUp() {
        gate.endTurn()
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.schemas(includeAutomationTools = false) } returns JSONArray()
    }

    private fun orchestrator(backend: FakeBackend, withGate: Boolean = true): AgentOrchestrator =
        AgentOrchestrator(backend, tools, repo).also { orch ->
            orch.nowMs = { clock }
            orch.trace = {}
            if (withGate) orch.injectTurnGate(spyk(AgentTurnGate(gate)))
        }

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String) =
        Result.success(AgentReply(null, listOf(AgentToolCall("c1", name, "{}"))))

    @Test fun `live turn brackets tools with beginTurn true and restores allowed after`() = runTest {
        val seenDuringExecute = mutableListOf<Boolean>()
        coEvery { tools.execute(any(), any()) } answers {
            seenDuringExecute += gate.allows()
            """{"ok":true}"""
        }
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("get_weather"), answer("Солнечно."))))

        val result = orchestrator(backend).ask("какая погода")

        assertTrue(result is AgentResult.Answer)
        assertEquals(listOf(true), seenDuringExecute)
        assertTrue(gate.allows())
    }

    @Test fun `automation turn suppresses cards while tools run and restores after`() = runTest {
        val seenDuringExecute = mutableListOf<Boolean>()
        coEvery { tools.execute(any(), any()) } answers {
            seenDuringExecute += gate.allows()
            """{"ok":true}"""
        }
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("get_weather"), answer("Солнечно."))))

        val result = orchestrator(backend).askDetached("сводка погоды")

        assertTrue(result is AgentResult.Answer)
        assertEquals(listOf(false), seenDuringExecute)
        assertTrue(gate.allows())
    }

    @Test fun `beginTurn receives the turn origin and endTurn always runs`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val live = FakeBackend(replies = ArrayDeque(listOf(toolCall("get_weather"), answer("Солнечно."))))
        val liveGate = spyk(AgentTurnGate(gate))
        orchestrator(live, withGate = false).also { it.injectTurnGate(liveGate) }.ask("какая погода")
        verify { liveGate.beginTurn(true) }
        verify { liveGate.endTurn() }

        val detached = FakeBackend(replies = ArrayDeque(listOf(answer("Ок."))))
        val detachedGate = spyk(AgentTurnGate(gate))
        orchestrator(detached, withGate = false).also { it.injectTurnGate(detachedGate) }.askDetached("сводка")
        verify { detachedGate.beginTurn(false) }
        verify { detachedGate.endTurn() }
    }

    // Failure paths run as automation turns: suppression is active (beginTurn(false)),
    // so restoring `allows()` afterwards proves endTurn() ran in the `finally` — on a live
    // turn the same assertion would be vacuous because nothing was ever suppressed.
    @Test fun `failed automation turn restores allowed`() = runTest {
        val seenDuringExecute = mutableListOf<Boolean>()
        coEvery { tools.execute(any(), any()) } answers {
            seenDuringExecute += gate.allows()
            """{"ok":true}"""
        }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("get_weather"),
            Result.failure(IllegalStateException("down")),
        )))

        val result = orchestrator(backend).askDetached("сводка погоды")

        assertTrue(result is AgentResult.Error)
        assertEquals(listOf(false), seenDuringExecute)
        assertTrue(gate.allows())
    }

    @Test fun `throwing automation turn still restores allowed`() = runTest {
        val seenDuringExecute = mutableListOf<Boolean>()
        coEvery { tools.execute(any(), any()) } answers {
            seenDuringExecute += gate.allows()
            """{"ok":true}"""
        }
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(toolCall("get_weather"))),
            throwOnChat = RuntimeException("socket dead"),
            throwAfterCalls = 1,
        )

        var thrown: RuntimeException? = null
        try {
            orchestrator(backend).askDetached("сводка погоды")
        } catch (e: RuntimeException) {
            thrown = e
        }

        assertTrue(thrown is RuntimeException)
        assertEquals(listOf(false), seenDuringExecute)
        assertTrue(gate.allows())
    }

    @Test fun `turn completes without a gate injected`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("vehicle_control"), answer("Готово."))))

        val result = orchestrator(backend, withGate = false).ask("закрой окна")

        assertTrue(result is AgentResult.Answer)
    }

    @Test fun `place_details answer keeps the follow-up window open`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true,"status":"found"}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("place_details"),
            answer("Какое место показать, первое или второе?"),
        )))
        val orch = orchestrator(backend)

        orch.ask("что за место рядом")

        assertTrue(orch.expectsFollowUp())
    }

    @Test fun `place_details round triggers a filler like other slow tools`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true,"status":"found"}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(toolCall("place_details"), answer("Нашёл."))))
        val lines = mutableListOf<String>()
        val fillers = mutableListOf<String>()
        val orch = orchestrator(backend).also { it.trace = { line -> lines += line } }

        orch.ask("что за место рядом", onFiller = { fillers += it }, onSentence = {})

        assertEquals(1, fillers.size)
        assertTrue("$lines", lines.any { it.startsWith("filler:") && it.contains("tool=place_details") })
    }
}

/*
 * Logic Verified: runLoop brackets live turns with beginTurn(true) and detached turns with
 * beginTurn(false); the gate stays suppressed only while an automation turn runs and is
 * restored by endTurn after success, backend failure, and a mid-turn throw — the
 * failure-path tests run detached so restoration is observable, not vacuous; a missing gate
 * never breaks a turn; place_details fires the slow-tool filler and keeps the follow-up
 * window open.
 * Bugs Documented: none (no production defect found).
 * Fakes Updated: none (fresh FakeBackend local to this file; no shared doubles touched).
 * Review Status: not yet reviewed.
 */
