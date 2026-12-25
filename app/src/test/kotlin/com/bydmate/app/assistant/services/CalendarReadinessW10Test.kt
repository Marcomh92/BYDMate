package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Geocoder
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.calendar.CalendarHarness
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.capabilities.navigation.DestinationResolution
import com.bydmate.app.assistant.capabilities.navigation.DestinationResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.fakes.evalPhoneContact
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAttendeeStatus
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Named readiness cases for W-10 (plan `assistant-v3-production-readiness-plan.md`):
 * CAL-01 (cache/port window filter: today vs tomorrow, midnight boundaries, all-day dates),
 * CAL-02 (a 70-character address reaches the leave-by lookup and `navigate` whole, capped at
 * 300), CAL-10 (one named-venue match accepted; two candidates or another town rejected),
 * CAL-12 (all-day events get no leave time and no lookups), CAL-13 (a travel port hanging
 * 10 s still returns the events), CAL-14/PRO-16 (travel request counts over six refresh
 * cycles: all consumers off = 0, alerts on = monitored events each cycle, a failed (403)
 * answer is not retried, the resolved place and the last leave time survive a failed
 * refresh), CAL-15 (the place cache is keyed by the location text), CAL-18 (multi-day
 * results carry dates and sort by day, all-day first within a day), TST-10 (the detailed
 * event view includes the attendee's contact ref) and CAL-20 part 1 (taint is per result,
 * not per batch; the `RoutePlanLock` launch case lives in `RoutePlanLockReadinessW10Test`).
 *
 * All cases run the real [CalendarService]/[CalendarLeaveByResolver]/[GeocodeChain] over the
 * shared calendar harness fakes on virtual time.
 */
@Suppress("LargeClass") // one readiness suite of named CAL/TST scenarios over the shared CalendarHarness
class CalendarReadinessW10Test {

    private val zone: ZoneId = ZoneId.of(CalendarHarness.ZONE_ID)
    private val t0: Long = CalendarHarness.T0

