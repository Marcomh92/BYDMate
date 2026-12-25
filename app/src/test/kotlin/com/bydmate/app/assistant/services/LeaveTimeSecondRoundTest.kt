package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second take-over round of [LeaveTimeMonitor]: F1 (an earlier event still without travel time),
 * F2 (time-critical alerts and alerts dropped unspoken), L-c (elapsed-time waits), L-d (car clock
 * stepped back) and L-i (no second mention of an announced event).
 */
class LeaveTimeSecondRoundTest {

    private class Harness {
        var now: Long = P13_T0
        var elapsed: Long = 0L
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLeave(true)
            setProactiveLeaveLeadMin(10)
        }
        val engine = P13EngineHarness()
        val store = EntityStore()
        var events: List<Entity.Event> = emptyList()

        val monitor = LeaveTimeMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = P13FeedHandle().feed,
            signals = engine.signals,
            calendarService = p13CalendarService(events = { events }),
            navStore = NavigationStateStore(),
            conversationStore = RunnerFixture(tools = realTools(FakePorts())).store,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
            elapsedClock = { elapsed },
        )

        fun event(
            id: String,
            startMs: Long,
            leaveByMs: Long?,
            travelMin: Int? = leaveByMs?.let { 20 },
        ): Entity.Event = p13Event(
            store = store,
            eventId = id,
            startMs = startMs,
            leaveByMs = leaveByMs,
            travelMin = travelMin,
        )

        /** Both clocks move together, as they do without a phone offset correction. */
        fun moveTo(ms: Long) {
            elapsed += ms - now
            now = ms
            engine.now = ms
        }

        suspend fun startDrive() {
            engine.startDrive(now)
            monitor.onSignalEvent(CarSignalEvent.Start(now, firstDriveOfDay = false))
        }

        suspend fun tick() {
            monitor.onTick(p13Tick())
            engine.pump()
        }

        suspend fun settled(accepted: Boolean) {
            monitor.onBriefingSettled(P13_T0, accepted)
            engine.pump()
        }

        /** Delivers an unrelated P2 item, which opens the gap for everything after it. */
        suspend fun openGap() {
            engine.engine.submit(Initiative(id = "filler-$now", kind = InitiativeKind.BREAK, text = "filler"))
            engine.pump()
        }

        fun keys() = engine.deliverer.delivered.map { it.first.dedupeKey }.filterNot { it == null }
    }

    private fun Harness.pendingAndLater(): Pair<Entity.Event, Entity.Event> {
        val earlier = event("evt-early", p13At(9, 40), leaveByMs = null)
        val later = event("evt-late", p13At(10, 10), leaveByMs = p13At(9, 45))
        events = listOf(earlier, later)
        return earlier to later
    }

    @Test
    fun `F1 the at-start alert waits for an earlier event that lacks its travel time`() = runTest {
        val h = Harness()
        val (_, later) = h.pendingAndLater()
        h.startDrive()
        h.settled(accepted = false)
        assertTrue("the later event must not take the start", h.keys().isEmpty())

        val earlier = h.event("evt-early", p13At(9, 40), leaveByMs = p13At(9, 25))
        h.events = listOf(earlier, later)
        h.moveTo(P13_T0 + 20_000L)
        h.tick()

        assertEquals(listOf("start:${eventKey(earlier)}"), h.keys())
    }

    @Test
    fun `F1 after two minutes without that travel time the later event is announced`() = runTest {
        val h = Harness()
        val (_, later) = h.pendingAndLater()
        h.startDrive()
        h.settled(accepted = false)

        h.moveTo(P13_T0 + 119_000L)
        h.tick()
        assertTrue(h.keys().isEmpty())

        h.moveTo(P13_T0 + 120_000L)
        h.tick()
        assertEquals(listOf("start:${eventKey(later)}"), h.keys())
    }

    @Test
    fun `F1 the briefing gets no leave line while an earlier event lacks its travel time`() = runTest {
        val h = Harness()
        val (_, later) = h.pendingAndLater()
        h.startDrive()

        assertNull(h.monitor.contribution(P13_T0, h.store))

        h.events = listOf(h.event("evt-early", p13At(9, 40), leaveByMs = p13At(9, 25)), later)
        assertNotNull(h.monitor.contribution(P13_T0, h.store))
    }

    @Test
    fun `F2 the at-start and the due alert do not wait for the gap`() = runTest {
        val h = Harness()
        val event = h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 30))
        h.events = listOf(event)
        h.startDrive()
        h.openGap()

        h.settled(accepted = false)
        assertEquals(listOf("start:${eventKey(event)}"), h.keys())

        // A second event's "time to leave" right after another item.
        val second = h.event("evt-2", p13At(10, 30), leaveByMs = p13At(9, 50))
        h.events = listOf(second)
        h.moveTo(p13At(9, 49))
        h.openGap()
        h.moveTo(p13At(9, 51))
        h.tick()

        assertEquals("due:${eventKey(second)}", h.keys().last())
    }

    @Test
    fun `F2 the lead alert is still held by the gap`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 30)))
        h.startDrive()
        h.moveTo(p13At(9, 19))
        h.openGap()

        h.moveTo(p13At(9, 21))
        h.tick()

        assertTrue(h.keys().isEmpty())
        assertEquals(1, h.engine.engine.pendingSnapshot().size)
    }

    @Test
    fun `F2 an at-start alert that expired during a call is offered again`() = runTest {
        val h = Harness()
        val event = h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 30))
        h.events = listOf(event)
        h.startDrive()
        h.engine.holds = InitiativeHoldInputs(callActive = true)
        h.settled(accepted = false)

        h.moveTo(P13_T0 + 6 * 60_000L)
        h.engine.pump()
        assertTrue("expired unspoken", h.engine.engine.pendingSnapshot().isEmpty())

        h.engine.holds = InitiativeHoldInputs()
        h.tick()
        h.moveTo(h.now + 4_000L)
        h.engine.pump()

        assertEquals(listOf("start:${eventKey(event)}"), h.keys())
    }

    @Test
    fun `F2 a lead alert dropped at car off is composed again on the next tick`() = runTest {
        val h = Harness()
        val event = h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 30))
        h.events = listOf(event)
        h.startDrive()
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.moveTo(p13At(9, 20))
        h.tick()

        // Only the engine sees this off: the monitor's drive state stays, so only the drop releases.
        h.engine.engine.onSignalEvent(CarSignalEvent.Off(h.now))
        h.engine.holds = InitiativeHoldInputs()
        h.engine.pump()
        h.moveTo(p13At(9, 21))
        h.tick()

        assertEquals(listOf("lead:${eventKey(event)}"), h.keys())
    }

    @Test
    fun `L-c a wall clock jump does not end the wait for travel times`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(10, 0), leaveByMs = null))
        h.startDrive()
        h.settled(accepted = false)

        // The phone offset jumps the wall clock 3 minutes; 5 seconds really passed.
        h.now += 3 * 60_000L
        h.engine.now = h.now
        h.elapsed += 5_000L
        h.tick()
        val event = h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 30))
        h.events = listOf(event)
        h.tick()

        assertEquals(listOf("start:${eventKey(event)}"), h.keys())
    }

    @Test
    fun `L-c a wall clock jump does not end the briefing pause`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 20)))
        h.startDrive()
        h.monitor.onBriefingPending(P13_T0)

        h.now = p13At(9, 12)
        h.engine.now = h.now
        h.elapsed += 1_000L
        h.tick()

        assertTrue(h.keys().isEmpty())
    }

    @Test
    fun `L-d an off stamped before a start seen on the signal flow ends the drive`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 20)))
        h.startDrive()
        h.monitor.onSignalEvent(CarSignalEvent.Off(P13_T0 - 60_000L))

        h.moveTo(p13At(9, 12))
        h.tick()

        assertTrue(h.keys().isEmpty())
    }

    @Test
    fun `L-d a drive opened by the briefing alone ignores the previous drives late off`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(10, 0), leaveByMs = p13At(9, 20)))
        h.engine.startDrive(P13_T0)
        h.monitor.onBriefingPending(P13_T0)
        h.monitor.onSignalEvent(CarSignalEvent.Off(P13_T0 - 60_000L))
        h.settled(accepted = false)

        assertEquals(1, h.keys().size)
    }

    @Test
    fun `L-i an event named by a lead alert gets no briefing leave line`() = runTest {
        val h = Harness()
        h.events = listOf(h.event("evt-1", p13At(9, 30), leaveByMs = p13At(9, 5)))
        h.startDrive()
        h.tick()
        assertEquals("lead already spoken", 1, h.keys().size)

        assertNull(h.monitor.contribution(P13_T0, h.store))
        h.settled(accepted = false)
        assertEquals("nor a standalone at-start alert", 1, h.keys().size)
    }
}
