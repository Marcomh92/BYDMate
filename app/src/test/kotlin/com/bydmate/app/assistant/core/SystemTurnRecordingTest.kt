package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.assistant.llm.LlmToolChoice
import com.bydmate.app.assistant.testkit.ScriptedLlm
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U1 SYSTEM turns (plan Section 4.8.5, AV-20): a template turn is recorded as spoken with
 * exactly the trigger and the spoken reply in history, a composed turn that times out falls
 * back to its template, and a failing template records the trigger plus the failure while the
 * initiative stays retryable (never DELIVERED).
 */
class SystemTurnRecordingTest {

    private fun fixture(llm: ScriptedLlm = ScriptedLlm()) =
        RunnerFixture(tools = realTools(FakePorts()), llm = llm)

    private fun historyText(fixture: RunnerFixture): List<String> =
        fixture.store.current()!!.history.map {
            when (it) {
                is LlmMessage.User -> it.content
                is LlmMessage.Assistant -> it.content ?: ""
                is LlmMessage.Tool -> it.content
                is LlmMessage.System -> it.content
            }
        }

    @Test
    fun `template system turn records trigger and spoken reply and runs no tools`() = runTest {
        val fixture = fixture()
        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "Your reminder is due",
                kind = "reminder",
                spokenTemplate = "Reminder: call the plumber",
            ),
        )

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Reminder: call the plumber", output.finalReply)
        assertTrue(output.toolOutcomes.isEmpty())
        assertTrue(output.surfaces.isEmpty())

        val history = historyText(fixture)
        assertTrue(history.any { it.contains("<system_trigger") && it.contains("Your reminder is due") })
        val assistant = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Reminder: call the plumber", assistant.content)
        assertTrue("template reply must be recorded as spoken", assistant.spoken)
    }

    @Test
    fun `template system turn renders the exact trigger element with kind and sorted attributes`() = runTest {
        val fixture = fixture()

        fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "Leave now for the dentist",
                kind = "leave_time",
                attributes = mapOf("event" to "e1", "by" to "09:05"),
                spokenTemplate = "Leave now",
            ),
        )

        val history = historyText(fixture)
        assertTrue(
            "exact Appendix B trigger expected in $history",
            history.any {
                it.contains("<system_trigger kind=\"leave_time\" by=\"09:05\" event=\"e1\">Leave now for the dentist</system_trigger>")
            },
        )
    }

    @Test
    fun `a system turn does not mark driver activity or reset the idle timer`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueText("Hello.")
        val fixture = fixture(llm)
        val idleMs = fixture.settings.idleMinutes() * 60_000L

        fixture.runner.run(TurnInput.voice("hello"))
        val conversation = fixture.store.current()!!
        assertEquals(0L, conversation.lastActivityAtMs)

        // Almost at the idle deadline a SYSTEM (proactive) turn reuses the conversation but
        // must leave the activity time untouched.
        fixture.advanceAll(idleMs - 60_000L)
        fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "Your reminder is due",
                kind = "reminder",
                spokenTemplate = "Reminder spoken",
            ),
        )
        assertEquals(conversation.id, fixture.store.current()!!.id)
        assertEquals(
            "SYSTEM turn must not touch last activity",
            0L,
            fixture.store.current()!!.lastActivityAtMs,
        )

        // Past the original deadline the conversation expires: the SYSTEM turns never
        // extended it.
        fixture.advanceAll(61_000L)
        val next = fixture.store.acquire()
        assertNotEquals(conversation.id, next.id)
    }

    @Test
    fun `store acquire without activity marking expires on the original deadline`() {
        val fixture = fixture()
        val idleMs = fixture.settings.idleMinutes() * 60_000L
        val first = fixture.store.acquire(now = 1_000L)
        assertEquals(1_000L, first.lastActivityAtMs)

        val reused = fixture.store.acquire(now = 1_000L + idleMs - 1L, markActivity = false)
        assertEquals(first.id, reused.id)
        assertEquals(1_000L, reused.lastActivityAtMs)

        val expired = fixture.store.acquire(now = 1_000L + idleMs + 1L, markActivity = false)
        assertNotEquals(first.id, expired.id)
    }

    @Test
    fun `store acquire with activity marking extends the idle deadline`() {
        val fixture = fixture()
        val idleMs = fixture.settings.idleMinutes() * 60_000L
        val first = fixture.store.acquire(now = 1_000L)

        val touched = fixture.store.acquire(now = 1_000L + idleMs - 1L, markActivity = true)
        assertEquals(first.id, touched.id)
        assertEquals(1_000L + idleMs - 1L, touched.lastActivityAtMs)

        val stillLive = fixture.store.acquire(now = 1_000L + idleMs + 1L, markActivity = false)
        assertEquals("activity marking must have extended the deadline", first.id, stillLive.id)
    }

    @Test
    fun `composed system turn speaks the llm reply`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueText("Composed briefing text")
        val fixture = fixture(llm)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "compose the briefing",
                kind = "briefing",
                spokenTemplate = "Template fallback",
                composed = true,
            ),
        )

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Composed briefing text", output.finalReply)
        assertTrue(llm.requests.single().toolNames.isEmpty())
        assertEquals(LlmToolChoice.None, llm.requests.single().toolChoice)

        val history = fixture.store.current()!!.history
        assertTrue(history.filterIsInstance<LlmMessage.User>().any { it.content.contains("<system_trigger") })
        val assistant = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Composed briefing text", assistant.content)
        assertTrue("composed reply must be recorded as spoken", assistant.spoken)
    }

    @Test
    fun `composed round never executes tool calls a misbehaving llm returns`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueToolCalls(
            listOf(LlmToolCall("c1", "call", """{"ref":"p1"}""")),
        )
        val fixture = fixture(llm)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "compose the briefing",
                kind = "briefing",
                spokenTemplate = "Template fallback",
                composed = true,
            ),
        )

        assertEquals(LlmToolChoice.None, llm.requests.single().toolChoice)
        assertTrue("no tool call may execute in a composed SYSTEM round", output.toolOutcomes.isEmpty())
        // A tool-call reply carries no spoken text: the template fallback is spoken instead.
        assertEquals("Template fallback", output.finalReply)
        val assistant = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Template fallback", assistant.content)
        assertTrue(assistant.spoken)
    }

    @Test
    fun `composed timeout falls back to the template`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueue(
            com.bydmate.app.assistant.testkit.ScriptedResponse.text(
                "too late",
                delayBeforeMs = AssistantBudgets.COMPOSED_SYSTEM_TIMEOUT_MS + 60_000L,
            ),
        )
        val fixture = fixture(llm)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "compose the briefing",
                kind = "briefing",
                spokenTemplate = "Template fallback",
                composed = true,
            ),
        )

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Template fallback", output.finalReply)

        val history = fixture.store.current()!!.history
        assertTrue(history.filterIsInstance<LlmMessage.User>().any { it.content.contains("<system_trigger") })
        val assistant = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Template fallback", assistant.content)
        assertTrue("the timeout fallback must be recorded as spoken", assistant.spoken)
    }

    @Test
    fun `failing template records the trigger and the failure not a spoken reply`() = runTest {
        val fixture = fixture()

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(text = "due reminder", kind = "reminder"),
        )

        assertEquals(TurnOutcome.FAILED, output.outcome)
        val history = historyText(fixture)
        assertTrue(history.any { it.contains("due reminder") })
        assertTrue(
            "no spoken assistant reply may be recorded for a failed template",
            fixture.store.current()!!.history.filterIsInstance<LlmMessage.Assistant>().none { it.spoken },
        )
    }

    @Test
    fun `composed llm error with a template falls back to the template`() = runTest {
        val llm = ScriptedLlm()
        llm.enqueueError(LlmError.Network())
        val fixture = fixture(llm)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "compose",
                kind = "briefing",
                spokenTemplate = "Template fallback",
                composed = true,
            ),
        )

        assertEquals("Template fallback", output.finalReply)

        val history = fixture.store.current()!!.history
        assertTrue(history.filterIsInstance<LlmMessage.User>().any { it.content.contains("<system_trigger") })
        val assistant = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Template fallback", assistant.content)
        assertTrue("the error fallback must be recorded as spoken", assistant.spoken)
    }
}
