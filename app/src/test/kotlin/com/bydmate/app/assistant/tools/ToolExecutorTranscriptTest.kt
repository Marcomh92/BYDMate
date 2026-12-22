package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeTool
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1-B tool-failure reporting: [ToolExecutor] reports every failed result to its failure
 * callback exactly once and before the trailing outcome, a deliberate `contacts_loading`
 * answer is never reported as a failure, a throwing callback cannot change results, and
 * [ToolAttemptRunner] captures each attempt (result, error kind, duration) for the transcript.
 */
class ToolExecutorTranscriptTest {

    private enum class ProbeStatus { BROKEN, FOUND }

    @Test
    fun `contacts_loading is not reported as a tool failure`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val tool = ContactDetailsTool(ports.contacts)
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())
        val failures = ArrayList<ToolResult>()

        val outcomes = executor.execute(
            calls = listOf(ToolCall("1", "contact_details", """{"query":"Anna"}""")),
            ctx = ScopeFixture().context(),
            onFailure = { _, result, _ -> failures += result },
        )

        assertEquals("contacts_loading", outcomes.single().status)
        assertTrue("a deliberate loading answer must not reach the failure callback", failures.isEmpty())
    }

    @Test
    fun `an ordinary failure is reported once before its outcome`() = runTest {
        val tool = fakeTool("broken_read") { handler = { _, _ -> ToolResult.fail(ProbeStatus.BROKEN) } }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())
        val events = ArrayList<String>()

        val outcomes = executor.execute(
            calls = listOf(ToolCall("1", "broken_read")),
            ctx = ScopeFixture().context(),
            onFailure = { call, result, durationMs ->
                events += "failure:${call.id}:${result.status}:$durationMs"
            },
            onOutcome = { outcome -> events += "outcome:${outcome.call.id}:${outcome.status}" },
        )

        assertEquals("broken", outcomes.single().status)
        assertEquals(listOf("failure:1:broken:0", "outcome:1:broken"), events)
    }

    @Test
    fun `a successful result is never reported to the failure callback`() = runTest {
        val tool = fakeTool("happy_read")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())
        val failures = ArrayList<ToolResult>()

        val outcomes = executor.execute(
            calls = listOf(ToolCall("1", "happy_read")),
            ctx = ScopeFixture().context(),
            onFailure = { _, result, _ -> failures += result },
        )

        assertTrue(outcomes.single().ok)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `an unknown tool failure is reported before its outcome`() = runTest {
        val tool = fakeTool("known_read")
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())
        val events = ArrayList<String>()

        val outcomes = executor.execute(
            calls = listOf(ToolCall("9", "ghost_read")),
            ctx = ScopeFixture().context(),
            onFailure = { call, result, _ -> events += "failure:${call.id}:${result.status}" },
            onOutcome = { outcome -> events += "outcome:${outcome.call.id}:${outcome.status}" },
        )

        assertEquals("unknown_tool", outcomes.single().status)
        assertEquals(listOf("failure:9:unknown_tool", "outcome:9:unknown_tool"), events)
    }

    @Test
    fun `a failed attempt that succeeds on retry is reported once and the success is not`() = runTest {
        var attempts = 0
        val tool = fakeTool("flaky_read") {
            handler = { _, _ ->
                attempts += 1
                if (attempts == 1) ToolResult.timeout() else ToolResult.ok(ProbeStatus.FOUND)
            }
        }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())
        val failures = ArrayList<String>()

        val outcomes = executor.execute(
            calls = listOf(ToolCall("1", "flaky_read")),
            ctx = ScopeFixture().context(),
            onFailure = { _, result, _ -> failures += result.status },
        )

        assertTrue(outcomes.single().ok)
        assertEquals(2, tool.executionCount)
        assertEquals(
            "only the failed first attempt is a failure; the final result is not double-reported",
            listOf("timeout"),
            failures,
        )
    }

    @Test
    fun `a throwing failure callback never changes the executor result`() = runTest {
        val tool = fakeTool("broken_read") { handler = { _, _ -> ToolResult.fail(ProbeStatus.BROKEN) } }
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool), clock = FakeClock())

        val outcomes = executor.execute(
            calls = listOf(ToolCall("1", "broken_read")),
            ctx = ScopeFixture().context(),
            onFailure = { _, _, _ -> throw IllegalStateException("sink exploded") },
        )

        assertEquals("broken", outcomes.single().status)
        assertFalse(outcomes.single().ok)
        assertEquals(1, tool.executionCount)
    }

    @Test
    fun `the constructor failure callback is the fallback and a per-batch callback overrides it`() = runTest {
        val tool = fakeTool("broken_read") { handler = { _, _ -> ToolResult.fail(ProbeStatus.BROKEN) } }
        val constructorFailures = ArrayList<String>()
        val batchFailures = ArrayList<String>()
        val executor = ToolExecutor(
            registry = TestToolRegistry.build(tool),
            clock = FakeClock(),
            onToolFailure = { _, result, _ -> constructorFailures += result.status },
        )

        executor.execute(listOf(ToolCall("1", "broken_read")), ScopeFixture().context())
        assertEquals(listOf("broken"), constructorFailures)

        executor.execute(
            calls = listOf(ToolCall("2", "broken_read")),
            ctx = ScopeFixture().context(),
            onFailure = { _, result, _ -> batchFailures += result.status },
        )
        assertEquals(listOf("broken"), batchFailures)
        assertEquals("the per-batch callback replaces the constructor callback", listOf("broken"), constructorFailures)
    }

    @Test
    fun `attempt captures carry call result error kind and duration for exception then success`() = runTest {
        var executions = 0
        val tool = fakeTool("exploding_read") {
            handler = { _, _ ->
                executions += 1
                if (executions == 1) error("boom") else ToolResult.ok(ProbeStatus.FOUND)
            }
        }
        val captures = ArrayList<ToolAttemptCapture>()
        val call = ToolCall("7", "exploding_read")

        val result = ToolAttemptRunner(FakeClock()).run(
            call = call,
            tool = tool,
            args = validatedArgs(tool, "{}"),
            ctx = ScopeFixture().context(),
            onAttempt = { capture -> captures += capture },
        )

        assertEquals("found", result.status)
        assertEquals(listOf(1, 2), captures.map { it.attempt })
        assertTrue(captures.all { it.call == call })
        assertEquals(listOf("internal_error", "found"), captures.map { it.result.status })
        assertEquals(listOf("IllegalStateException", null), captures.map { it.errorKind })
        assertEquals(listOf(0L, 0L), captures.map { it.durationMs })
    }
}
