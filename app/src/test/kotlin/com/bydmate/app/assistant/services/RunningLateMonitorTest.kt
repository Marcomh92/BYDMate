package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePlaceSearchPort
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.stage.PhraseCatalog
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
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.phonelink.PhoneSelfStatus
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P13-U2 running-late monitor (plan Section 4.9.3, S62): strict threshold, ETA from route facts
 * versus the five-minute recompute cache, the ten-minute repeat-growth rule, ended/declined
 * exclusions, sourceRef priority, and the offer ladder (registered message proposal, SMS
 * fallback, call offer, plain alert) localized in the driver's voice language.
 */
class RunningLateMonitorTest {

    private class Harness(
        lang: VoiceLanguage = VoiceLanguage.EN,
        cache: LinkCalendarCache? = null,
        placeSearch: PlaceSearchPort? = null,
    ) {
        var now: Long = P13_T0
        var hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot()
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(lang)
            setProactiveLate(true)
            setProactiveLateMin(5)
        }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val store = EntityStore()
        var events: List<Entity.Event> = emptyList()
        val upcomingCalls = mutableListOf<Long>()
        val calendar = p13CalendarService(events = { events }, calls = upcomingCalls)
        val navStore = NavigationStateStore()
        val travelTime = P13TravelTimePort()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        val linkMessages = P13LinkMessagesHandle()
        val linkContacts = P13LinkContactsHandle()

