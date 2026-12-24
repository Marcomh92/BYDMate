package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.TurnInput
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Golden call scenarios S55 and S58 (plan Section 5): S55 runs on [AssistantV3GoldenFixture]
 * (missed calls grouped by caller through `call_history` with the two-step `call` callback);
 * S58 runs on [GoldenInitiativeHoldHarness] (a reminder falling due during a 10-minute call:
 * silent card, spoken after the call + 3 s, never dropped), borrowing only the fixture's
 * fixed Friday instant. The incoming-call strip/answer scenarios S56–S57 live in
 * `GoldenIncomingCallTest` (Robolectric, for the announcer's Android context).
 *
 * Logic verified: `CallHistoryTool`/`CallHistoryService` grouping and contact refs, the v2
 * `CallTool` gate, and the real `InitiativeEngine` call hold at the golden layer.
 */
class GoldenCallsTest {

    // `formatClockTime` formats with the JVM default zone; pin Europe/Amsterdam (the plan's
    // fixed instant zone) so S55's grouped `at` is deterministic on any host.
    private var defaultTimeZone: TimeZone? = null

    @Before
    fun pinTimeZone() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(AssistantV3GoldenFixture.AMSTERDAM_TZ)
    }

    @After
    fun restoreTimeZone() {
        defaultTimeZone?.let { TimeZone.setDefault(it) }
    }

    @Test
    fun `S55 missed calls group Anna twice and call back goes needs-confirmation then calling`() = runTest {
        val fixture = AssistantV3GoldenFixture()

        fixture.llm.enqueue { toolCall("call_history", """{"filter":"missed"}""") }
        fixture.llm.enqueueText("Anna, twice, at ten past seven.")
        val historyTurn = fixture.runner.run(TurnInput.voice("Who called me?"))

        val loaded = historyTurn.assertStatus("call_history", "calls")
        val calls = JSONObject(loaded.resultJson).getJSONArray("calls")
        assertEquals(1, calls.length())
        val entry = calls.getJSONObject(0)
        assertEquals(2, entry.getInt("count"))
        assertEquals("Anna de Vries", entry.getString("name"))
        assertEquals("missed", entry.getString("type"))
        // The group entry carries the latest call's time. The seeded call log is this morning
        // 07:05/07:10 (`EvalV3Clock.at(18, 7, x)`), before the Friday 08:41 clock — not the
        // plan appendix example's 14:10, which would be in the future at that instant.
        assertEquals("07:10", entry.getString("at"))
        val ref = entry.getString("ref")
        assertEquals("Anna, twice, at ten past seven.", historyTurn.finalReply)

        fixture.llm.enqueue { toolCall("call", """{"ref":"$ref"}""") }
        fixture.llm.enqueueText("Call Anna de Vries?")
        val askTurn = fixture.runner.run(TurnInput.voice("call her back"))
        askTurn.assertStatus("call", "needs_confirmation")
        askTurn.assertGate("needs_confirmation")
        assertNull("no dial before the yes", askTurn.pendingDial)
        assertTrue(fixture.ports.dialer.dialedNumbers.isEmpty() && fixture.ports.dialer.preflightedNumbers.isEmpty())
        // The Stage shows the confirmation card before the driver answers; without marking it
        // shown the gate re-stages needs_confirmation on the yes turn (an extra model round).
        fixture.markProposalsShown(askTurn)

        fixture.llm.enqueue { toolCall("call", """{"ref":"$ref"}""") }
        val callTurn = fixture.runner.run(TurnInput.voice("yes"))
        callTurn.assertStatus("call", "calling")
        assertTrue(callTurn.startedCall)
        val pending = callTurn.pendingDial
        assertNotNull(pending)
        assertEquals("+31 6 1111 4821", pending!!.number)
        // The callback targets the grouped call-log entry itself, not a port default.
        assertEquals(fixture.ports.v3State.callLog.first().number, pending.number)
        assertEquals(fixture.ports.v3State.callLog.first().name, pending.name)
        assertEquals("Anna de Vries", pending.name)
        assertTrue("the tool itself never dials", fixture.ports.dialer.dialedNumbers.isEmpty())
        fixture.assertHistoryValid("S55")
    }

    @Test
    fun `S58 reminder due during a ten-minute call shows its card silently and speaks after plus three seconds`() = runTest {
        val harness = GoldenInitiativeHoldHarness(startMs = AssistantV3GoldenFixture.FRI_T0)
        harness.engine.onSignalEvent(
            com.bydmate.app.assistant.signals.CarSignalEvent.Start(
                atMs = AssistantV3GoldenFixture.FRI_T0,
                firstDriveOfDay = false,
            ),
        )
        // Shared 10-minute call-hold script (silent card once, never dropped, tail armed).
        harness.runTenMinuteCallHold("rem-s58", "Reminder: call mom")

        // The tail is exactly 3 s: one millisecond early is still held, on time it speaks once.
        harness.now += 2_999L
        assertEquals(null, harness.engine.tick())
        harness.now += 1L
        assertEquals("rem-s58", harness.engine.tick()?.id)
        assertEquals(1, harness.delivered.size)
        assertTrue(harness.delivered.single().first.text.contains("call mom"))
        assertTrue(harness.engine.pendingSnapshot().isEmpty())
    }
}
