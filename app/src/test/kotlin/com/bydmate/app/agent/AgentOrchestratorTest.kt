package com.bydmate.app.agent

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("LargeClass") // one file per seam keeps the session scenarios readable side by side
class AgentOrchestratorTest {

    private class FakeBackend(
        var configured: Boolean = true,
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
        val deltasPerReply: ArrayDeque<List<String>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = configured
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
    private val repo = mockk<SettingsRepository>().also {
        coEvery { it.sessionResumeWindowSec() } returns 45  // new contract: read by clearStaleHistory/expectsFollowUp
    }

    private fun orchestrator(backend: AgentBackend, enabled: Boolean = true): AgentOrchestrator {
        coEvery { repo.isAgentEnabled() } returns enabled
        coEvery { tools.schemas() } returns JSONArray()
        return AgentOrchestrator(backend, tools, repo).also { it.nowMs = { clock } }
    }

    private var clock = 1_000_000L

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String) = Result.success(
        AgentReply(null, listOf(AgentToolCall("c1", name, "{}"))))
    private fun toolCall(call: AgentToolCall) = Result.success(AgentReply(null, listOf(call)))

    @Test fun disabled_returns_disabled_without_network() = runTest {
        val backend = FakeBackend()
        val result = orchestrator(backend, enabled = false).ask("привет")
        assertEquals(AgentResult.Disabled, result)
        assertTrue(backend.requests.isEmpty())
    }

    @Test fun unconfigured_returns_error() = runTest {
        val backend = FakeBackend(configured = false)
        val result = orchestrator(backend).ask("привет")
        assertTrue(result is AgentResult.Error)
        assertTrue(backend.requests.isEmpty())
    }

    @Test fun blank_input_returns_disabled() = runTest {
        val backend = FakeBackend()
        assertEquals(AgentResult.Disabled, orchestrator(backend).ask("   "))
    }

