package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOrchestratorFollowUpTest {

    private class FakeBackend(
        var configured: Boolean = true,
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
    ) : AgentBackend {
        override suspend fun isConfigured() = configured
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> =
            replies.removeFirstOrNull() ?: Result.failure(IllegalStateException("no scripted reply"))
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
    private fun toolCall(name: String) = Result.success(
        AgentReply(null, listOf(AgentToolCall("c1", name, "{}"))))

    @Test fun no_follow_up_when_question_follows_a_tool_call() = runTest {
        // A question asked AFTER the agent already acted is rhetorical, not a clarification.
        coEvery { tools.execute(any(), any()) } returns """{"soc_percent":80}"""
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(
            toolCall("get_vehicle_state"), answer("Заряд 80%. Забыл зарядить?"),
        ))))
        o.ask("какой заряд")
        assertFalse(o.expectsFollowUp())
    }

    @Test fun follow_up_expected_after_clarifying_question() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(answer("Какое окно, водителя или все?")))))
        o.ask("открой окно")
        assertTrue(o.expectsFollowUp())
    }

    @Test fun no_follow_up_after_plain_answer() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(answer("Готово")))))
        o.ask("закрой окна")
        assertFalse(o.expectsFollowUp())
    }

    // U3: call_contact/call_place are two-step tools — the confirmation question after their
    // result ("Позвонить Маше?") must route the driver's answer back to the agent, not NLU.
    @Test fun follow_up_expected_after_call_tool_confirmation_questions() = runTest {
        for (tool in listOf("call_contact", "call_place")) {
            coEvery { tools.execute(any(), any()) } returns
                """{"ok":true,"status":"confirmation_requested"}"""
            val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(
                toolCall(tool), answer("Позвонить?"),
            ))))
            o.ask("позвони")
            assertTrue("follow-up must be expected after $tool", o.expectsFollowUp())
        }
    }

    @Test fun no_follow_up_before_any_turn() = runTest {
        assertFalse(orchestrator(FakeBackend()).expectsFollowUp())
    }

    @Test fun follow_up_expires_after_window() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(answer("Какое окно?")))))
        o.ask("открой окно")
        clock += 46_000  // past the configured 45 s window
        assertFalse(o.expectsFollowUp())
    }

    // expectsFollowUp uses minOf(FOLLOW_UP_WINDOW_MS, resumeWindow): a wide configured window
    // still expires after 60 s, and a narrow one expires with it.
    @Test fun follow_up_window_is_shorter_of_60s_and_configured_window() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(answer("Какое окно?")))))
        coEvery { repo.sessionResumeWindowSec() } returns 300
        o.ask("открой окно")
        clock += 50_000
        assertTrue(o.expectsFollowUp())  // inside both the 60 s clamp and the 300 s window
        clock += 11_000  // 61 s total: the minOf(60 s, window) clamp expires first
        assertFalse(o.expectsFollowUp())
    }

    @Test fun offline_error_message_asks_for_simple_command() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(Result.failure(RuntimeException("io"))))))
        assertEquals(
            AgentResult.Error("Нет связи с сервером, скажи простую команду"),
            o.ask("что нового в мире"),
        )
    }

    // --- Round A: Arabic question mark ---

    @Test fun follow_up_expected_after_arabic_clarifying_question() = runTest {
        val o = orchestrator(FakeBackend(replies = ArrayDeque(listOf(answer("هل أفتح نافذة السائق؟")))))
        o.ask("افتح النافذة")
        assertTrue(o.expectsFollowUp())
    }
}
