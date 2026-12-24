package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.NavSignals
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P13-U2 leave-time monitor (plan Section 4.9.2, S61): at-start standalone delivery via the
 * briefing seam, lead-time and after-leave-by phases with per-phase dedupe, candidate exclusions,
 * briefing-pending pause, and the route-matching matrix (assistant routes by sourceRef/coords,
 * Maps routes by normalized text). Adversary angles: exact 90-minute and 300 m boundaries,
 * invitation text leaking into trusted lines, repeated ticks, and a new drive re-arming phases.
 */
class LeaveTimeMonitorTest {

    private class Harness {
        var now: Long = P13_T0
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLeave(true)
            setProactiveLeaveLeadMin(10)
        }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val store = EntityStore()
        var events: List<Entity.Event> = emptyList()
        val calendar = p13CalendarService(events = { events })
        val navStore = NavigationStateStore()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        var hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot()

        val monitor = LeaveTimeMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            calendarService = calendar,
            navStore = navStore,
            conversationStore = conversations,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { hubSnapshot },
        )

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        suspend fun startDrive(atMs: Long) {
            moveClockTo(atMs)
            engine.startDrive(atMs)
            monitor.onSignalEvent(CarSignalEvent.Start(atMs, firstDriveOfDay = false))
        }

        suspend fun endDrive(atMs: Long) {
            moveClockTo(atMs)
            engine.engine.onSignalEvent(CarSignalEvent.Off(atMs))
            monitor.onSignalEvent(CarSignalEvent.Off(atMs))
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }

        suspend fun tickMonitor(tick: com.bydmate.app.assistant.signals.CarSignalsTick) {
            monitor.onTick(tick)
            engine.pump()
        }

        suspend fun settled(atMs: Long, accepted: Boolean) {
            monitor.onBriefingSettled(atMs, accepted = accepted)
            engine.pump()
        }

        @Suppress("LongParameterList") // test factory: every field is a scenario knob
        fun event(
            startMs: Long = p13At(9, 30),
            endMs: Long? = startMs + 1_800_000L,
            leaveByMs: Long? = p13At(9, 5),
            travelMin: Int? = 24,
            title: String = "Dentist",
            location: String? = "Dentist Practice 1",
            lat: Double? = 52.10,
            lon: Double? = 5.13,
            online: Boolean = false,
            allDay: Boolean = false,
            status: EventStatus = EventStatus.CONFIRMED,
            kind: EventItemKind = EventItemKind.EVENT,
            organizerIsDriver: Boolean = true,
            attendees: List<Entity.Attendee> = emptyList(),
        ): Entity.Event = p13Event(
            store = store,
            startMs = startMs,
            endMs = endMs,
            leaveByMs = leaveByMs,
            travelMin = travelMin,
            title = title,
            location = location,
            lat = lat,
            lon = lon,
            online = online,
            allDay = allDay,
            status = status,
            kind = kind,
            organizerIsDriver = organizerIsDriver,
            attendees = attendees,
        ).also { events = listOf(it) }
    }

    @Test
    fun `at-start standalone delivers once when the briefing settled without it`() = runTest {
        val h = Harness()
        val event = h.event()
        h.startDrive(P13_T0)

        h.settled(P13_T0, accepted = false)
        h.settled(P13_T0, accepted = false)

        val delivered = h.delivered()
        assertEquals(1, delivered.size)
        val initiative = delivered.single()
        assertEquals(InitiativeKind.LEAVE_TIME, initiative.kind)
        assertEquals("start:${eventKey(event)}", initiative.dedupeKey)
        assertEquals("Dentist at 09:30 is 24 minutes away. Navigate?", initiative.text)
        assertEquals(event.ref.value, initiative.triggerAttributes["event"])
        assertTrue(initiative.asksQuestion)
    }

    @Test
    fun `at-start standalone is suppressed when the briefing accepted the merged line`() = runTest {
        val h = Harness()
        h.event()
        h.startDrive(P13_T0)

        h.settled(P13_T0, accepted = true)

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `contribution for an own event carries title place and leave detail`() = runTest {
        val h = Harness()
        h.event()

        val contribution = h.monitor.contribution(P13_T0, h.store)

        assertNotNull(contribution)
        assertTrue(contribution!!.triggerLine.contains("Dentist"))
        assertTrue(contribution.triggerLine.contains("24 min away"))
        assertTrue(contribution.untrustedBlocks.isEmpty())
        assertTrue(contribution.spoken.endsWith("Navigate?"))
    }

    @Test
    fun `contribution for an invitation keeps title and place untrusted and sanitized`() = runTest {
        val h = Harness()
        h.event(
            title = "Secret <Party>",
            location = "Hidden \"Place\"",
            organizerIsDriver = false,
            attendees = listOf(Entity.Attendee("Jan Inviter")),
        )

        val contribution = h.monitor.contribution(P13_T0, h.store)

        assertNotNull(contribution)
        assertFalse("title must not be trusted", contribution!!.triggerLine.contains("Secret"))
        assertFalse("place must not be trusted", contribution.triggerLine.contains("Hidden"))
        assertEquals(1, contribution.untrustedBlocks.size)
        val block = contribution.untrustedBlocks.single()
        assertTrue(block.contains("title:"))
        assertTrue(block.contains("(Party)"))
        assertFalse("raw angle brackets are sanitized", block.contains("<Party>"))
        assertFalse(block.contains("\"Place\""))
    }

    @Test
    fun `at-start candidate exclusions each suppress the contribution`() = runTest {
        suspend fun case(name: String, build: Harness.() -> Unit) {
            val h = Harness()
            h.build()
            assertNull("$name must not contribute", contributionOf(h))
        }

        case("online event") { event(online = true) }
        case("all-day event") { event(allDay = true) }
        case("cancelled event") { event(status = EventStatus.CANCELLED) }
        case("reminder item") { event(kind = EventItemKind.REMINDER) }
        case("missing travel time") { event(travelMin = null) }
        case("zero travel time") { event(travelMin = 0) }
        case("already started") { event(startMs = p13At(8, 59)) }
        case("beyond the ninety minute window") { event(startMs = p13At(10, 31)) }
    }

    @Test
    fun `at-start window includes exactly ninety minutes`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 30), leaveByMs = p13At(10, 0))

        assertNotNull(h.monitor.contribution(P13_T0, h.store))
    }

    @Test
    fun `car already within three hundred meters of the event suppresses at-start`() = runTest {
        val h = Harness()
        h.event()
        val atEvent = CarLocation(latitude = 52.10, longitude = 5.13)
        h.signals.update { it.copy(location = atEvent) }
        h.feed.location = atEvent

        assertNull(h.monitor.contribution(P13_T0, h.store))
    }

    @Test
    fun `assistant route to the event by sourceRef suppresses the contribution`() = runTest {
        val h = Harness()
        val event = h.event()
        h.navStore.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Somewhere else",
                waypoints = emptyList(),
                startedAtMs = P13_T0,
                sourceRef = eventKey(event),
            ),
        )

        assertNull(h.monitor.contribution(P13_T0, h.store))
    }

    @Test
    fun `car radius edge suppresses inside three hundred meters and contributes beyond`() = runTest {
        val h = Harness()
        h.event()

        val inside = CarLocation(latitude = 52.10 + 0.002, longitude = 5.13)
        h.signals.update { it.copy(location = inside) }
        h.feed.location = inside
        assertNull("about 222 m from the event", h.monitor.contribution(P13_T0, h.store))

        val outside = CarLocation(latitude = 52.10 + 0.003, longitude = 5.13)
        h.signals.update { it.copy(location = outside) }
        h.feed.location = outside
        assertNotNull("about 334 m from the event", h.monitor.contribution(P13_T0, h.store))
    }

    @Test
    fun `leave feature off suppresses contribution standalone and ticks`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.settings.setProactiveLeave(false)
        h.startDrive(P13_T0)

        assertNull(h.monitor.contribution(P13_T0, h.store))
        h.settled(P13_T0, accepted = false)
        h.moveClockTo(p13At(9, 25))
        h.tickMonitor(p13Tick())

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `lead then due phases fire once each in order`() = runTest {
        val h = Harness()
        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 9))
        h.tickMonitor(p13Tick())
        assertTrue("before the lead window", h.delivered().isEmpty())

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick())
        h.tickMonitor(p13Tick())
        val afterLead = h.delivered()
        assertEquals(1, afterLead.size)
        assertEquals("lead:${eventKey(event)}", afterLead.single().dedupeKey)
        assertEquals("Leave in 10 minutes for Dentist at 10:00. Navigate?", afterLead.single().text)

        h.moveClockTo(p13At(9, 21))
        h.tickMonitor(p13Tick())
        h.tickMonitor(p13Tick())
        val afterDue = h.delivered()
        assertEquals(2, afterDue.size)
        assertEquals("due:${eventKey(event)}", afterDue.last().dedupeKey)
        assertEquals("Time to leave for Dentist.", afterDue.last().text)
    }

    @Test
    fun `lead phase re-arms on a new drive`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)
        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick())
        assertEquals(1, h.delivered().size)

        h.endDrive(p13At(9, 12))
        h.startDrive(p13At(9, 14))
        h.tickMonitor(p13Tick())

        assertEquals("lead fires again on the next drive", 2, h.delivered().size)
    }

    @Test
    fun `pending briefing pauses ticks for at most thirty seconds`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)
        h.moveClockTo(p13At(9, 10))
        h.monitor.onBriefingPending(P13_T0)

        h.tickMonitor(p13Tick())
        assertTrue("paused while the briefing is pending", h.delivered().isEmpty())

        h.moveClockTo(p13At(9, 10) + 29_000L)
        h.tickMonitor(p13Tick())
        assertTrue("still paused inside the window", h.delivered().isEmpty())

        h.moveClockTo(p13At(9, 10) + 30_000L)
        h.tickMonitor(p13Tick())
        assertEquals("pause expires at thirty seconds", 1, h.delivered().size)
    }

    @Test
    fun `maps route to the event by text suppresses the tick candidate`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)
        h.moveClockTo(p13At(9, 10))

        h.tickMonitor(
            p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1, Amsterdam")),
        )

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `route goes to event matrix`() {
        val h = Harness()
        val event = h.event()
        val key = eventKey(event)
        val nav = NavRouteState(destination = "", etaSeconds = 0, active = false)

        fun route(
            lat: Double? = null,
            lon: Double? = null,
            sourceRef: String? = null,
            destination: String = "Somewhere else",
        ) = NavigationStateStore.Route(
            providerId = "google",
            destination = destination,
            waypoints = emptyList(),
            startedAtMs = P13_T0,
            destinationLat = lat,
            destinationLon = lon,
            sourceRef = sourceRef,
        )

        assertTrue(
            "sourceRef match wins regardless of coords",
            routeGoesToEvent(route(lat = 0.0, lon = 0.0, sourceRef = key), nav, event),
        )
        assertTrue(
            "coords within 300 m match",
            routeGoesToEvent(route(lat = 52.10 + 0.002, lon = 5.13), nav, event),
        )
        assertFalse(
            "coords beyond 300 m do not match",
            routeGoesToEvent(route(lat = 52.10 + 0.003, lon = 5.13), nav, event),
        )
        assertFalse(
            "an assistant route never matches by text",
            routeGoesToEvent(route(destination = "Dentist Practice 1"), nav, event),
        )
        assertTrue(
            "maps text matches normalized",
            routeGoesToEvent(null, nav.copy(destination = "  dentist   practice 1 "), event),
        )
        assertTrue(
            "maps text containment matches",
            routeGoesToEvent(null, nav.copy(destination = "Dentist Practice 1, Amsterdam"), event),
        )
        assertFalse(
            "unrelated maps text does not match",
            routeGoesToEvent(null, nav.copy(destination = "Home"), event),
        )
        assertFalse(
            "blank maps destination does not match",
            routeGoesToEvent(null, nav, event),
        )
    }

    private suspend fun contributionOf(h: Harness): BriefingLeaveStart? =
        h.monitor.contribution(P13_T0, h.store)
}
