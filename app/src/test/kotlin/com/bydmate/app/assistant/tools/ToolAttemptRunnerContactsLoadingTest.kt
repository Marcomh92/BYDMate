package com.bydmate.app.assistant.tools

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.golden.assertStatus
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.testkit.TestToolRegistry
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D1.4 at the executor choke point: `contacts_loading` is a deliberate non-terminal answer,
 * so the single READ retry must not fire for it - unlike the transient `timeout` status,
 * which is retried once. Each test counts actual port searches through the real
 * [ToolAttemptRunner] wiring (`TestToolRegistry.executor` + `ScopeFixture.context`).
 */
class ToolAttemptRunnerContactsLoadingTest {

    @Test
    fun `contacts_loading is returned without a retry`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val tool = ContactDetailsTool(ports.contacts)
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val scope = ScopeFixture()

        val outcomes = executor.execute(
            listOf(ToolCall("1", "contact_details", """{"query":"Anna"}""")),
            scope.context(),
        )

        assertEquals("contacts_loading", outcomes.single().status)
        assertEquals(
            "a loading phonebook must be searched exactly once per tool call",
            1,
            ports.contacts.searchQueries.size,
        )
    }

    @Test
    fun `transient timeout status is retried once as before`() = runTest {
        val ports = FakePorts()
        ports.contacts.failure = PortFailure.TIMEOUT
        val tool = ContactDetailsTool(ports.contacts)
        val executor = TestToolRegistry.executor(TestToolRegistry.build(tool))
        val scope = ScopeFixture()

        val outcomes = executor.execute(
            listOf(ToolCall("1", "contact_details", """{"query":"Anna"}""")),
            scope.context(),
        )

        assertEquals("timeout", outcomes.single().status)
        assertEquals(
            "the transient timeout keeps its single retry",
            2,
            ports.contacts.searchQueries.size,
        )
    }

    // TurnRunner non-terminal list (D1.4): a contacts_loading result must not end the
    // turn; the model gets another round to tell the driver and offer a retry.
    @Test
    fun `turn continues after a contacts_loading result`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val fixture = RunnerFixture(tools = listOf(ContactDetailsTool(ports.contacts)))
        fixture.llm.enqueue {
            toolCall("contact_details", """{"query":"Anna"}""")
        }
        fixture.llm.enqueueText("The contacts are still loading; try again in a few seconds.")

        val output = fixture.runner.run(TurnInput.voice("How do I reach Anna?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertEquals(
            "contacts_loading is non-terminal, so a second model round runs",
            2,
            fixture.llm.requestCount,
        )
        output.assertStatus("contact_details", "contacts_loading")
        assertEquals(
            "the driver hears the loading reply, not a failure phrase",
            "The contacts are still loading; try again in a few seconds.",
            output.finalReply,
        )
        assertEquals("one search for the whole turn (no executor retry)", 1, ports.contacts.searchQueries.size)
    }
}
