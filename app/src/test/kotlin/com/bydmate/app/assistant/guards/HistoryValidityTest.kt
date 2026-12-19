package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.assistant.llm.LlmMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * History validity guard (plan AV-07, P1-T1): every committed assistant message with tool
 * calls is followed by exactly one tool result per call, in call order — after completed,
 * failed and cancelled turns alike. History never lies about what ran.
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
}
