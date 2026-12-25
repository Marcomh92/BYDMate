package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13LinkContactsHandle
import com.bydmate.app.assistant.testkit.P13LinkMessagesHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Contact
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Second take-over round, F2: running late skips the gap, dies when no longer late, is re-offered. */
class RunningLateSecondRoundTest {

    private class Harness {
        var now: Long = P13_T0
        private val settings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLate(true)
            setProactiveLateMin(5)
        }
        val engine = P13EngineHarness()
        private val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        private val navStore = NavigationStateStore()
        private val event = p13Event(
            store = EntityStore(),
            startMs = p13At(9, 30),
            organizerName = "Jan",
            organizerIsDriver = false,
        )
        private val messages = P13LinkMessagesHandle(
            LinkResult.Ok(
                listOf(
                    PhoneRoute(
                        threadId = "thread-9",
                        app = "whatsapp",
                        appLabel = "WhatsApp",
                        kind = PhoneRouteKind.SAVED,
                        match = PhoneRouteMatch.NAME,
                        ageMin = 12,
                    ),
                ),
            ),
        )
        private val monitor = RunningLateMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = P13FeedHandle().feed,
            signals = engine.signals,
            calendarService = p13CalendarService(events = { listOf(event) }),
            navStore = navStore,
            travelTime = P13TravelTimePort(),
            conversationStore = conversations,
            linkMessages = messages.source,
            linkContacts = P13LinkContactsHandle().source,
            clock = { now },
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
        )

        init {
            p13Contact(conversations.acquire(markActivity = false).entityStore, "Jan", listOf("+31612345678"))
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = event.location.orEmpty(),
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    sourceRef = eventKey(event),
                ),
            )
        }

        fun moveTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        suspend fun startDrive() {
            engine.startDrive(P13_T0)
            monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
        }

        suspend fun tick(etaSeconds: Int) {
            monitor.onTick(p13Tick(nav = NavSignals(guidanceActive = true, etaSeconds = etaSeconds)))
            engine.pump()
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }
    }

    @Test
    fun `F2 running late does not wait for the gap`() = runTest {
        val h = Harness()
        h.startDrive()
        h.engine.engine.submit(Initiative(id = "filler", kind = InitiativeKind.BREAK, text = "filler"))
        h.engine.pump()

        h.tick(etaSeconds = 2400)

        assertEquals(InitiativeKind.RUNNING_LATE, h.delivered().last().kind)
    }

    @Test
    fun `F2 a held running late alert is stale once the driver is no longer late`() = runTest {
        val h = Harness()
        h.startDrive()
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.tick(etaSeconds = 2400)
        val pending = h.engine.engine.pendingSnapshot().single()
        assertEquals(true, pending.isStillValid?.invoke())

        h.tick(etaSeconds = 600)

        assertEquals(false, pending.isStillValid?.invoke())
    }

    @Test
    fun `F2 a running late alert that expired unspoken is offered again with its message`() = runTest {
        val h = Harness()
        h.startDrive()
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.tick(etaSeconds = 2400)

        h.moveTo(P13_T0 + 4 * 60_000L)
        h.engine.pump()
        h.engine.holds = InitiativeHoldInputs()
        h.tick(etaSeconds = 2400)
        h.moveTo(h.now + 3_000L)
        h.engine.pump()

        assertNotNull("the staged message was given up and staged anew", h.delivered().single().offer)
    }
}