    private fun dayStart(dayOfMonth: Int): Long =
        java.time.ZonedDateTime.of(2026, 12, dayOfMonth, 0, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun utcMidnight(dayOfMonth: Int): Long =
        java.time.LocalDate.of(2026, 12, dayOfMonth).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private suspend fun agenda(
        h: CalendarHarness,
        events: List<com.bydmate.app.phonelink.PhoneEvent>,
        fromMs: Long = t0,
        toMs: Long = t0 + DAY_MS,
        store: EntityStore = EntityStore(),
    ): AgendaOutcome.Events {
        h.port.eventsPage = PhoneEventsPage(events, truncated = false)
        return h.service.readAgenda(fromMs, toMs, null, 8, store, turnId = 1L) as AgendaOutcome.Events
    }

    // ---------------------------------------------------------------- CAL-01

    @Test
    fun `CAL-01 today window returns today's events only, tomorrow's window only tomorrow's`() =
        runTest {
            val h = CalendarHarness()
            val events = listOf(
                phoneEvent(eventId = "today", beginMs = dayStart(21) + 3_600_000L),
                phoneEvent(eventId = "tomorrow", beginMs = dayStart(22) + 3_600_000L),
            )

            val today = agenda(h, events, fromMs = dayStart(21), toMs = dayStart(22))
            assertEquals(listOf("today"), today.events.map { it.event.eventId })

            val tomorrow = agenda(h, events, fromMs = dayStart(22), toMs = dayStart(23))
            assertEquals(listOf("tomorrow"), tomorrow.events.map { it.event.eventId })
        }

    @Test
    fun `CAL-01 midnight boundaries and all-day dates follow LP-8 window matching`() = runTest {
        val h = CalendarHarness()
        val events = listOf(
            // Spans midnight: matches the day it starts in (and overlaps into Monday).
            phoneEvent(
                eventId = "spanning",
                beginMs = dayStart(21) - 3_600_000L,
                endMs = dayStart(21) + 3_600_000L,
            ),
            // Ends exactly at the window start: outside.
            phoneEvent(
                eventId = "ends-at-start",
                beginMs = dayStart(21) - 3_600_000L,
                endMs = dayStart(21),
            ),
            // Starts exactly at the window end (= tomorrow's start): outside today, inside tomorrow.
            phoneEvent(
                eventId = "starts-at-end",
                beginMs = dayStart(22),
                endMs = dayStart(22) + 3_600_000L,
            ),
            // All-day on Monday by UTC date: inside Monday's local window only.
            phoneEvent(
                eventId = "allday-mon",
                beginMs = utcMidnight(21),
                endMs = utcMidnight(22),
                allDay = true,
            ),
            phoneEvent(eventId = "today", beginMs = dayStart(21) + 7_200_000L),
        )

        val today = agenda(h, events, fromMs = dayStart(21), toMs = dayStart(22))
        assertEquals(
            listOf("allday-mon", "spanning", "today"),
            today.events.mapNotNull { it.event.eventId }.sorted(),
        )

        val tomorrow = agenda(h, events, fromMs = dayStart(22), toMs = dayStart(23))
        assertEquals(
            listOf("starts-at-end"),
            tomorrow.events.map { it.event.eventId },
        )
    }

    // ---------------------------------------------------------------- CAL-02

    @Test
    fun `CAL-02 a 70-character address reaches the leave-by lookup whole`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        val address70 = "Inventedweg " + "A".repeat(58)
        assertEquals(70, address70.length)
        val seenQueries = mutableListOf<String>()
        h.geocodeResult = AddressCandidate(
            formatted = "Inventedweg 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        val resolver = CalendarLeaveByResolver(
            settings = h.leaveBySettings,
            savedPlaces = h.savedPlaces,
            memory = h.memory,
            travelTime = h.travel,
            resolveAddress = { text ->
                seenQueries += text
                h.geocodeResult
            },
            wallClock = { h.wallNow },
        )
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = resolver,
        )
        h.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-long",
                    beginMs = t0 + 2 * 3_600_000L,
                    location = address70,
                ),
            ),
            truncated = false,
        )
        val outcome = service.readAgenda(t0, t0 + DAY_MS, null, 8, EntityStore(), 1L)
            as AgendaOutcome.Events

        assertEquals(address70, outcome.events.single().event.location)
        assertEquals("the geocoder saw the full address, not a 40-char display cut", listOf(address70), seenQueries)
    }

    @Test
    fun `CAL-02 location text is capped at 300 characters, not 40`() = runTest {
        val h = CalendarHarness()
        val long = "B".repeat(350)
        val outcome = agenda(
            h,
            listOf(phoneEvent(eventId = "evt-300", beginMs = t0 + 3_600_000L, location = long)),
        )
        assertEquals(300, outcome.events.single().event.location?.length)
    }

    @Test
    fun `CAL-02 a 70-character unresolved event location reaches navigate whole`() = runTest {
        val store = EntityStore()
        val clock = FakeClock(startMs = t0)
        val scope = CapabilityScope(
            turnId = 1L,
            entities = store,
            gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs),
            memoryGuard = MemoryWriteGuard(),
        )
        val resolver = DestinationResolver(
            scope = scope,
            routeLauncher = mockk<RouteLauncherPort>(relaxed = true),
            memory = mockk<MemoryPort>(relaxed = true),
            savedPlaces = mockk<SavedPlacesPort>(relaxed = true),
            contacts = mockk<ContactsPort>(relaxed = true),
            language = { VoiceLanguage.EN },
        )
        val address70 = "Inventedweg " + "A".repeat(58)
        val ref = store.allocate(EntityKind.EVENT)
        store.put(
            Entity.Event(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                instanceBeginMs = t0,
                eventId = "evt-long",
                title = "Invented event",
                startMs = t0,
                location = address70,
            ),
        )

        val resolution = resolver.resolve(ref.value) as DestinationResolution.Resolved
        val destination = resolution.destination as RouteDestination.Text
        assertEquals(address70, destination.query)
        assertEquals(70, destination.query.length)
    }

    // ---------------------------------------------------------------- CAL-10

    private class GeocodeFixture {
        val settings = mockk<AssistantSettings>()
        val googlePlaces = mockk<GooglePlaceDetailsClient>()
        val location = FakeLocationPort()
        val service = GeocodeChain(mockk<Context>(relaxed = true), settings, googlePlaces, location)

        var apiKey = ""

        init {
            coEvery { settings.googleMapsApiKey() } answers { apiKey }
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
        }

        fun googleReturns(places: List<PlaceDetails>) {
            coEvery { googlePlaces.search(any(), any(), any(), any(), any()) } returns Result.success(places)
        }

        fun venue(name: String, address: String) = PlaceDetails(
            name = name,
            address = address,
            lat = 52.37,
            lon = 4.89,
            hoursToday = null,
            types = emptyList(),
        )
    }

    @Before
    fun setUpGeocoder() {
        mockkStatic(Geocoder::class)
        every { Geocoder.isPresent() } returns true
        mockkConstructor(Geocoder::class)
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } returns emptyList()
    }

    @After
    fun tearDownGeocoder() {
        unmockkAll()
    }

    @Test
    fun `CAL-10 a single named-venue match in the right town is accepted`() = runTest {
        val f = GeocodeFixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.venue("Restaurant De Test", "Hoofdstraat 3, Testtown")))

        val candidate = f.service.resolveConfident("Restaurant De Test Testtown")

        assertNotNull("one unambiguous venue match is good enough (D-12/O-2)", candidate)
        assertEquals(52.37, candidate?.lat)
        assertEquals(4.89, candidate?.lon)
    }

    @Test
    fun `CAL-10 two venue candidates are rejected as ambiguous`() = runTest {
        val f = GeocodeFixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.venue("Restaurant De Test", "Hoofdstraat 3, Testtown"),
                f.venue("Restaurant De Test", "Kerkstraat 9, Testtown"),
            ),
        )

        assertNull(f.service.resolveConfident("Restaurant De Test Testtown"))
    }

    @Test
    fun `CAL-10 a venue match in another town is rejected`() = runTest {
        val f = GeocodeFixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.venue("Restaurant De Test", "Hoofdstraat 3, Testtown")))

        assertNull(f.service.resolveConfident("Restaurant De Test Othertown"))
    }

    // ---------------------------------------------------------------- CAL-12 / CAL-13

    @Test
    fun `CAL-12 an all-day event with a location gets no leave time and no lookups`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "allday-located",
                    beginMs = utcMidnight(21),
                    endMs = utcMidnight(22),
                    allDay = true,
                    location = "Invented Street 1",
                ),
            ),
            fromMs = dayStart(21),
            toMs = dayStart(22),
        )
        val read = outcome.events.single()
        assertNull(read.event.leaveByMs)
        assertNull(read.event.travelMin)
        assertEquals(0, h.geocodeCalls)
        assertTrue(h.travel.requests.isEmpty())
    }

    @Test
    fun `CAL-13 a travel port hanging 10 seconds still returns every event`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        val hangingTravel = object : TravelTimePort {
            override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome {
                delay(10_000L)
                return TravelTimeOutcome.Estimate(TravelTimeEstimate(minutes = 20, trafficNow = false))
            }
        }
        val resolver = CalendarLeaveByResolver(
            settings = h.leaveBySettings,
            savedPlaces = h.savedPlaces,
            memory = h.memory,
            travelTime = hangingTravel,
            resolveAddress = { h.geocodeResult },
            wallClock = { h.wallNow },
        )
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = resolver,
        )
        h.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-located",
                    beginMs = t0 + 2 * 3_600_000L,
                    location = "Invented Street 1",
                ),
                phoneEvent(eventId = "evt-plain", beginMs = t0 + 3 * 3_600_000L),
            ),
            truncated = false,
        )

        val outcome = service.readAgenda(t0, t0 + DAY_MS, null, 8, EntityStore(), 1L)
            as AgendaOutcome.Events

        assertEquals(
            listOf("evt-located", "evt-plain"),
            outcome.events.map { it.event.eventId },
        )
        assertTrue(
            "the agenda did not wait out the hanging travel port (virtual ${testScheduler.currentTime}ms)",
            testScheduler.currentTime < 10_000L,
        )
    }

    // ---------------------------------------------------------------- CAL-14 / PRO-16

    private fun monitoredService(h: CalendarHarness, scope: kotlinx.coroutines.CoroutineScope): CalendarService {
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.cacheUpdatedAt.value = t0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = t0 + 7_200_000L, location = "Invented Street 2"),
        )
        return CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = scope,
        )
    }

    @Test
    fun `CAL-14 with every leave-by consumer off, six refresh cycles send zero travel requests`() =
        runTest {
            val h = CalendarHarness()
            h.settings.setCalendarContextNext(false)
            h.settings.setProactiveLeave(false)
            h.settings.setProactiveLate(false)
            h.settings.setProactiveBriefing(ProactiveBriefing.OFF)
            h.travel.outcome = TravelTimeOutcome.Estimate(
                TravelTimeEstimate(minutes = 20, trafficNow = false),
            )
            val service = monitoredService(h, backgroundScope)

            service.start()
            runCurrent()
            repeat(6) {
                advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
                runCurrent()
            }

            assertTrue(
                "off means off: no paid travel requests at all",
                h.travel.requests.isEmpty(),
            )
        }

    @Test
    fun `CAL-14 with alerts on, each of six cycles asks only for the two monitored events`() =
        runTest {
            val h = CalendarHarness()
            h.travel.outcome = TravelTimeOutcome.Estimate(
                TravelTimeEstimate(minutes = 20, trafficNow = false),
            )
            val service = monitoredService(h, backgroundScope)

            service.start()
            runCurrent()
            assertEquals("initial snapshot asks for the two monitored events", 2, h.travel.requests.size)

            repeat(6) { index ->
                advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
                runCurrent()
                assertEquals(
                    "cycle ${index + 1} refreshes the same two monitored events",
                    2 + 2 * (index + 1),
                    h.travel.requests.size,
                )
            }
        }

    @Test
    fun `CAL-14 a failed travel answer is not retried on the following refresh cycles`() = runTest {
        // CAL-14 current behaviour (BUG-050 fixed): every attempt is counted in the snapshot,
        // and a failed answer is reused on forced refreshes until the retry backoff passes.
        // This harness keeps the phone clock frozen, so the backoff never elapses here and no
        // new paid request is sent; the advancing-clock and terminal-403 cases are pinned by
        // the CAL-14 tests below.
        val h = CalendarHarness()
        h.travel.outcome = TravelTimeOutcome.Failure(PortFailure.FAILED)
        val service = monitoredService(h, backgroundScope)

        service.start()
        runCurrent()
        val attempts = h.travel.requests.size
        assertEquals(2, attempts)

        repeat(6) {
            advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
            runCurrent()
        }

        assertEquals("a failed answer is counted, not retried every cycle", attempts, h.travel.requests.size)
    }

    @Test
    fun `CAL-14 the resolved place and last leave time survive a failed refresh`() = runTest {
        val h = CalendarHarness()
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = false),
        )
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
        )
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.cacheUpdatedAt.value = t0
        h.cacheCalendars.value = listOf(phoneCalendar())
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = backgroundScope,
        )
        service.start()
        runCurrent()

        val before = service.upcoming(t0, EntityStore()).single()
        assertEquals(52.10, before.lat)
        assertNotNull(before.leaveByMs)

        // The next refresh fails outright (and the geocoder no longer answers).
        h.travel.outcome = TravelTimeOutcome.Failure(PortFailure.FAILED)
        h.geocodeResult = null
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()

        val after = service.upcoming(t0, EntityStore()).single()
        assertEquals("the resolved place is kept", 52.10, after.lat)
        assertEquals("the last leave time is kept on failure", before.leaveByMs, after.leaveByMs)
        assertEquals(before.travelMin, after.travelMin)
    }

    @Test
    fun `CAL-14 a terminal 403 travel answer is never retried, even past the backoff`() = runTest {
        val h = CalendarHarness()
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = null, trafficNow = false, clientError = true),
        )
        val service = monitoredService(h, backgroundScope)

        service.start()
        runCurrent()
        assertEquals("initial snapshot asks for the two monitored events", 2, h.travel.requests.size)

        // Phone time advances 50 minutes in total — past the 30-minute retry backoff — but a
        // terminal HTTP 4xx failure is kept until the event or its location changes.
        repeat(5) { index ->
            h.syncPhoneClock(t0 + 10 * 60_000L * (index + 1))
            advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
            runCurrent()
        }

        assertEquals("a terminal failure is never retried", 2, h.travel.requests.size)
    }

    @Test
    fun `CAL-14 a failed refresh retries only after the 30 minute backoff elapses`() = runTest {
        val h = CalendarHarness()
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = false),
        )
        val service = monitoredService(h, backgroundScope)

        service.start()
        runCurrent()
        assertEquals(2, h.travel.requests.size)

        // The next refresh fails outright; the failed attempt is recorded at phone +10 min.
        h.travel.outcome = TravelTimeOutcome.Failure(PortFailure.FAILED)
        h.syncPhoneClock(t0 + 10 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals("the failed attempt is counted", 4, h.travel.requests.size)

        // Phone +20 and +30 min: inside the 30-minute backoff since the failed attempt.
        h.syncPhoneClock(t0 + 20 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals(4, h.travel.requests.size)
        h.syncPhoneClock(t0 + 30 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals(4, h.travel.requests.size)

        // Phone +40 min: 30 minutes since the failed attempt, so the retry is sent again.
        h.syncPhoneClock(t0 + 40 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals("the backoff elapsed, so the retry asks again", 6, h.travel.requests.size)
    }

    @Test
    fun `CAL-14 unreadable calendar settings never trigger paid travel requests`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        val throwingSettings = mockk<AssistantSettings>(relaxed = true) {
            every { registerPhoneContentListener(any()) } returns Unit
            every { calendarContextNext() } throws java.io.IOException("boom")
        }
        h.cacheUpdatedAt.value = t0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = t0 + 7_200_000L, location = "Invented Street 2"),
        )
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = throwingSettings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = backgroundScope,
        )

        service.start()
        runCurrent()
        repeat(2) {
            advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
            runCurrent()
        }

        assertTrue("a settings read failure means leave-by is not wanted: zero paid requests", h.travel.requests.isEmpty())
    }

    // ---------------------------------------------------------------- CAL-04

    private suspend fun queriedAgenda(
        h: CalendarHarness,
        query: String,
    ): AgendaOutcome.Events {
        h.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-hidden",
                    title = "Hidden title sentinel",
                    beginMs = t0 + 3_600_000L,
                    location = "Invented Street 1",
                ),
            ),
            truncated = false,
        )
        return h.service.readAgenda(t0, t0 + DAY_MS, query, 8, EntityStore(), 1L) as AgendaOutcome.Events
    }

    @Test
    fun `CAL-04 a busy event matches only its Busy label, never its hidden title or place`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.BUSY))

        assertEquals(0, queriedAgenda(h, "Hidden").events.size)
        assertEquals(0, queriedAgenda(h, "Invented Street").events.size)
        assertEquals(1, queriedAgenda(h, "Busy").events.size)
    }

    @Test
    fun `CAL-04 a time and place event matches its place but never its hidden title`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.TIME_PLACE))

        assertEquals(0, queriedAgenda(h, "Hidden").events.size)
        assertEquals(1, queriedAgenda(h, "Invented Street").events.size)
    }

    @Test
    fun `CAL-04 a full event still matches its title`() = runTest {
        val h = CalendarHarness()

        assertEquals(1, queriedAgenda(h, "Hidden").events.size)
    }

    // ---------------------------------------------------------------- CAL-15

    @Test
    fun `CAL-15 the place cache is keyed by location text`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 15, trafficNow = false),
        )
        val start = t0 + 2 * 3_600_000L

        agenda(h, listOf(phoneEvent(eventId = "evt-1", beginMs = start, location = "Invented Street 1")))
        assertEquals(1, h.geocodeCalls)

        // Same text again: the cached place is reused, no new geocode lookup.
        agenda(h, listOf(phoneEvent(eventId = "evt-1", beginMs = start, location = "Invented Street 1")))
        assertEquals(1, h.geocodeCalls)

        // Changed text: a fresh lookup for the new address.
        agenda(h, listOf(phoneEvent(eventId = "evt-1", beginMs = start, location = "Invented Street 99")))
        assertEquals(2, h.geocodeCalls)
    }

    // ---------------------------------------------------------------- CAL-18

    @Test
    fun `CAL-18 multi-day results sort by day with all-day first within each day`() = runTest {
        val h = CalendarHarness()
        val events = listOf(
            phoneEvent(eventId = "wed-timed", beginMs = dayStart(23) + 3_600_000L),
            phoneEvent(eventId = "tue-timed", beginMs = dayStart(22) + 7_200_000L),
            phoneEvent(eventId = "tue-allday", beginMs = utcMidnight(22), endMs = utcMidnight(23), allDay = true),
            phoneEvent(eventId = "mon-timed", beginMs = dayStart(21) + 10 * 3_600_000L),
            phoneEvent(eventId = "mon-allday", beginMs = utcMidnight(21), endMs = utcMidnight(22), allDay = true),
        )
        val outcome = agenda(h, events, fromMs = dayStart(21), toMs = dayStart(24))

        assertEquals(
            listOf("mon-allday", "mon-timed", "tue-allday", "tue-timed", "wed-timed"),
            outcome.events.map { it.event.eventId },
        )
    }

    @Test
    fun `CAL-18 a multi-day view carries the date while a single-day view does not`() = runTest {
        val h = CalendarHarness()
        val outcome = agenda(
            h,
            listOf(phoneEvent(eventId = "mon-timed", beginMs = dayStart(21) + 10 * 3_600_000L)),
        )
        val event = outcome.events.single().event

        val dated = ModelViews.eventView(event, CalendarDetailLevel.FULL, includeNotes = false, zone = zone, includeDate = true)
        assertTrue(
            "multi-day start carries its date: ${dated.getString("start")}",
            dated.getString("start").contains("21 Dec"),
        )

        val plain = ModelViews.eventView(event, CalendarDetailLevel.FULL, includeNotes = false, zone = zone)
        assertFalse(
            "single-day start has no date: ${plain.getString("start")}",
            plain.getString("start").contains("Dec"),
        )
    }

    // ---------------------------------------------------------------- TST-10

    @Test
    fun `TST-10 the detailed event view includes the attendee contact ref`() = runTest {
        val h = CalendarHarness()
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "evt-team",
                    beginMs = t0 + 5 * 3_600_000L,
                    attendees = listOf(
                        PhoneAttendee(
                            name = "Jan Bakker",
                            self = false,
                            status = PhoneAttendeeStatus.ACCEPTED,
                            contact = evalPhoneContact("p-jan-bakker", "Jan Bakker", "+31612342222"),
                        ),
                    ),
                    attendeeCount = 1,
                ),
            ),
        )
        val event = outcome.events.single().event
        val contactRef = event.attendees.single().contactRef
        assertNotNull("the mapper registered Jan's contact entity", contactRef)

        val view = ModelViews.eventView(event, CalendarDetailLevel.FULL, includeNotes = false, zone = zone)
        val attendees = view.getJSONArray("attendees")
        assertEquals(1, attendees.length())
        assertEquals(contactRef?.value, attendees.getJSONObject(0).getString("ref"))
        assertEquals("Jan Bakker", attendees.getJSONObject(0).getString("name"))
    }

    // ---------------------------------------------------------------- CAL-20 part 1 (taint)

    @Test
    fun `CAL-20 taint is per result not per batch`() = runTest {
        val h = CalendarHarness()
        val clock = FakeClock(startMs = t0)
        val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
        val store = EntityStore()
        val tool = com.bydmate.app.assistant.capabilities.calendar.CalendarTool(
            h.service,
            FakePhoneTimeSource.overLinkClockSync(h.clockSync),
        )
        // The registry defaults to the no-phone snapshot, which refuses the calendar tool
        // before it runs; grant calendar so the taint assertions exercise the real result.
        val registry = com.bydmate.app.assistant.testkit.TestToolRegistry.build(tool)
        registry.updateAvailability(CapabilityAvailability(calendar = true))
        val executor = com.bydmate.app.assistant.testkit.TestToolRegistry.executor(registry)
        val ctx = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "1",
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = 1L,
                    entities = store,
                    gate = gate,
                    memoryGuard = MemoryWriteGuard(),
                ),
            ),
        )

        // Own event only: the batch stays clean.
        h.port.eventsPage = PhoneEventsPage(
            listOf(phoneEvent(eventId = "own", beginMs = t0 + 3_600_000L)),
            truncated = false,
        )
        executor.execute(
            listOf(ToolCall("1", "calendar", """{"when":"today"}""")),
            ctx,
        )
        assertFalse("an own-event agenda does not taint", ctx.isTainted)

        // Third-party event: that result taints.
        h.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "theirs",
                    beginMs = t0 + 3_600_000L,
                    organizer = com.bydmate.app.phonelink.PhoneOrganizer(
                        name = "Invented Organizer",
                        self = false,
                    ),
                ),
            ),
            truncated = false,
        )
        executor.execute(
            listOf(ToolCall("2", "calendar", """{"when":"today"}""")),
            ctx,
        )
        assertTrue("a third-party agenda taints its own result", ctx.isTainted)
    }

    // ---------------------------------------------------------------- D-11 leave-online

    @Test
    fun `D-11 running-late cache accepts a street address flagged online and rejects true online-only events`() =
        runTest {
            val h = CalendarHarness()
            val begin = t0 + 3_600_000L
            h.cacheEvents.value = listOf(
                phoneEvent(
                    eventId = "addr-online",
                    beginMs = begin,
                    location = "Invented Street 1",
                    online = true,
                ),
                phoneEvent(
                    eventId = "teams-only",
                    beginMs = begin,
                    location = "Microsoft Teams meeting",
                    online = false,
                ),
                phoneEvent(
                    eventId = "url-only",
                    beginMs = begin,
                    location = "https://meet.example.invalid/x",
                    online = false,
                ),
                phoneEvent(eventId = "blank-online", beginMs = begin, location = null, online = true),
            )

            val events = loadRunningLateEvents(h.service, h.cache, h.settings, t0, EntityStore())

            assertEquals(
                "only the street-address event is a physical running-late candidate (D-11)",
                listOf("addr-online"),
                events.map { it.eventId },
            )
            val kept = events.single()
            assertFalse("the address beats the phone online flag, so the event is not online", kept.online)
            assertEquals("Invented Street 1", kept.location)
        }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
