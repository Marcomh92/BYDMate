package com.bydmate.app.agent

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pending-surface pin in [AgentOrchestrator]: while a [SessionSurfaceLease] is active the
 * stale-history wipe (both branches) and the 60 KB / 60-message budget renewal are deferred,
 * so a delayed spoken answer still lands in the session it belongs to; renewal resumes once
 * the last lease is gone. Covers the pinned-then-consumed pick (renewal still deferred on
 * the consuming turn), pick restoration re-acquiring its lease after a failed turn, and
 * automation-origin tool calls never acquiring. Tier T1 (session loss under a live surface).
 */
class AgentOrchestratorSessionLeaseTest {

    private class CapturingBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
    ) : AgentBackend {
        val messagesSeen = mutableListOf<List<AgentMessage>>()

        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            messagesSeen += messages.toList()
            return replies.removeFirstOrNull()
                ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private val tools = mockk<AgentTools>()
    private val repo = mockk<SettingsRepository>()
    private var nowMs = T0
    private lateinit var lease: SessionSurfaceLease
    private lateinit var bridge: ChoiceSelectionBridge

    @Before
    fun setUp() {
        nowMs = T0
        lease = SessionSurfaceLease(ChoiceClock { nowMs })
        bridge = ChoiceSelectionBridge(ChoiceClock { nowMs }).also { it.injectSurfaceLease(lease) }
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.schemas(includeAutomationTools = false) } returns JSONArray()
    }

    private fun orchestrator(backend: CapturingBackend): AgentOrchestrator =
        AgentOrchestrator(backend, tools, repo).also { orch ->
            orch.nowMs = { nowMs }
            orch.trace = {}
            orch.injectSurfaceLease(lease)
            orch.injectChoiceSelections(bridge)
        }

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall() = Result.success(AgentReply(null, listOf(AgentToolCall("c1", "get_weather", "{}"))))

    private fun userLines(messages: List<AgentMessage>): List<String> =
        messages.filterIsInstance<AgentMessage.User>().map { it.content }

    private fun assistantTexts(messages: List<AgentMessage>): List<String> =
        messages.filterIsInstance<AgentMessage.Assistant>().mapNotNull { it.content }

    private fun dynamicSystem(messages: List<AgentMessage>): String =
        (messages[1] as AgentMessage.System).content

    /**
     * One exchange, a fast-path note, then a jump past the 45 s resume window. With [pin]
     * the jump happens under an active lease; the follow-up ask is the delayed answer.
     */
    private suspend fun staleScenario(backend: CapturingBackend, pin: Boolean): List<AgentMessage> {
        val orch = orchestrator(backend)
        orch.ask("первый вопрос")
        orch.noteAction("метка ноты")
        nowMs = T0 + 46_000L
        val token = if (pin) lease.acquire("card:slow") else null
        orch.ask("продолжи")
        token?.release()
        return backend.messagesSeen.last()
    }

    @Test
    fun `active lease skips the stale wipe so a delayed answer keeps history and notes`() = runTest {
        val backend = CapturingBackend(ArrayDeque(listOf(answer("первый ответ"), answer("второй ответ"))))

        val seen = staleScenario(backend, pin = true)

        assertTrue(userLines(seen).any { it.contains("первый вопрос") })
        assertTrue(assistantTexts(seen).contains("первый ответ"))
        assertTrue(
            "the pending note must ride the delayed turn: ${userLines(seen)}",
            userLines(seen).any { it.contains("[already done: метка ноты]") },
        )
    }

    @Test
    fun `without a lease the same delay wipes history and notes as before`() = runTest {
        val backend = CapturingBackend(ArrayDeque(listOf(answer("первый ответ"), answer("второй ответ"))))

        val seen = staleScenario(backend, pin = false)

        assertFalse(userLines(seen).any { it.contains("первый вопрос") })
        assertFalse(assistantTexts(seen).contains("первый ответ"))
        assertFalse(userLines(seen).any { it.contains("метка ноты") })
    }

    @Test
    fun `active lease skips the empty-history wipe preserving frozen system and notes`() = runTest {
        val pinnedBackend = CapturingBackend(ArrayDeque(listOf(answer("ок"))))
        val pinned = orchestrator(pinnedBackend)
        pinned.noteAction("нота до перерыва")
        nowMs = T0 + TWO_DAYS_MS
        val token = lease.acquire("choice:c1")
        pinned.ask("продолжи")
        token.release()
        val pinnedSeen = pinnedBackend.messagesSeen.last()

        nowMs = T0
        val plainBackend = CapturingBackend(ArrayDeque(listOf(answer("ок"))))
        val plain = orchestrator(plainBackend)
        plain.noteAction("нота до перерыва")
        nowMs = T0 + TWO_DAYS_MS
        plain.ask("продолжи")
        val plainSeen = plainBackend.messagesSeen.last()

        assertTrue(
            "empty-branch wipe skipped: the pre-gap note rides the turn",
            userLines(pinnedSeen).any { it.contains("[already done: нота до перерыва]") },
        )
        assertFalse(
            "without a lease the empty branch drops the stale note",
            userLines(plainSeen).any { it.contains("нота до перерыва") },
        )
        assertFalse(
            "the frozen dynamic system (date anchor) survives only under the lease",
            dynamicSystem(pinnedSeen) == dynamicSystem(plainSeen),
        )
    }

    @Test
    fun `stale clearing resumes on the next turn once the lease count returns to zero`() = runTest {
        val backend = CapturingBackend(ArrayDeque(listOf(answer("первый ответ"), answer("второй ответ"))))
        val orch = orchestrator(backend)
        orch.ask("первый вопрос")
        nowMs = T0 + 46_000L
        val token = lease.acquire("card:slow")
        orch.ask("продолжи под защитой")
        token.release()

        // The pinned turn refreshed lastAnswerAt to T0+46 s. Jump another 46 s past the
        // resume window and ask again with no lease held so the wipe fires.
        nowMs += 46_000L
        orch.ask("ещё позже")
        val seen = backend.messagesSeen.last()

        assertTrue(backend.messagesSeen[1].let { msgs -> userLines(msgs).any { it.contains("первый вопрос") } })
        assertFalse("the wipe must resume after release", userLines(seen).any { it.contains("первый вопрос") })
    }

    /**
     * Builds an over-byte-budget session: one exchange whose answer alone is 61 KB.
     */
    private fun bigBackend(): CapturingBackend = CapturingBackend(
        ArrayDeque(listOf(answer(BIG), answer("маленький ответ"), answer("третий ответ"))),
    )

    @Test
    fun `active lease defers the byte-budget renewal and it resumes after release`() = runTest {
        val backend = bigBackend()
        val orch = orchestrator(backend)
        orch.ask("большой вопрос")
        val token = lease.acquire("confirm-overlay#1")

        orch.ask("второй вопрос")
        val pinnedSeen = backend.messagesSeen.last()
        assertTrue(
            "renewal deferred: the 61 KB answer is still in the session",
            assistantTexts(pinnedSeen).any { it == BIG },
        )
        assertFalse(userLines(pinnedSeen).any { it.contains("[carried over from the previous session:") })

        token.release()
        orch.ask("третий вопрос")
        val renewedSeen = backend.messagesSeen.last()
        assertFalse(
            "renewal fires on the first unpinned turn",
            assistantTexts(renewedSeen).any { it == BIG },
        )
        assertTrue(
            userLines(renewedSeen).any { it.startsWith("[carried over from the previous session:") },
        )
    }

    @Test
    fun `byte-budget renewal without a lease is unchanged`() = runTest {
        val backend = bigBackend()
        val orch = orchestrator(backend)
        orch.ask("большой вопрос")

        orch.ask("второй вопрос")
        val seen = backend.messagesSeen.last()

        assertFalse(assistantTexts(seen).any { it == BIG })
        assertTrue(userLines(seen).any { it.contains("[carried over from the previous session:") })
    }

    @Test
    fun `active lease defers the message-count renewal and it resumes after release`() = runTest {
        val replies = ArrayDeque<List<Result<AgentReply>>>(
            List(40) { listOf(answer("ответ $it")) },
        ).flatten().let { ArrayDeque(it) }
        val backend = CapturingBackend(replies)
        val orch = orchestrator(backend)
        repeat(30) { index -> orch.ask("вопрос $index") } // 60 history messages

        val token = lease.acquire("card:slow")
        orch.ask("тридцать первый")
        val pinnedSeen = backend.messagesSeen.last()
        assertTrue(
            "the 60-message session is still intact under the lease",
            userLines(pinnedSeen).any { it.contains("вопрос 0") },
        )

        token.release()
        orch.ask("тридцать второй")
        val renewedSeen = backend.messagesSeen.last()
        assertFalse(userLines(renewedSeen).any { it.contains("вопрос 0") })
        assertTrue(userLines(renewedSeen).any { it.contains("[carried over from the previous session:") })
    }

    @Test
    fun `the consuming pick turn stays renewal-deferred even though it releases the last lease`() = runTest {
        val backend = CapturingBackend(
            ArrayDeque(listOf(answer(BIG), answer("после выбора"), answer("следующий ответ"))),
        )
        val orch = orchestrator(backend)
        orch.ask("большой вопрос")
        bridge.put(ChoiceSelection("c1", 2, "o2", "Кафе Уют", "poi"))
        assertEquals(1, lease.activeCount())

        orch.ask("выбираю")
        val seen = backend.messagesSeen.last()
        assertEquals("the pick's lease is consumed by the turn", 0, lease.activeCount())
        assertTrue(userLines(seen).any { it.contains("[choice: poi, option 2, Кафе Уют]") })
        assertTrue(
            "leasePinned at entry must defer renewal for this response turn",
            assistantTexts(seen).any { it == BIG },
        )
        assertFalse(userLines(seen).any { it.contains("[carried over from the previous session:") })

        orch.ask("дальше")
        assertFalse(
            "renewal resumes on the following unpinned turn",
            assistantTexts(backend.messagesSeen.last()).any { it == BIG },
        )
    }

    @Test
    fun `a failed consuming turn restores the pick together with its lease`() = runTest {
        val backend = CapturingBackend(
            ArrayDeque(listOf(Result.failure(IllegalStateException("down")), answer("договорились"))),
        )
        val orch = orchestrator(backend)
        bridge.put(ChoiceSelection("c1", 1, "o1", "Кафе Уют", "poi"))
        assertEquals(1, lease.activeCount())

        val failed = orch.ask("выбираю")
        assertTrue(failed is AgentResult.Error)
        assertEquals("rollback re-puts the pick, re-acquiring its lease", 1, lease.activeCount())

        val retried = orch.ask("выбираю снова")
        assertTrue(retried is AgentResult.Answer)
        assertEquals(0, lease.activeCount())
        assertTrue(
            userLines(backend.messagesSeen.last()).any { it.contains("[choice: poi, option 1, Кафе Уют]") },
        )
    }

    @Test
    fun `live tool execution can acquire while automation tool execution cannot`() = runTest {
        val seen = mutableListOf<Pair<Boolean, Int>>()
        coEvery { tools.execute(any(), any()) } answers {
            val token = lease.acquire("card:from-tool")
            seen += token.isActive to lease.activeCount()
            token.release()
            """{"ok":true}"""
        }
        val liveBackend = CapturingBackend(ArrayDeque(listOf(toolCall(), answer("Солнечно."))))
        orchestrator(liveBackend).ask("какая погода")
        assertEquals(listOf(true to 1), seen)

        seen.clear()
        val autoBackend = CapturingBackend(ArrayDeque(listOf(toolCall(), answer("Солнечно."))))
        orchestrator(autoBackend).askDetached("какая погода")
        assertEquals("automation-origin acquires are inert", listOf(false to 0), seen)
        assertTrue("driver acquires are restored after the automation turn", lease.allowsAcquire())
        assertEquals(0, lease.activeCount())
    }

    private companion object {
        // 2023-11-14T12:00:00Z. Only the 2-day difference matters (the frozen-date assertions
        // compare pinned vs plain system messages, never a literal date), and a 2-day gap
        // lands on a different calendar date in every timezone.
        const val T0 = 1_699_963_200_000L
        const val TWO_DAYS_MS = 2 * 24 * 60 * 60 * 1_000L
        val BIG: String = "a".repeat(61_500)
    }
}

/*
 * Logic Verified: stale wipe skipped in both branches under an active lease (history, pending
 * notes and the frozen dynamic system preserved) and resumed after release; byte and
 * message-count renewal deferred under a lease and resumed after; the pinned pick turn stays
 * deferred after consuming the last lease while a failed turn restores pick + lease; live tool
 * acquires succeed and automation-origin acquires are inert with driver acquires restored.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none (local CapturingBackend; shared mutable fake clock per file).
 * Review Status: not yet reviewed.
 */