        val monitor = RunningLateMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            calendarService = calendar,
            navStore = navStore,
            travelTime = travelTime,
            conversationStore = conversations,
            linkMessages = linkMessages.source,
            linkContacts = linkContacts.source,
            contactsPort = null,
            placeSearch = placeSearch,
            calendarCache = cache,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { hubSnapshot },
        )

        /** One tick of a destination-less Maps route with the car at [carLat] due north of the event. */
        suspend fun headingTick(atElapsedMs: Long, carLat: Double, routeMeters: Int) {
            val fix = CarLocation(latitude = carLat, longitude = 5.13)
            feed.location = fix
            signals.update { it.copy(location = fix) }
            moveClockTo(P13_T0 + atElapsedMs)
            val nav = NavSignals(guidanceActive = true, etaSeconds = 2400, totalDistanceMeters = routeMeters)
            tickMonitor(p13Tick(nav = nav).copy(measuredAtElapsedMs = atElapsedMs))
        }

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        suspend fun startDrive(atMs: Long = P13_T0) {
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

        @Suppress("LongParameterList") // test factory: every field is a scenario knob
        fun event(
            eventId: String = "evt-1",
            title: String = "Dentist",
            startMs: Long = p13At(9, 30),
            endMs: Long? = startMs + 3_600_000L,
            location: String? = "Dentist Practice 1",
            organizerName: String? = null,
            organizerIsDriver: Boolean = true,
            attendees: List<Entity.Attendee> = emptyList(),
        ): Entity.Event = p13Event(
            store = store,
            eventId = eventId,
            title = title,
            startMs = startMs,
            endMs = endMs,
            location = location,
            organizerName = organizerName,
            organizerIsDriver = organizerIsDriver,
            attendees = attendees,
        )

        fun seedContact(name: String, number: String): Entity.Contact {
            val conversation = conversations.acquire(markActivity = false)
            return p13Contact(conversation.entityStore, name, listOf(number))
        }

        fun assistantRouteTo(event: Entity.Event) {
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = event.location.orEmpty(),
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    destinationLat = event.lat,
                    destinationLon = event.lon,
                    sourceRef = eventKey(event),
                ),
            )
        }

        fun tick(etaSeconds: Int, destination: String = "Dentist Practice 1", guiding: Boolean = true) =
            p13Tick(
                nav = NavSignals(
                    guidanceActive = guiding,
                    destination = destination,
                    etaSeconds = etaSeconds,
                ),
            )
    }

    private fun whatsappRoute() = PhoneRoute(
        threadId = "thread-9",
        app = "whatsapp",
        appLabel = "WhatsApp",
        kind = PhoneRouteKind.SAVED,
        match = PhoneRouteMatch.NAME,
        ageMin = 12,
    )

    @Test
    fun `late alert registers a message proposal for the organizer`() = runTest {
        val h = Harness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(listOf(whatsappRoute()))
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val delivered = h.delivered()
        assertEquals(1, delivered.size)
        val initiative = delivered.single()
        assertEquals(InitiativeKind.RUNNING_LATE, initiative.kind)
        assertEquals(eventKey(event), initiative.dedupeKey)
        assertEquals(600_000L, initiative.lateByMs)
        assertEquals("x1", initiative.offer?.proposalRef)
        // D-9: organizer Jan is not the driver, so the event is third-party and the trusted
        // spoken sentence uses the neutral label; the real title rides in untrusted blocks.
        assertEquals(
            "You'll be about 10 minutes late for your appointment. " +
                "Send Jan a message that you're running late?",
            initiative.text,
        )
        assertTrue(initiative.triggerText.contains("ETA 09:40, 10 min after the start."))
        assertTrue(initiative.triggerText.contains("x1 = message to Jan"))
        assertTrue(initiative.triggerText.contains("via WhatsApp"))
        assertTrue(initiative.triggerText.contains("\"I'll be about 10 minutes late.\""))
        assertEquals(
            listOf("Jan" to listOf("+31612345678")),
            h.linkMessages.routesCalls,
        )
    }

    @Test
    fun `attendee resolves to a message proposal when the organizer is the driver`() = runTest {
        val h = Harness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(
            organizerName = "Me",
            organizerIsDriver = true,
            attendees = listOf(Entity.Attendee("Jan")),
        )
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(listOf(whatsappRoute()))
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertEquals("x1", initiative.offer?.proposalRef)
        assertTrue(initiative.text.contains("Send Jan a message"))
        assertEquals(listOf("Jan" to listOf("+31612345678")), h.linkMessages.routesCalls)
        assertEquals("upcoming is asked at the monitor clock", P13_T0, h.upcomingCalls.first())
    }

    @Test
    fun `driver as organizer is never offered a message about themselves`() = runTest {
        val h = Harness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = true)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(listOf(whatsappRoute()))
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertNull(initiative.offer)
        assertEquals("You'll be about 10 minutes late for Dentist.", initiative.text)
        assertTrue("no route lookup for the driver", h.linkMessages.routesCalls.isEmpty())
    }

    @Test
    fun `message proposal text follows the driver voice language`() = runTest {
        val h = Harness(lang = VoiceLanguage.ES)
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(listOf(whatsappRoute()))
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        // Spanish frame from the phrase catalog; the title slot is the D-9 neutral label
        // (third-party organizer Jan), not the real event title.
        assertTrue(initiative.text, initiative.text.contains("Llegarás unos 10 minutos tarde a tu cita."))
        assertTrue(initiative.triggerText.contains("\"Llegaré unos 10 minutos tarde.\""))
        assertEquals("x1", initiative.offer?.proposalRef)
    }

    @Test
    fun `sms fallback registers a proposal when no route exists`() = runTest {
        val h = Harness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(emptyList())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertEquals("x1", initiative.offer?.proposalRef)
        assertTrue(initiative.triggerText.contains("as a text message"))
    }

    @Test
    fun `call offer when a contact resolves but no message plan exists`() = runTest {
        val h = Harness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.settings.setMessagesSmsFallback(false)
        h.linkMessages.routesResult = LinkResult.Ok(emptyList())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertNull(initiative.offer)
        // D-9 neutral label again: third-party organizer Jan, never the real title spoken.
        assertEquals(
            "You'll be about 10 minutes late for your appointment. Want me to call them?",
            initiative.text,
        )
        assertTrue(initiative.triggerText.contains("Offer to call Jan."))
    }

    @Test
    fun `plain alert when nobody resolves`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertNull(initiative.offer)
        assertEquals("You'll be about 10 minutes late for Dentist.", initiative.text)
        assertEquals("ETA 09:40, 10 min after the start.", initiative.triggerText)
    }

    @Test
    fun `threshold is strict at exactly five minutes late`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2100))
        assertTrue("exactly at the threshold must not alert", h.delivered().isEmpty())

        h.tickMonitor(h.tick(etaSeconds = 2101))
        val initiative = h.delivered().single()
        assertTrue(initiative.text.contains("6 minutes late for Dentist"))
    }

    @Test
    fun `repeat alert requires at least ten minutes of growth`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))
        assertEquals(1, h.delivered().size)

        h.moveClockTo(p13At(9, 5))
        h.tickMonitor(h.tick(etaSeconds = 2400))
        assertEquals("five minutes of growth is not enough", 1, h.delivered().size)

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(h.tick(etaSeconds = 2400))
        val delivered = h.delivered()
        assertEquals("ten minutes of growth alerts again", 2, delivered.size)
        assertTrue(delivered.last().text.contains("20 minutes late"))
    }

    @Test
    fun `eta recompute is cached for five minutes then re-fetched`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.travelTime.minutes = 40
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 0))
        assertEquals(1, h.delivered().size)
        assertEquals(1, h.travelTime.requests.size)
        val destination = h.travelTime.lastDestination() as RouteDestination.Coordinates
        assertEquals(52.10, destination.lat, 0.000001)
        assertEquals(5.13, destination.lon, 0.000001)
        assertEquals("Dentist Practice 1", destination.label)

        h.tickMonitor(h.tick(etaSeconds = 0))
        assertEquals("fresh cache serves the second tick", 1, h.travelTime.requests.size)

        h.moveClockTo(p13At(9, 5))
        h.tickMonitor(h.tick(etaSeconds = 0))
        assertEquals("cache is stale at exactly five minutes", 2, h.travelTime.requests.size)
        assertEquals("five minutes of growth stays throttled", 1, h.delivered().size)

        h.travelTime.minutes = 60
        h.moveClockTo(p13At(9, 12))
        h.tickMonitor(h.tick(etaSeconds = 0))
        assertEquals(3, h.travelTime.requests.size)
        assertEquals("large growth alerts again", 2, h.delivered().size)
    }

    @Test
    fun `missing route eta and a failing recompute stay silent`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.travelTime.minutes = null
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 0))

        assertTrue(h.delivered().isEmpty())
        assertEquals("the failing estimate was still asked once", 1, h.travelTime.requests.size)
    }

    @Test
    fun `ended event never alerts`() = runTest {
        val h = Harness()
        val event = h.event(startMs = p13At(8, 30), endMs = p13At(8, 59))
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 3600))

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `not navigating never alerts`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400, guiding = false))
        // Also not navigating: a blank-destination tick with guidance off. (With guidance on,
        // O-4 would infer this single plausible appointment from the destination-less route,
        // which is a different scenario than the not-navigating one pinned here.)
        h.tickMonitor(h.tick(etaSeconds = 2400, destination = "", guiding = false))

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `sourceRef match wins over the nearer event at the same place`() = runTest {
        val h = Harness()
        val dentist = h.event(eventId = "evt-1", title = "Dentist", startMs = p13At(9, 30))
        val dinner = h.event(eventId = "evt-2", title = "Dinner", startMs = p13At(10, 30))
        h.events = listOf(dentist, dinner)
        h.assistantRouteTo(dinner)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 5800))

        val initiative = h.delivered().single()
        assertTrue(initiative.text.contains("late for Dinner"))
        assertEquals(eventKey(dinner), initiative.dedupeKey)
    }

    @Test
    fun `new drive resets the repeat throttle`() = runTest {
        val h = Harness()
        val event = h.event()
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()
        h.tickMonitor(h.tick(etaSeconds = 2400))
        assertEquals(1, h.delivered().size)

        h.endDrive(p13At(9, 3))
        h.startDrive(p13At(9, 4))
        h.tickMonitor(h.tick(etaSeconds = 2400))

        assertEquals(2, h.delivered().size)
    }

    @Test
    fun `declined cache event is excluded while an accepted one alerts`() = runTest {
        fun cacheEvent(selfStatus: PhoneSelfStatus): PhoneEvent = PhoneEvent(
            eventId = "evt-cache",
            calendarId = "cal-1",
            title = "Dentist",
            beginMs = p13At(9, 30),
            endMs = p13At(10, 30),
            allDay = false,
            location = "Dentist Practice 1",
            online = false,
            status = PhoneEventStatus.CONFIRMED,
            selfStatus = selfStatus,
            organizer = PhoneOrganizer(name = "Me", self = true),
            attendees = emptyList(),
            attendeeCount = 0,
            recurring = false,
            availability = PhoneAvailability.BUSY,
            kind = PhoneItemKind.EVENT,
            hasNotes = false,
        )

        fun cacheOf(events: List<PhoneEvent>): LinkCalendarCache = mockk {
            every { this@mockk.events } returns MutableStateFlow(events)
            every { calendars } returns MutableStateFlow(emptyList())
        }

        val declined = Harness(cache = cacheOf(listOf(cacheEvent(PhoneSelfStatus.DECLINED))))
        declined.startDrive()
        declined.tickMonitor(declined.tick(etaSeconds = 2400))
        assertTrue("declined cache event must not alert", declined.delivered().isEmpty())

        val accepted = Harness(cache = cacheOf(listOf(cacheEvent(PhoneSelfStatus.ACCEPTED))))
        accepted.startDrive()
        accepted.tickMonitor(accepted.tick(etaSeconds = 2400))
        assertEquals(1, accepted.delivered().size)
        assertTrue(accepted.delivered().single().text.contains("late for Dentist"))
    }

    // --- B1: a destination-less route names an appointment only when the car is heading there ---

    @Test
    fun `B1 a car closing in on the appointment over two minutes is told it runs late`() = runTest {
        val h = Harness()
        h.events = listOf(h.event())
        h.startDrive()

        h.headingTick(atElapsedMs = 0L, carLat = 52.16, routeMeters = 7_500)
        assertTrue("one sample is no trend", h.delivered().isEmpty())

        h.headingTick(atElapsedMs = 120_000L, carLat = 52.14, routeMeters = 5_000)

        assertEquals("You'll be about 12 minutes late for Dentist.", h.delivered().single().text)
    }

    @Test
    fun `B1 the trend needs two full minutes`() = runTest {
        val h = Harness()
        h.events = listOf(h.event())
        h.startDrive()

        h.headingTick(atElapsedMs = 0L, carLat = 52.16, routeMeters = 7_500)
        h.headingTick(atElapsedMs = 119_000L, carLat = 52.14, routeMeters = 5_000)
        assertTrue("119 s is inside the settling time", h.delivered().isEmpty())

        h.headingTick(atElapsedMs = 125_000L, carLat = 52.14, routeMeters = 5_000)
        assertEquals(1, h.delivered().size)
    }

    @Test
    fun `B1 a trip that does not close in on the appointment stays silent`() = runTest {
        // Car latitude at the start and two minutes later; the appointment is at 52.10.
        val trips = mapOf(
            "driving away" to (52.14 to 52.16),
            "standing still" to (52.14 to 52.14),
            "only 400 m closer" to (52.14 to 52.1364),
        )
        for ((name, lats) in trips) {
            val h = Harness()
            h.events = listOf(h.event())
            h.startDrive()

            h.headingTick(atElapsedMs = 0L, carLat = lats.first, routeMeters = 5_000)
            h.headingTick(atElapsedMs = 120_000L, carLat = lats.second, routeMeters = 5_000)

            assertTrue("$name: ${h.delivered().map { it.text }}", h.delivered().isEmpty())
        }
    }

    @Test
    fun `B1 a route whose remaining distance does not fit the appointment stays silent`() = runTest {
        // About 4450 m from the appointment at the second tick.
        for (routeMeters in listOf(60_000, 2_000)) {
            val h = Harness()
            h.events = listOf(h.event())
            h.startDrive()

            h.headingTick(atElapsedMs = 0L, carLat = 52.16, routeMeters = routeMeters + 2_200)
            h.headingTick(atElapsedMs = 120_000L, carLat = 52.14, routeMeters = routeMeters)

            assertTrue("a $routeMeters m route goes elsewhere", h.delivered().isEmpty())
        }
    }

    @Test
    fun `B1 a timed block without coordinates is never inferred`() = runTest {
        val h = Harness()
        h.events = listOf(
            p13Event(
                store = h.store,
                startMs = p13At(9, 30),
                endMs = p13At(17, 0),
                location = null,
                lat = null,
                lon = null,
            ),
        )
        h.startDrive()

        h.headingTick(atElapsedMs = 0L, carLat = 52.16, routeMeters = 7_500)
        h.headingTick(atElapsedMs = 120_000L, carLat = 52.14, routeMeters = 5_000)

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `B1 an appointment that started long ago is not inferred`() = runTest {
        suspend fun alertsFor(startMs: Long): Int {
            val h = Harness()
            h.events = listOf(h.event(startMs = startMs, endMs = p13At(17, 0)))
            h.startDrive()
            h.headingTick(atElapsedMs = 0L, carLat = 52.16, routeMeters = 7_500)
            h.headingTick(atElapsedMs = 120_000L, carLat = 52.14, routeMeters = 5_000)
            return h.delivered().size
        }

        assertEquals("started 22 minutes ago", 0, alertsFor(p13At(8, 40)))
        assertEquals("started 12 minutes ago", 1, alertsFor(p13At(8, 50)))
    }

    // --- M4: the call offer targets the venue, not a neighbour at the same address ---

    @Test
    fun `M4 a business that only shares the street address is not offered for a call`() = runTest {
        val h = Harness(
            placeSearch = FakePlaceSearchPort(
                records = listOf(
                    PlaceRecord(name = "Bakery Central", address = "Damrak 1, Amsterdam", phone = "+31209998877"),
                ),
            ),
        )
        val event = h.event(location = "Damrak 1, Amsterdam")
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertEquals("You'll be about 10 minutes late for Dentist.", initiative.text)
        assertEquals("ETA 09:40, 10 min after the start.", initiative.triggerText)
    }

    @Test
    fun `M4 the venue named in the location is registered as a place so yes can call it`() = runTest {
        val h = Harness(
            placeSearch = FakePlaceSearchPort(
                records = listOf(
                    PlaceRecord(name = "Dentist Janssen", address = "Damrak 1", phone = "+31201234567"),
                ),
            ),
        )
        val event = h.event(location = "Dentist Janssen, Damrak 1")
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertTrue(initiative.text, initiative.text.endsWith("Want me to call them?"))
        val place = h.conversations.current()!!.entityStore.all().filterIsInstance<Entity.Place>().single()
        assertEquals("+31201234567", place.phone)
        assertTrue(
            "the trigger carries the ref: ${initiative.triggerText}",
            initiative.triggerText.contains("(${place.ref.value})"),
        )
    }

    // --- M5: the previous route's arrival time is not this route's ---

    @Test
    fun `M5 an eta reported before the route started is replaced by a traffic estimate`() = runTest {
        suspend fun run(reportedAtMs: Long): Pair<Int, Int> {
            val h = Harness()
            val event = h.event()
            h.events = listOf(event)
            h.assistantRouteTo(event)
            h.hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot(
                active = true,
                lastUpdateMs = reportedAtMs,
            )
            h.travelTime.minutes = 10
            h.startDrive()
            h.tickMonitor(h.tick(etaSeconds = 2400))
            return h.delivered().size to h.travelTime.requests.size
        }

        assertEquals("stale: estimate says on time", 0 to 1, run(reportedAtMs = P13_T0 - 1))
        assertEquals("fresh: the live eta says late", 1 to 0, run(reportedAtMs = P13_T0))
    }

    @Test
    fun `privacy M7 an invitation is announced in Dutch without its title`() = runTest {
        val h = Harness(lang = VoiceLanguage.NL)
        val event = h.event(title = "Tandarts", organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val text = h.delivered().single().text
        assertTrue(text, text.contains("je afspraak"))
        assertFalse(text, text.contains("appointment", ignoreCase = true))
        assertFalse(text, text.contains("Tandarts"))
    }
}
