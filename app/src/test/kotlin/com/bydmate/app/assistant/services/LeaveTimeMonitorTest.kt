package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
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
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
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

    private class FakeReadiness(updatedAtMs: Long) : PhoneDataReadiness {
        override val calendarUpdatedAtMs = MutableStateFlow<Long?>(updatedAtMs)
        override fun isPaired(): Boolean = true
        override fun requestRefresh() = Unit
    }

    private class Harness(
        phoneData: PhoneDataReadiness? = null,
    ) {
        var now: Long = P13_T0
        var cardStrings = BriefingCardStrings()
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
            phoneData = phoneData,
            cardText = { cardStrings },
        )

        /** One tick with the car [meters] due north of the event, at [atMs] on both clocks. */
        suspend fun driveTick(atMs: Long, meters: Double) {
            val fix = CarLocation(latitude = 52.10 + meters / 111_320.0, longitude = 5.13)
            feed.location = fix
            signals.update { it.copy(location = fix) }
            moveClockTo(atMs)
            tickMonitor(p13Tick().copy(measuredAtElapsedMs = atMs - P13_T0))
        }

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

        assertNotNull(h.monitor.contribution(P13_T0, h.store))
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
    fun `M2 pending briefing pauses ticks for the phone wait plus composing and queueing`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)
        h.moveClockTo(p13At(9, 10))
        h.monitor.onBriefingPending(P13_T0)

        h.tickMonitor(p13Tick())
        assertTrue("paused while the briefing is pending", h.delivered().isEmpty())

        // 60 s phone wait plus 150 s for voice readiness, composing and the queue.
        h.moveClockTo(p13At(9, 10) + 209_000L)
        h.tickMonitor(p13Tick())
        assertTrue("still paused inside the window", h.delivered().isEmpty())

        h.moveClockTo(p13At(9, 10) + 210_000L)
        h.tickMonitor(p13Tick())
        assertEquals("pause expires after 210 seconds", 1, h.delivered().size)
    }

    // --- H1: travel times arrive after the events ---

    @Test
    fun `H1 the at-start alert waits for travel times published after the events`() = runTest {
        val h = Harness(FakeReadiness(updatedAtMs = P13_T0))
        h.event(startMs = p13At(10, 0), leaveByMs = null, travelMin = null)
        h.startDrive(P13_T0)
        h.settled(P13_T0, accepted = false)
        assertTrue("no travel time yet", h.delivered().isEmpty())

        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 30), travelMin = 24)
        h.moveClockTo(P13_T0 + 20_000L)
        h.tickMonitor(p13Tick())

        assertEquals("start:${eventKey(event)}", h.delivered().single().dedupeKey)
    }

    @Test
    fun `H1 an accepted briefing without the leave line still gets the at-start alert`() = runTest {
        // Only the travel times arrive after the briefing; the calendar stamp doesn't change again.
        val h = Harness(FakeReadiness(updatedAtMs = P13_T0))
        h.event(startMs = p13At(10, 0), leaveByMs = null, travelMin = null)
        h.startDrive(P13_T0)
        h.monitor.onBriefingPending(P13_T0)
        assertNull(h.monitor.contribution(P13_T0, h.store))
        h.settled(P13_T0, accepted = true)

        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 30), travelMin = 24)
        h.moveClockTo(P13_T0 + 20_000L)
        h.tickMonitor(p13Tick())

        assertEquals(listOf("start:${eventKey(event)}"), h.delivered().map { it.dedupeKey })
    }

    @Test
    fun `H1 phone readiness follows the calendar snapshot and not the raw cache`() {
        val rebuiltFrom = MutableStateFlow<Long?>(null)
        val service = mockk<CalendarService> { every { rebuiltFromMs } returns rebuiltFrom }
        val cache = mockk<LinkCalendarCache> { every { updatedAtMs } returns MutableStateFlow(P13_T0) }
        val readiness = CalendarPhoneDataReadiness(mockk(), service, cache)

        assertFalse("cache filled, events not readable yet", readiness.hasCalendarData())

        rebuiltFrom.value = P13_T0
        assertTrue(readiness.hasCalendarData())
    }

    // --- H2: a sleep gap is reported as off and start with one stamp ---

    @Test
    fun `H2 an off stamped like the start does not end the drive in either order`() = runTest {
        for (offFirst in listOf(true, false)) {
            val h = Harness()
            h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
            h.startDrive(p13At(6, 0))
            h.moveClockTo(P13_T0)
            if (offFirst) {
                h.monitor.onSignalEvent(CarSignalEvent.Off(P13_T0))
                h.monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
            } else {
                h.monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
                h.monitor.onSignalEvent(CarSignalEvent.Off(P13_T0))
            }
            h.engine.startDrive(P13_T0)

            h.moveClockTo(p13At(9, 10))
            h.tickMonitor(p13Tick())

            assertEquals("off first = $offFirst", 1, h.delivered().size)
        }
    }

    // --- H3: heading there is a distance trend, not a speed threshold ---

    @Test
    fun `H3 driving to the appointment at 50 kmh from 6 km raises no leave alert`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)

        // One tick per second across the opening of the lead window at 09:10.
        for (second in 0..180) {
            h.driveTick(p13At(9, 8) + second * 1_000L, meters = 6_000.0 - 13.9 * second)
        }

        assertTrue(h.delivered().toString(), h.delivered().isEmpty())
    }

    @Test
    fun `H3 a car standing 6 km away is told when to leave`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)

        for (second in 0..180) h.driveTick(p13At(9, 8) + second * 1_000L, meters = 6_000.0)

        assertEquals(1, h.delivered().size)
    }

    @Test
    fun `H3 a traffic light keeps the car heading there and a long stop does not`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)

        for (second in 0..420) {
            // Drives for 90 s, then stands still.
            h.driveTick(p13At(9, 8) + second * 1_000L, meters = 6_000.0 - 13.9 * minOf(second, 90))
            if (second == 240) assertTrue("2.5 min stop", h.delivered().isEmpty())
        }

        assertEquals("standing for over 5 minutes", 1, h.delivered().size)
    }

    @Test
    fun `H3 turning away from the appointment ends the suppression`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)
        for (second in 0..120) h.driveTick(p13At(9, 8) + second * 1_000L, meters = 6_000.0 - 13.9 * second)
        val closest = 6_000.0 - 13.9 * 120

        h.driveTick(p13At(9, 10) + 30_000L, meters = closest + 500.0)
        assertTrue("a short detour is tolerated", h.delivered().isEmpty())

        h.driveTick(p13At(9, 11), meters = closest + 900.0)
        assertEquals(1, h.delivered().size)
    }

    // --- H5 / D4: a held lead alert is not spoken with wrong minutes ---

    private suspend fun heldLead(h: Harness, atMs: Long): Initiative {
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.startDrive(P13_T0)
        h.moveClockTo(atMs)
        h.tickMonitor(p13Tick())
        return h.engine.engine.pendingSnapshot().single()
    }

    @Test
    fun `H5 a held lead alert with stale minutes is dropped and composed again`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        val pending = heldLead(h, p13At(9, 10))
        assertEquals(p13At(9, 20), pending.expiresAtMs)

        h.moveClockTo(p13At(9, 11))
        assertEquals("one minute off is still spoken", true, pending.isStillValid?.invoke())
        h.moveClockTo(p13At(9, 12))
        assertEquals(false, pending.isStillValid?.invoke())

        h.engine.holds = InitiativeHoldInputs()
        // The first pump drops the stale item; the second sees an empty queue and ends the voice tail.
        h.engine.pump()
        h.engine.pump()
        h.tickMonitor(p13Tick())

        assertEquals("Leave in 8 minutes for Dentist at 10:00. Navigate?", h.delivered().single().text)
    }

    @Test
    fun `D4 a lead alert is invalid once leave-by has passed`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        val pending = heldLead(h, p13At(9, 19) + 30_000L)

        h.moveClockTo(p13At(9, 20))

        assertEquals(false, pending.isStillValid?.invoke())
    }

    // --- M2: the briefing's leave line counts as the alert ---

    @Test
    fun `M2 a leave line spoken in the briefing is not repeated as lead alert`() = runTest {
        val h = Harness()
        h.event(startMs = p13At(9, 30), leaveByMs = p13At(9, 5), travelMin = 24)
        h.startDrive(P13_T0)
        h.monitor.onBriefingPending(P13_T0)
        assertNotNull(h.monitor.contribution(P13_T0, h.store))
        h.settled(P13_T0, accepted = true)

        h.tickMonitor(p13Tick())
        assertTrue("lead phase was in the briefing", h.delivered().isEmpty())

        h.moveClockTo(p13At(9, 5))
        h.tickMonitor(p13Tick())
        assertEquals("Time to leave for Dentist.", h.delivered().single().text)
    }

    // --- L6: card texts follow the app language ---

    @Test
    fun `L6 the navigate button uses the card texts in force when the alert is made`() = runTest {
        val h = Harness()
        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.cardStrings = BriefingCardStrings(navigateButton = "Navigeren", navigateSayPrefix = "Navigeer naar")
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick())

        val button = (h.delivered().single().card as InfoCard).buttons.single()
        assertEquals("Navigeren", button.label)
        assertEquals("Navigeer naar ${event.ref.value}", button.say)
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
