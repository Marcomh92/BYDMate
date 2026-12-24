package com.bydmate.app.assistant.capabilities.phone

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.ports.CallHistoryFilter
import com.bydmate.app.assistant.ports.CallHistoryQueryResult
import com.bydmate.app.assistant.services.CallHistoryService
import com.bydmate.app.assistant.services.PbapCallHistoryRead
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.PhoneCallLogEntry
import com.bydmate.app.phonelink.PhoneCallType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P12-T1 (plan Section 4.7.1): a `call_history` ref is a contact entity the unchanged
 * two-step `call` flow dials after confirmation; a hidden caller ref has no number and
 * `call{ref}` answers `no_number` without touching the dialer.
 */
class CallHistoryCallBackTest {

    private fun readyCaps(): LinkCapabilities = LinkCapabilities(
        capabilities = mapOf(
            LinkCallsSource.CAPABILITY to LinkCapability(version = 1, state = LinkCapabilityStatus.READY),
        ),
    )

    private fun serviceWith(entry: PhoneCallLogEntry): CallHistoryService = CallHistoryService(
        settings = AssistantSettings(FakeSharedPreferences()),
        capabilities = { readyCaps() },
        link = { LinkResult.Ok(listOf(entry)) },
        pbap = { _, _ -> PbapCallHistoryRead.Unavailable },
    )

    private fun missed(
        number: String?,
        name: String?,
    ): PhoneCallLogEntry = PhoneCallLogEntry(
        callId = "m1",
        type = PhoneCallType.MISSED,
        tsMs = 3_600_000L,
        durationS = 0,
        isNew = true,
        number = number,
        name = name,
    )

    @Test
    fun `call back by ref needs confirmation first then dials the stored number`() = runTest {
        val scope = ScopeFixture()
        val ports = FakePorts()
        val service = serviceWith(missed("+31 6 1234 4821", "Anna de Vries"))
        val loaded = service.query(CallHistoryFilter.MISSED, 10, scope.entities, scope.turnId)
            as CallHistoryQueryResult.Loaded
        val ref = loaded.entries.single().ref
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val asked = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), scope.context())
        assertEquals("needs_confirmation", asked.status)
        assertNull(scope.scope.pendingDial())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())

        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        val next = scope.nextTurn()
        val called = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())

        assertEquals("calling", called.status)
        assertTrue(called.endsTurn)
        val pending = next.scope.pendingDial()
        assertNotNull(pending)
        assertEquals("+31 6 1234 4821", pending!!.number)
        assertEquals("Anna de Vries", pending.name)
        assertTrue("the tool itself never dials", ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `hidden caller ref answers no_number and never reaches the dialer`() = runTest {
        val scope = ScopeFixture()
        val ports = FakePorts()
        val service = serviceWith(missed(number = null, name = null))
        val loaded = service.query(CallHistoryFilter.MISSED, 10, scope.entities, scope.turnId)
            as CallHistoryQueryResult.Loaded
        val ref = loaded.entries.single().ref
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), scope.context())

        assertEquals("no_number", result.status)
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(ports.dialer.dialedNumbers.isEmpty())
        assertNull(scope.scope.pendingDial())
    }
}