    @Test fun plain_answer_flows_through() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Заряд 80%"))))
        val result = orchestrator(backend).ask("какой заряд?")
        assertEquals(AgentResult.Answer("Заряд 80%"), result)
        // System prompt injected + user message present.
        val msgs = backend.requests.single()
        assertTrue(msgs.first() is AgentMessage.System)
        assertTrue(msgs.any { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
    }

    @Test fun tool_call_executes_and_result_feeds_back() = runTest {
        coEvery { tools.execute(match { it.name == "get_vehicle_state" }, any()) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("get_vehicle_state"), answer("Заряд 80%"))))
        val result = orchestrator(backend).ask("какой заряд?")
        // Result now carries tool outcomes too; compare text only (Task 9).
        assertEquals("Заряд 80%", (result as AgentResult.Answer).text)
        coVerify(exactly = 1) { tools.execute(any(), any()) }
        // Second request carries the assistant tool_calls message + tool result.
        val second = backend.requests[1]
        assertTrue(second.any { it is AgentMessage.Tool && it.content.contains("soc_percent") })
    }

    @Test fun iteration_cap_returns_error() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        // Distinct arguments per round: this must exercise the iteration cap, not the
        // loop-detection guard (Task 4), which would otherwise abort earlier on repeats.
        val backend = FakeBackend(replies = ArrayDeque(
            List(9) { i -> toolCall(AgentToolCall("c$i", "get_vehicle_state", """{"n":$i}""")) }
        ))
        val result = orchestrator(backend).ask("зациклись")
        assertTrue(result is AgentResult.Error)
        assertEquals(8, backend.requests.size)
    }

    @Test fun backend_failure_returns_error() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            Result.failure(RuntimeException("HTTP 500")))))
        assertTrue(orchestrator(backend).ask("привет") is AgentResult.Error)
    }

    @Test fun followup_within_ttl_keeps_history() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Открыл"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        clock += 30_000  // within the 45 s resume window
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.any { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
        assertTrue(second.any { it is AgentMessage.Assistant && it.content == "80%" })
    }

    @Test fun history_cleared_after_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Ок"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        clock += 46_000  // past the 45 s resume window
        orch.markTriggered(clock)
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.none { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
    }

    // A slow recognizer must not end a conversation that was still alive at the trigger:
    // the window is judged at markTriggered time (A11), not when the text reaches the model.
    @Test fun trigger_time_judges_the_window_not_send_time() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Открыл"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        orch.markTriggered(clock)  // the driver re-triggers while the session is still alive
        clock += 120_000  // ...but the transcript only arrives two minutes later
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.any { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
        assertTrue(second.any { it is AgentMessage.Assistant && it.content == "80%" })
    }

    // History is append-only: over the message budget the session renews instead of trimming —
    // the old turns are dropped whole and the next user line carries a short handover, so no
    // message is ever rewritten and the provider prefix stays valid (A10).
    @Test fun session_renews_over_message_budget_with_handover_and_rebuilt_prompt() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(List(40) { answer("ответ $it") }))
        val orch = orchestrator(backend)
        coEvery { repo.sessionResumeWindowSec() } returns 300
        var frozenBefore = ""
        repeat(30) {
            clock += 1_000  // stay inside the resume window so renewal, not TTL, ends the session
            orch.ask("вопрос $it")
            if (it == 0) frozenBefore = (backend.requests.last()[1] as AgentMessage.System).content
        }
        // 31st turn: 60 history messages + 1 over SESSION_MAX_MESSAGES -> renewal.
        clock += 1_000
        orch.ask("вопрос 30")
        val renewed = backend.requests.last()
        assertEquals(3, renewed.size)  // two system messages + the renewed user line
        val renewedUser = renewed.last() as AgentMessage.User
        assertTrue(
            renewedUser.content,
            renewedUser.content.startsWith("[carried over from the previous session: вопрос 29 → ответ 29]"),
        )
        val handover = renewedUser.content.substringAfter(": ").substringBefore("]\n")
        assertTrue("handover longer than 400 chars: $handover", handover.length <= 400)
        assertTrue(renewed.none { it is AgentMessage.User && it.content.contains("вопрос 0") })
        assertTrue(renewed.none { it is AgentMessage.Assistant && it.content == "ответ 0" })
        // The frozen prompt is rebuilt once for the renewed session: pre-renewal day exchanges
        // (recorded before the new session started) are now visible, and it stays put after.
        val sysRenewed = (renewed[1] as AgentMessage.System).content
        assertTrue(sysRenewed, sysRenewed.contains("вопрос 28"))
        assertFalse(frozenBefore, frozenBefore.contains("вопрос 28"))
        clock += 1_000
        orch.ask("и ещё")
        val after = backend.requests.last()
        assertEquals(sysRenewed, (after[1] as AgentMessage.System).content)
        assertFalse((after.last() as AgentMessage.User).content.contains("carried over from the previous session"))
        assertTrue(after.any { it is AgentMessage.User && it.content.contains("вопрос 30") })
    }

    // The byte budget renews exactly like the message budget: a few ~24 KB user lines push the
    // body over SESSION_MAX_BODY_BYTES, and the next turn carries a handover. The handover
    // reserve is accounted before the decision — without it the renewal would fire a turn late
    // or drop the digest it just built.
    @Test fun session_renews_over_byte_budget_with_handover() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(List(6) { i -> answer("ок $i") }))
        val orch = orchestrator(backend)
        coEvery { repo.sessionResumeWindowSec() } returns 300
        val big = "x".repeat(24_000)
        clock += 1_000
        orch.ask("первый $big")
        clock += 1_000
        orch.ask("второй $big")
        // Two ~24 KB lines are still under 60 000 bytes: no renewal yet, no handover.
        assertFalse(
            (backend.requests.last().last() as AgentMessage.User).content.contains("carried over from the previous session"),
        )
        // The third line plus the handover reserve crosses the ceiling: renewal with a handover.
        clock += 1_000
        orch.ask("третий $big")
        val renewed = backend.requests.last()
        assertEquals(3, renewed.size)  // two system messages + the renewed user line
        val renewedUser = renewed.last() as AgentMessage.User
        assertTrue(
            renewedUser.content,
            renewedUser.content.startsWith("[carried over from the previous session: второй"),
        )
        assertTrue(renewed.none { it is AgentMessage.User && it.content.contains("первый") })
        // The renewed session continues cold: the next turn carries no handover.
        clock += 1_000
        orch.ask("и ещё")
        val after = backend.requests.last()
        assertFalse((after.last() as AgentMessage.User).content.contains("carried over from the previous session"))
        assertTrue(after.any { it is AgentMessage.User && it.content.contains("третий") })
    }

    // The handover is capped at 400 chars with injected markers stripped: the last turn below
    // carries a consumed pick ([choice: ...]), a fast-path note ([already done: ...]) and a
    // long answer, so the renewal digest must be clipped and carry neither marker — replaying
    // them would re-bind a spent pick and a stale completion claim to the new session.
    @Test fun session_renewal_clips_handover_and_strips_injected_markers() = runTest {
        val longAnswer = "о".repeat(500)
        val backend = FakeBackend(replies = ArrayDeque(List(40) { i ->
            if (i == 29) answer(longAnswer) else answer("ответ $i")
        }))
        val orch = orchestrator(backend)
        coEvery { repo.sessionResumeWindowSec() } returns 300
        val bridge = ChoiceSelectionBridge(ChoiceClock { clock })
        orch.injectChoiceSelections(bridge)
        repeat(29) {
            clock += 1_000
            orch.ask("вопрос $it")
        }
        bridge.put(ChoiceSelection("c1", 2, "o2", "Станция Южная", "poi"))
        orch.noteAction("открыл окно")
        clock += 1_000
        orch.ask("поехали во вторую")
        assertNull("pick must be consumed exactly once by the turn that acted on it", bridge.take())
        // 31st turn: 60 history messages + 1 over SESSION_MAX_MESSAGES -> renewal.
        clock += 1_000
        orch.ask("вопрос 30")
        val renewed = backend.requests.last()
        assertEquals(3, renewed.size)  // two system messages + the renewed user line
        val renewedUser = renewed.last() as AgentMessage.User
        assertTrue(
            renewedUser.content,
            renewedUser.content.startsWith("[carried over from the previous session: "),
        )
        val handover = renewedUser.content.substringAfter(": ").substringBefore("]\n")
        assertEquals("handover must be clipped to exactly 400 chars: $handover", 400, handover.length)
        assertTrue("handover head lost: $handover", handover.startsWith("поехали во вторую"))
        assertFalse(handover, handover.contains("[choice:"))
        assertFalse(handover, handover.contains("already done"))
        assertFalse(handover, handover.contains("(time"))
    }

    // The INJECTED_MARKER rewrite added a third branch for the handover prefix itself: a line
    // from the first turn after a renewal carries "[carried over from the previous session: …]",
    // and a second renewal digesting that line must strip it instead of nesting it.
    @Test fun session_renewal_strips_carried_over_prefix_from_second_handover() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(List(40) { answer("ответ $it") }))
        val orch = orchestrator(backend)
        coEvery { repo.sessionResumeWindowSec() } returns 300
        repeat(30) {
            clock += 1_000  // stay inside the resume window so renewal, not TTL, ends the session
            orch.ask("вопрос $it")
        }
        // 31st turn: first renewal; the renewed user line carries the handover prefix.
        clock += 1_000
        orch.ask("вопрос 30")
        val firstUser = backend.requests.last().last() as AgentMessage.User
        assertTrue(
            firstUser.content,
            firstUser.content.startsWith("[carried over from the previous session: вопрос 29"),
        )
        // 32nd turn: a big line crosses the byte budget while the last user line still carries
        // the first handover — the second digest must strip that prefix, not re-carry it.
        clock += 1_000
        orch.ask("следующий ${"y".repeat(61_000)}")
        val renewed = backend.requests.last()
        assertEquals(3, renewed.size)  // two system messages + the renewed user line
        val renewedUser = renewed.last() as AgentMessage.User
        assertTrue(
            renewedUser.content,
            renewedUser.content.startsWith("[carried over from the previous session: вопрос 30"),
        )
        val handover = renewedUser.content.substringAfter(": ").substringBefore("]\n")
        assertFalse(handover, handover.contains("carried over from the previous session"))
        assertFalse(handover, handover.contains("вопрос 29"))
    }

    // A trigger belongs to one utterance: a recorded trigger cleared when the mic session ends
    // without an ask must never judge a later, unrelated turn. Without the clear, the stale
    // trigger (gap 0 at send time) would resurrect the dead session.
    @Test fun cleared_trigger_does_not_judge_a_later_turn() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Ок"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        orch.markTriggered(clock)  // the driver re-triggers while the session is still alive...
        orch.clearTrigger()        // ...but the mic session ends with no ask for it
        clock += 120_000           // two minutes later, past the window
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.none { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
    }

    // --- Task 6: fast-path command memory + terse "moving" mode ---

    @Test fun note_action_appears_in_next_ask_request() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно водителя")
        orch.ask("а теперь закрой")
        val msgs = backend.requests.single()
        val nonSystem = msgs.filter { it !is AgentMessage.System }
        assertTrue(nonSystem.first() is AgentMessage.User)
        assertTrue(nonSystem.zipWithNext().none { (a, b) -> a is AgentMessage.Assistant && b is AgentMessage.Assistant })
        assertTrue(msgs.any { it is AgentMessage.User && it.content.contains("открой окно водителя") })
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "[already done: открой окно водителя]" })
        // The fast-path note rides the user line with the English already-done marker.
        assertTrue(
            msgs.any { it is AgentMessage.User && it.content.contains("[already done: открой окно водителя]") },
        )
    }

    @Test fun note_action_survives_within_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно")
        clock += 30_000  // within the 45 s resume window
        orch.ask("закрой")
        val msgs = backend.requests.single()
        val nonSystem = msgs.filter { it !is AgentMessage.System }
        assertTrue(nonSystem.first() is AgentMessage.User)
        assertTrue(msgs.any { it is AgentMessage.User && it.content.contains("открой окно") })
    }

    @Test fun note_action_expires_after_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно")
        clock += 46_000  // past the 45 s resume window
        orch.markTriggered(clock)
        orch.ask("закрой")
        val msgs = backend.requests.single()
        assertTrue(msgs.none { it is AgentMessage.User && it.content.contains("открой окно") })
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content?.contains("открой окно") == true })
    }

    @Test fun stale_history_cleared_before_note_action_appends() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Ок"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")  // populates history + sets lastAnswerAt
        clock += 46_000  // past the 45 s resume window — history is now stale
        orch.noteAction("открыл окно")  // must clear the stale history first, not resurrect it
        orch.ask("а закрой")
        val msgs = backend.requests.last()
        val nonSystem = msgs.filter { it !is AgentMessage.System }
        assertTrue(nonSystem.first() is AgentMessage.User)
        assertTrue(nonSystem.zipWithNext().none { (a, b) -> a is AgentMessage.Assistant && b is AgentMessage.Assistant })
        assertTrue(msgs.none { it is AgentMessage.User && it.content.contains("какой заряд?") })
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "80%" })
        assertTrue(msgs.any { it is AgentMessage.User && it.content.contains("открыл окно") })
    }

    // Pending fast-path notes are bounded (MAX_PENDING_NOTES), never hard-cap-trimmed:
    // history itself only ever grows until a budget renewal. Seed one completed turn first so
    // role alternation is observable: the final request is User -> Assistant -> User, and an
    // assistant -> assistant pair would fail loudly instead of hiding in an empty zip.
    @Test fun pending_notes_keep_last_eight_and_history_stays_append_only() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Было"), answer("Итог"))))
        val orch = orchestrator(backend)
        orch.ask("что было?")
        repeat(25) { orch.noteAction("действие $it") }
        orch.ask("итог")
        val msgs = backend.requests.last()
        val nonSystem = msgs.filter { it !is AgentMessage.System }
        assertEquals("expected User -> Assistant -> User, got $nonSystem", 3, nonSystem.size)
        assertTrue(nonSystem.first() is AgentMessage.User)
        assertTrue(nonSystem[1] is AgentMessage.Assistant)
        assertTrue(nonSystem.last() is AgentMessage.User)
        assertTrue(nonSystem.zipWithNext().none { (a, b) -> a is AgentMessage.Assistant && b is AgentMessage.Assistant })
        val user = nonSystem.last() as AgentMessage.User
        assertTrue(user.content, user.content.contains("действие 24"))
        assertTrue(user.content, user.content.contains("действие 17"))
        assertFalse(user.content, user.content.contains("действие 0"))
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content?.contains("действие") == true })
    }

    @Test fun system_prompt_includes_current_date() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val orch = orchestrator(backend)
        clock = java.util.Calendar.getInstance().apply {
            clear(); set(2026, java.util.Calendar.JULY, 5, 12, 0)
        }.timeInMillis
        orch.ask("что там с зарядом")
        // The date moved out of the cached static block into the second system message.
        // 5 July 2026 is a Sunday; the clock is fixed at local noon so the weekday and the
        // trailing period pin the full U2 contract, not just its prefix.
        val system = backend.requests.single()[1] as AgentMessage.System
        assertTrue(
            "expected full English date line, got: ${system.content.take(60)}",
            system.content.startsWith("Today, 5 July 2026, Sunday."),
        )
        assertFalse(system.content.contains("Сегодня"))
    }

    // The driving hint rides on the user turn, not on the system prompt: system + tools must
    // stay a byte-identical prefix across turns or the provider's prompt cache never hits.
    @Test fun moving_true_tags_the_user_message_not_the_system_prompt() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val movingBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val moving = AgentOrchestrator(movingBackend, tools, repo, isMoving = { true }).also { it.nowMs = { clock } }
        moving.ask("что там с зарядом")
        val parkedBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val parked = AgentOrchestrator(parkedBackend, tools, repo, isMoving = { false }).also { it.nowMs = { clock } }
        parked.ask("что там с зарядом")

        val movingSystem = movingBackend.requests.single().first() as AgentMessage.System
        val parkedSystem = parkedBackend.requests.single().first() as AgentMessage.System
        assertEquals(parkedSystem.content, movingSystem.content)

        val user = movingBackend.requests.single().last() as AgentMessage.User
        assertEquals("что там с зарядом ${timeTag()} ${AgentOrchestrator.MOVING_TAG}", user.content)
    }

    @Test fun moving_false_by_default_leaves_the_user_message_untagged() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val orch = orchestrator(backend)
        orch.ask("что там с зарядом")
        val user = backend.requests.single().last() as AgentMessage.User
        assertEquals("что там с зарядом ${timeTag()}", user.content)
    }

    private fun localClock(hour: Int, minute: Int): Long = java.util.Calendar.getInstance().apply {
        clear(); set(2026, java.util.Calendar.SEPTEMBER, 25, hour, minute)
    }.timeInMillis

    private fun timeTag(): String =
        "(${AgentOrchestrator.TIME_TAG_PREFIX} " +
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(clock)) + ")"

    // The on-car log had the model answer "полночь" at 16:35: it never got the clock.
    @Test fun user_message_carries_local_time() = runTest {
        clock = localClock(16, 35)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("16:35"))))
        orchestrator(backend).ask("сколько времени")
        val user = backend.requests.single().last() as AgentMessage.User
        assertEquals("сколько времени (time 16:35)", user.content)
    }

    // The time changes every minute; the system messages are frozen for the session, so the
    // provider's prompt cache never misses on them. (The day-memory block is frozen too: only a
    // renewal rebuilds it.)
    @Test fun system_messages_carry_no_time_across_turns_of_one_day() = runTest {
        clock = localClock(16, 29)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"), answer("Готово"))))
        val orch = orchestrator(backend)
        coEvery { repo.sessionResumeWindowSec() } returns 300  // one session across the 13-minute gap
        orch.ask("какой заряд")
        clock = localClock(16, 42)
        orch.ask("а погода")
        val first = backend.requests[0].filterIsInstance<AgentMessage.System>()
        val second = backend.requests[1].filterIsInstance<AgentMessage.System>()
        assertEquals(2, first.size)
        assertEquals(first[0], second[0])
        assertEquals(first[1], second[1])
        assertFalse((first + second).any { it.content.contains("16:29") || it.content.contains("16:42") })
        assertEquals("а погода (time 16:42)", (backend.requests[1].last() as AgentMessage.User).content)
    }

    // --- Task 9: tool outcomes journal ---

    @Test fun answer_carries_tool_outcomes() = runTest {
        coEvery { tools.execute(match { it.name == "vehicle_control" }, any()) } returns """{"error":"не выполнено"}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("vehicle_control"), answer("Не получилось"))))
        val r = orchestrator(backend).ask("открой люк") as AgentResult.Answer
        assertEquals(listOf(AgentToolOutcome("vehicle_control", false)), r.tools)
    }

    @Test fun answer_without_tools_has_empty_outcomes() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Привет"))))
        val r = orchestrator(backend).ask("привет") as AgentResult.Answer
        assertEquals(emptyList<AgentToolOutcome>(), r.tools)
    }

    // --- Carried minor from final D1 review (M1): a disabled/unconfigured agent must not
    // swallow NLU traffic during an open follow-up window. ---

    @Test fun disabling_agent_after_question_closes_follow_up_window() = runTest {
        coEvery { repo.isAgentEnabled() } returnsMany listOf(true, false)
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Какое окно, водителя или все?"))))
        val orch = AgentOrchestrator(backend, tools, repo).also { it.nowMs = { clock } }
        orch.ask("открой окно")
        assertTrue(orch.expectsFollowUp())
        orch.ask("да, водителя")  // agent disabled mid-window
        assertFalse(orch.expectsFollowUp())
    }

    // --- Task 4: loop detection ---

    @Test
    fun `third identical tool call is not executed and gets synthetic loop error`() = runTest {
        val call = AgentToolCall("c1", "get_vehicle_state", "{}")
        val executedCalls = mutableListOf<AgentToolCall>()
        coEvery { tools.execute(any(), any()) } answers { executedCalls += firstArg<AgentToolCall>(); """{"soc_percent":80}""" }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call), toolCall(call), toolCall(call), answer("готово"),
        )))
        val result = orchestrator(backend).ask("заряд?")
        assertTrue(result is AgentResult.Answer)
        assertEquals(2, executedCalls.size) // tool executed only twice
        // the 3rd round got a synthetic tool message with an error
        val lastToolMsg = backend.requests.last()
            .filterIsInstance<AgentMessage.Tool>().last()
        assertTrue(lastToolMsg.content.contains("already executed with the same arguments"))
    }

    @Test
    fun `two loop strikes abort the turn`() = runTest {
        val call = AgentToolCall("c1", "get_vehicle_state", "{}")
        coEvery { tools.execute(any(), any()) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call), toolCall(call), toolCall(call), toolCall(call), answer("недостижимо"),
        )))
        val result = orchestrator(backend).ask("заряд?")
        assertTrue(result is AgentResult.Error)
        assertEquals("Модель зациклилась, попробуй переформулировать", (result as AgentResult.Error).message)
    }

    // Fix (Critical, round 1): on the abort branch the assistant tool_calls message for the
    // *current* round was appended to history before the loop-strike check returned, but the
    // paired Tool message for that round's call (and any later calls in the same multi-call
    // round) was never appended. History is an instance field that survives across ask() calls
    // (TTL-gated, not call-gated), so the very next ask() would replay that dangling
    // Assistant(tool_calls=[...]) with no matching Tool message to an OpenAI-compatible backend,
    // which rejects that shape with HTTP 400.
    @Test
    fun `history stays paired after loop abort so the next ask can reuse it`() = runTest {
        val call1 = AgentToolCall("c1", "get_vehicle_state", "{}")
        val call2 = AgentToolCall("c2", "get_vehicle_state", "{}")
        val call3 = AgentToolCall("c3", "get_vehicle_state", "{}")
        val call4 = AgentToolCall("c4", "get_vehicle_state", "{}")
        coEvery { tools.execute(any(), any()) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call1), toolCall(call2), toolCall(call3), toolCall(call4), answer("ок"),
        )))
        val orch = orchestrator(backend)
        assertTrue(orch.ask("заряд?") is AgentResult.Error) // aborts on the 2nd loop strike

        orch.ask("ещё раз") // same clock tick: history survives the TTL and is replayed
        val sentHistory = backend.requests.last()
        val toolCallIds = sentHistory.filterIsInstance<AgentMessage.Assistant>()
            .flatMap { it.toolCalls.map { call -> call.id } }
        val toolMsgIds = sentHistory.filterIsInstance<AgentMessage.Tool>().map { it.toolCallId }
        toolCallIds.forEach { id ->
            assertTrue("tool_call id $id has no paired Tool message in history", toolMsgIds.contains(id))
        }
    }

    @Test
    fun `cancelling ask during a tool round rolls history back before next ask`() = runTest {
        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        coEvery { tools.execute(any(), any()) } coAnswers {
            toolStarted.complete(Unit)
            releaseTool.await()
            """{"ok":true}"""
        }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(AgentToolCall("c1", "vehicle_control", """{"command":"windows_close_all"}""")),
            answer("Готово"),
        )))
        val orch = orchestrator(backend)

        val job = launch { orch.ask("закрой окна") }
        toolStarted.await()
        job.cancelAndJoin()

        orch.ask("повтори")
        val sentHistory = backend.requests.last()
        val toolCallIds = sentHistory.filterIsInstance<AgentMessage.Assistant>()
            .flatMap { it.toolCalls.map { call -> call.id } }
        val toolMsgIds = sentHistory.filterIsInstance<AgentMessage.Tool>().map { it.toolCallId }
        toolCallIds.forEach { id ->
            assertTrue("tool_call id $id has no paired Tool message in history", toolMsgIds.contains(id))
        }
        assertTrue(sentHistory.none { it is AgentMessage.User && it.content.startsWith("закрой окна") })
    }

    @Test
    fun `different arguments are not treated as a repeat and both execute`() = runTest {
        val call1 = AgentToolCall("c1", "get_vehicle_state", """{"section":"battery"}""")
        val call2 = AgentToolCall("c2", "get_vehicle_state", """{"section":"climate"}""")
        val executedCalls = mutableListOf<AgentToolCall>()
        coEvery { tools.execute(any(), any()) } answers { executedCalls += firstArg<AgentToolCall>(); """{"ok":true}""" }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(call1, call2))), answer("готово"),
        )))
        val result = orchestrator(backend).ask("проверь батарею и климат")
        assertTrue(result is AgentResult.Answer)
        assertEquals(2, executedCalls.size)
    }

    // --- Wave K Task 5: per-turn sentence streaming ---

    @Test
    fun `final answer sentences are forwarded and tail is flushed`() = runTest {
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(AgentReply("Заряд 80. Хватит до дома", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Заряд 80. ", "Хватит до дома"))),
        )
        val orch = orchestrator(backend)
        val sentences = mutableListOf<String>()
        val r = orch.ask("заряд", onSentence = { s -> sentences += s })
        assertEquals(listOf("Заряд 80.", "Хватит до дома"), sentences)
        assertEquals("Заряд 80. Хватит до дома", (r as AgentResult.Answer).text)
    }

    @Test
    fun `tool round unterminated tail is spoken and emitted as complete intermediate`() = runTest {
        coEvery { tools.execute(any(), any()) } returns "{}"
        val toolReply = AgentReply(null, listOf(AgentToolCall("c1", "get_vehicle_state", "{}")))
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(toolReply), Result.success(AgentReply("Готово.", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Секунду"), listOf("Готово."))),
        )
        val orch = orchestrator(backend)
        val sentences = mutableListOf<String>()
        val messages = mutableListOf<AssistantMessage>()
        orch.ask("проверь", onMessage = { m -> messages += m }, onSentence = { s -> sentences += s })
        assertEquals(listOf("Секунду", "Готово."), sentences)
        val completes = messages.filter { it.complete }
        assertEquals(2, completes.size)
        assertEquals(AssistantMessageKind.INTERMEDIATE, completes[0].kind)
        assertEquals("Секунду", completes[0].text)
        assertEquals(AssistantMessageKind.FINAL, completes[1].kind)
        assertEquals("Готово.", completes[1].text)
    }

    @Test
    fun `system prompt carries persona block and name`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val identity = { com.bydmate.app.voice.AgentIdentity("Лео", com.bydmate.app.voice.AgentPersona.SNARKY) }
        val orch = AgentOrchestrator(backend, tools, repo, identity = identity).also { it.nowMs = { clock } }
        orch.ask("привет")
        assertEquals(AgentOrchestrator.SYSTEM_PROMPT,
            (backend.requests.single().first() as AgentMessage.System).content)
        val sys = backend.requests.single()[1] as AgentMessage.System
        assertTrue(sys.content.contains("CHARACTER:"))
        assertTrue(sys.content.contains("Your name is Лео"))
        assertTrue(sys.content.contains("tell a joke or funny story"))
        assertFalse(AgentOrchestrator.SYSTEM_PROMPT.contains("CHARACTER"))
    }

    // Driver facts go last, after the persona block: the static prompt and the persona are the
    // cacheable prefix, the memory block is the part that changes when the driver tells us something.
    @Test
    fun `system prompt appends driver memory after the persona block`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val memory = DriverMemory(prefs = null).also { it.remember("Водителя зовут Андрей") }
        val orch = AgentOrchestrator(backend, tools, repo, memoryBlock = { memory.promptBlock() })
            .also { it.nowMs = { clock } }
        orch.ask("привет")
        val sys = (backend.requests.single()[1] as AgentMessage.System).content
        assertTrue(sys.contains("- Водителя зовут Андрей"))
        // "ABOUT THE DRIVER" also occurs inside SYSTEM_PROMPT (the rule that points the model at the
        // section), so pin the section header itself, not the bare words.
        assertTrue(sys.indexOf("ABOUT THE DRIVER (facts") > sys.indexOf("CHARACTER:"))
    }

    // Wave 5: the live history dies when the resume window passes, so an exchange the
    // driver refers to hours later can only come back through the day memory block.
    @Test
    fun `an answered turn comes back in the next prompt on the same day`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val day = DayMemory(prefs = null)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Сто двадцать"), answer("Готово"))))
        val orch = AgentOrchestrator(backend, tools, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.ask("сколько до дома")
        clock += 10 * 60 * 1000L
        orch.ask("а теперь поехали")

        val sys = (backend.requests.last()[1] as AgentMessage.System).content
        assertTrue(sys, sys.contains("сколько до дома"))
        assertTrue(sys, sys.contains("Сто двадцать"))
    }

    @Test
    fun `an automation turn never carries the day memory`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.schemas(includeAutomationTools = false) } returns JSONArray()
        val day = DayMemory(prefs = null)
            .also { it.record("сколько до дома", "Сто двадцать", 1_000_000L) }
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("ок"))))
        val orch = AgentOrchestrator(backend, tools, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.askDetached("утренняя сводка")

        val sys = (backend.requests.single()[1] as AgentMessage.System).content
        assertFalse(sys, sys.contains("сколько до дома"))
    }

    // --- Round A: reply-language directive (AgentIdentity.language) ---

    @Test
    fun `RU identity sends identical system messages to default identity without language directive`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()

        val defaultBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val defaultOrch = AgentOrchestrator(
            defaultBackend, tools, repo,
            identity = { com.bydmate.app.voice.AgentIdentity("", com.bydmate.app.voice.AgentPersona.NAVIGATOR) },
        ).also { it.nowMs = { clock } }
        defaultOrch.ask("какой заряд")

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }
        ruOrch.ask("какой заряд")

        val defaultSys = defaultBackend.requests.single().filterIsInstance<AgentMessage.System>()
        val ruSys = ruBackend.requests.single().filterIsInstance<AgentMessage.System>()
        assertEquals(defaultSys, ruSys)
        assertFalse(ruSys.any { it.content.contains("LANGUAGE:") })
    }

    @Test
    fun `DE identity aligns static system message to German and appends German language directive`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }
        ruOrch.ask("какой заряд")

        val deBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Fertig."))))
        val deOrch = AgentOrchestrator(
            deBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.DE,
                )
            },
        ).also { it.nowMs = { clock } }
        deOrch.ask("wie ist der akku")

        val ruSys = ruBackend.requests.single().filterIsInstance<AgentMessage.System>()
        val deSys = deBackend.requests.single().filterIsInstance<AgentMessage.System>()
        assertEquals(AgentOrchestrator.SYSTEM_PROMPT, ruSys.first().content)
        assertFalse(deSys.first().content.contains("answer in Russian"))
        assertTrue(deSys.first().content.contains("German"))
        val lastSys = deSys.last().content
        assertTrue(lastSys, lastSys.contains("LANGUAGE:"))
        assertTrue(lastSys, lastSys.contains("German"))
        assertTrue(lastSys, lastSys.contains("Reply only in this language"))
    }

    @Test
    fun `online-only language runs agent even when stored switch is off`() = runTest {
        coEvery { repo.isAgentEnabled() } returns false
        coEvery { tools.schemas() } returns JSONArray()

        val plBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Gotowe."))))
        val plOrch = AgentOrchestrator(
            plBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.PL,
                )
            },
        ).also { it.nowMs = { clock } }

        val plResult = plOrch.ask("cześć")
        assertTrue("expected non-Disabled result for PL, got $plResult", plResult !is AgentResult.Disabled)
        assertEquals(AgentResult.Answer("Gotowe."), plResult)
        assertEquals(1, plBackend.requests.size)

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }

        val ruResult = ruOrch.ask("привет")
        assertEquals(AgentResult.Disabled, ruResult)
        assertTrue(ruBackend.requests.isEmpty())
    }
}
