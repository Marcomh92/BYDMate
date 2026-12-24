package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolChoice
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * History validity guard (plan AV-07, P1-T1): every committed assistant message with tool
 * calls is followed by exactly one tool result per call, in call order — after completed,
 * failed and cancelled turns alike. History never lies about what ran.
 *
 * P14-U3C (plan Section 7, "history validity, including SYSTEM turns") adds the SYSTEM
 * angles: a template SYSTEM turn, a composed SYSTEM turn and a failing template SYSTEM
 * turn interleaved after a completed tool round must leave the earlier pairing intact —
 * the `<system_trigger>` user message never becomes a stray tool result, and no SYSTEM
 * assistant reply ever carries unexecuted tool calls.
 */
class HistoryValidityTest {

    private fun assertHistoryValid(history: List<LlmMessage>, label: String) {
        val matchedToolIndexes = mutableSetOf<Int>()
        for ((index, message) in history.withIndex()) {
            if (message !is LlmMessage.Assistant || message.toolCalls.isEmpty()) continue
            val following = history.drop(index + 1).take(message.toolCalls.size)
            assertEquals(
                "$label: assistant at $index has ${message.toolCalls.size} calls",
                message.toolCalls.size,
                following.count { it is LlmMessage.Tool },
            )
            val expectedIds = message.toolCalls.map { it.id }
            val actualIds = following.filterIsInstance<LlmMessage.Tool>().map { it.toolCallId }
            assertEquals("$label: tool results after index $index must be in call order", expectedIds, actualIds)
            assertTrue(
                "$label: stray tool result after the window of assistant at $index",
                history.getOrNull(index + 1 + message.toolCalls.size) !is LlmMessage.Tool,
            )
            for (offset in message.toolCalls.indices) matchedToolIndexes += index + 1 + offset
        }
        history.forEachIndexed { index, message ->
            if (message is LlmMessage.Tool) {
                assertTrue("$label: orphan tool result at $index", index in matchedToolIndexes)
            }
        }
    }

    @Test
    fun `completed parallel tool turn commits one result per call in order`() = runTest {
        val ports = FakePorts()
        val fixture = RunnerFixture(realTools(ports))
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
            toolCall("get_weather", """{}""")
        }
        fixture.llm.enqueueText("Centraal is the nearest, open until 23:00.")

        val output = fixture.runner.run(TurnInput.voice("Is the Albert Heijn open and what is the weather?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val history = fixture.store.current()!!.history
        assertHistoryValid(history, "completed turn")
        val toolResults = history.filterIsInstance<LlmMessage.Tool>()
        assertEquals(2, toolResults.size)
    }

    @Test
    fun `failed second round keeps the first round tool results committed`() = runTest {
        val ports = FakePorts()
        val fixture = RunnerFixture(realTools(ports))
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueError(LlmError.Network())

        val output = fixture.runner.run(TurnInput.voice("Any Albert Heijn open?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertHistoryValid(fixture.store.current()!!.history, "failed turn")
    }

    @Test
    fun `http 400 failure on the second round keeps the first round tool results validly paired`() = runTest {
        // D1 eval-support angle: a terminal HTTP 400 mid-turn (after a completed tool round)
        // must fail the turn WITHOUT corrupting history — the first round's tool results stay
        // committed and paired, no orphan or synthetic result appears, and the redacted body
        // rides in the round trace for the eval printout.
        val ports = FakePorts()
        val fixture = RunnerFixture(realTools(ports))
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueError(
            LlmError.Http(400, body = "provider rejected the request sk-live-secret-123456"),
        )

        val output = fixture.runner.run(TurnInput.voice("Any Albert Heijn open?"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertHistoryValid(fixture.store.current()!!.history, "http 400 second round")
        val toolResults = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>()
        assertEquals("only the first round's result is committed", 1, toolResults.size)
        val body = output.trace.rounds.lastOrNull()?.httpBody
        assertNotNull("the failed round trace carries the http body for eval output", body)
        assertFalse("secrets never reach the trace body", body!!.contains("sk-live"))
    }

    @Test
    fun `cancelled turn commits executed calls with synthetic cancelled results`() = runTest {
        val ports = FakePorts()
        ports.places.searchDelayMs = 60_000L
        val fixture = RunnerFixture(realTools(ports))
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        val job = async {
            fixture.runner.run(TurnInput.voice("Find an Albert Heijn."))
        }
        testScheduler.runCurrent()
        job.cancel()
        // The cancelled job discards its result (await throws JobCancellationException);
        // the AV-07 commit is observable in the conversation history instead.
        runCatching { job.await() }

        assertHistoryValid(fixture.store.current()!!.history, "cancelled turn")
        val results = fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>()
        assertEquals(1, results.size)
        assertTrue(
            "Unexecuted call must be committed as cancelled: $results",
            results.single().content.contains("\"status\":\"cancelled\""),
        )
    }

    /** One completed voice tool round whose pairing every SYSTEM angle below must preserve. */
    private suspend fun completedToolRound(fixture: RunnerFixture) {
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        fixture.llm.enqueueText("Centraal is the nearest.")
        val output = fixture.runner.run(TurnInput.voice("Any Albert Heijn open?"))
        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertHistoryValid(fixture.store.current()!!.history, "seed tool round")
        assertEquals(1, fixture.store.current()!!.history.filterIsInstance<LlmMessage.Tool>().size)
    }

    @Test
    fun `template system turn after a tool round keeps history validly paired`() = runTest {
        val fixture = RunnerFixture(realTools(FakePorts()))
        completedToolRound(fixture)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "Leave now for the dentist",
                kind = "leave_time",
                attributes = mapOf("event" to "e1"),
                spokenTemplate = "Leave now for the dentist",
            ),
        )

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val history = fixture.store.current()!!.history
        assertHistoryValid(history, "template SYSTEM after tool round")
        assertEquals("SYSTEM turn executes no tools", 1, history.filterIsInstance<LlmMessage.Tool>().size)
        val triggerIndex = history.indexOfFirst {
            it is LlmMessage.User && it.content.contains("<system_trigger kind=\"leave_time\" event=\"e1\">")
        }
        assertTrue("the <system_trigger> user message is committed", triggerIndex >= 0)
        val spoken = history.getOrNull(triggerIndex + 1) as? LlmMessage.Assistant
        assertEquals("template reply follows the trigger", "Leave now for the dentist", spoken?.content)
        assertTrue("template reply is recorded spoken", spoken?.spoken == true)
        assertTrue("SYSTEM assistant carries no tool calls", spoken?.toolCalls?.isEmpty() == true)
    }

    @Test
    fun `composed system turn after a tool round keeps history validly paired`() = runTest {
        val ports = FakePorts()
        val fixture = RunnerFixture(realTools(ports))
        completedToolRound(fixture)
        fixture.llm.enqueueText("Composed reminder wording.")

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(
                text = "Your reminder is due",
                kind = "reminder",
                spokenTemplate = "Reminder: call the plumber",
                composed = true,
            ),
        )

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals("Composed reminder wording.", output.finalReply)
        assertTrue("composed round offers no tools", fixture.llm.lastRequest().toolNames.isEmpty())
        assertEquals(
            "composed round forces tool_choice none (plan Section 4.10 item 1)",
            LlmToolChoice.None,
            fixture.llm.lastRequest().toolChoice,
        )
        val history = fixture.store.current()!!.history
        assertHistoryValid(history, "composed SYSTEM after tool round")
        assertEquals("composed SYSTEM executes no tools", 1, history.filterIsInstance<LlmMessage.Tool>().size)
        val assistant = history.filterIsInstance<LlmMessage.Assistant>().last()
        assertEquals("Composed reminder wording.", assistant.content)
        assertTrue("composed reply carries no tool calls", assistant.toolCalls.isEmpty())
    }

    @Test
    fun `failing template system turn after a tool round keeps the earlier pairing intact`() = runTest {
        val fixture = RunnerFixture(realTools(FakePorts()))
        completedToolRound(fixture)

        val output = fixture.runner.run(
            TurnInput.SystemTrigger(text = "due reminder", kind = "reminder"),
        )

        assertEquals(TurnOutcome.FAILED, output.outcome)
        val history = fixture.store.current()!!.history
        assertHistoryValid(history, "failing SYSTEM after tool round")
        assertEquals("the seed tool result is the only one", 1, history.filterIsInstance<LlmMessage.Tool>().size)
        assertTrue(
            "the failed trigger is still recorded",
            history.filterIsInstance<LlmMessage.User>().any { it.content.contains("<system_trigger") },
        )
        assertTrue(
            "a failed template records no spoken SYSTEM reply",
            history.filterIsInstance<LlmMessage.Assistant>().none { it.spoken && it.content == "due reminder" },
        )
    }
}
