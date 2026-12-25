package com.bydmate.app.assistant.services

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.calendar.CalendarHarness
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.LeaveNotice
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAttendeeStatus
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneSelfStatus
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.PhoneEventsPage
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `CalendarService` reads (P10-T1): the agenda window filters (visible calendars only, declined
 * and cancelled excluded, reminder items included), the query token filter, all-day-first
 * ordering, the 8-event cap with the matching `total`, the cached-window path that never calls
 * the phone, `phone_unavailable` propagation, the phone-clock offset deciding what already
 * started, leave-by enrichment (confident geocode, departure-time request, `traffic:"now"`,
 * no-key and unresolved notices, online meetings), detail levels, and the AV-16 snapshot
 * clearing.
 *
 * Logic verified: `CalendarService.readAgenda`, `detailLevel`, snapshot `upcoming` and
 * `clearLinkContent`, over the local calendar harness doubles.
 */
class CalendarServiceTest {

    private suspend fun agenda(
        h: CalendarHarness,
        events: List<com.bydmate.app.phonelink.PhoneEvent>,
        query: String? = null,
        limit: Int = 8,
    ): AgendaOutcome.Events {
        h.port.eventsPage = PhoneEventsPage(events, truncated = false)
        val store = EntityStore()
        return h.service.readAgenda(T0, T0 + DAY_MS, query, limit, store, turnId = 1L)
            as AgendaOutcome.Events
    }

    @Test
    fun `agenda caps the shown events at the limit and reports the matching total`() = runTest {
        val h = CalendarHarness()
        val events = (1..9).map { i ->
            phoneEvent(eventId = "evt-$i", beginMs = T0 + i * 3_600_000L)
        } + listOf(
            phoneEvent(eventId = "evt-rem-1", beginMs = T0 + 1_800_000L, kind = PhoneItemKind.REMINDER),
            phoneEvent(eventId = "evt-rem-2", beginMs = T0 + 2_700_000L, kind = PhoneItemKind.REMINDER),
            phoneEvent(eventId = "evt-cancelled", beginMs = T0 + 1_000L, status = PhoneEventStatus.CANCELLED),
            phoneEvent(eventId = "evt-declined", beginMs = T0 + 2_000L, selfStatus = PhoneSelfStatus.DECLINED),
            phoneEvent(eventId = "evt-other", beginMs = T0 + 3_000L, kind = PhoneItemKind.OTHER),
        )
        val outcome = agenda(h, events)
        assertEquals(8, outcome.events.size)
        assertEquals(11, outcome.total)
        assertEquals(
            2,
            outcome.events.count { it.event.kind == EventItemKind.REMINDER },
        )
    }

    @Test
    fun `agenda sorts all-day events first and filters by query tokens`() = runTest {
        val h = CalendarHarness()
        val events = listOf(
            phoneEvent(eventId = "evt-timed", title = "Dentist appointment", beginMs = T0 + 3_600_000L),
            // LP.8 all-day range: UTC midnight to the next UTC midnight (endDate > firstDate),
            // so the window match does not drop the fixture as an empty same-day range.
            phoneEvent(
                eventId = "evt-allday",
                title = "Invented day off",
                beginMs = Instant.parse("2026-12-21T00:00:00Z").toEpochMilli(),
                endMs = Instant.parse("2026-12-22T00:00:00Z").toEpochMilli(),
                allDay = true,
            ),
            phoneEvent(eventId = "evt-other", title = "Team lunch", beginMs = T0 + 5_400_000L),
        )
        val all = agenda(h, events)
        assertEquals("evt-allday", all.events.first().event.eventId)
        assertEquals(3, all.total)

        val dentist = agenda(h, events, query = "dentist")
        assertEquals(1, dentist.total)
        assertEquals("evt-timed", dentist.events.single().event.eventId)
    }

    @Test
    fun `agenda respects the visible-calendar setting`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarVisibleIds(setOf("cal-1"))
        val events = listOf(
            phoneEvent(eventId = "evt-shown", calendarId = "cal-1", beginMs = T0 + 3_600_000L),
            phoneEvent(eventId = "evt-hidden", calendarId = "cal-2", beginMs = T0 + 7_200_000L),
        )
        val outcome = agenda(h, events)
        assertEquals(1, outcome.total)
        assertEquals("evt-shown", outcome.events.single().event.eventId)
    }

    @Test
    fun `a visible calendar removed on the phone is not asked for any more`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarVisibleIds(setOf("cal-1", "cal-removed"))
        h.cacheCalendars.value = listOf(phoneCalendar("cal-1"), phoneCalendar("cal-hidden"))
        h.port.knownCalendarIds = setOf("cal-1", "cal-hidden")

        val outcome = agenda(
            h,
            listOf(
                phoneEvent(eventId = "evt-shown", calendarId = "cal-1", beginMs = T0 + 3_600_000L),
                phoneEvent(eventId = "evt-hidden", calendarId = "cal-hidden", beginMs = T0 + 3_600_000L),
            ),
        )

        assertEquals(listOf("cal-1"), h.port.eventQueries.single().calendarIds)
        assertEquals(listOf("evt-shown"), outcome.events.map { it.event.eventId })
    }

    @Test
    fun `when no visible calendar is left every calendar shows like on the settings page`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarVisibleIds(setOf("cal-removed"))
        h.cacheCalendars.value = listOf(phoneCalendar("cal-1"))
        h.port.knownCalendarIds = setOf("cal-1")

        val outcome = agenda(h, listOf(phoneEvent(calendarId = "cal-1", beginMs = T0 + 3_600_000L)))

        assertNull(h.port.eventQueries.single().calendarIds)
        assertEquals(1, outcome.total)
    }

    @Test
    fun `agenda reads from the cache inside its horizon without calling the phone`() = runTest {
        val h = CalendarHarness()
        h.cacheUpdatedAt.value = CalendarHarness.T0
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-cached", beginMs = T0 + 3_600_000L),
        )
        h.port.eventsResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))

        val outcome = h.service.readAgenda(T0, T0 + DAY_MS, null, 8, EntityStore(), 1L)
            as AgendaOutcome.Events
        assertEquals(1, outcome.total)
        assertEquals(0, h.port.eventsCalls)
    }

    @Test
    fun `agenda propagates phone_unavailable when the phone cannot answer`() = runTest {
        val h = CalendarHarness()
        h.port.eventsResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val outcome = h.service.readAgenda(T0, T0 + DAY_MS, null, 8, EntityStore(), 1L)
        val failure = outcome as AgendaOutcome.Failure
        assertEquals(LinkStatus.PHONE_UNAVAILABLE, failure.failure.status)
    }

    @Test
    fun `leave-by resolves a confident geocode and asks for a departure estimate`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = false),
        )
        val start = T0 + 2 * 3_600_000L
        val outcome = agenda(
            h,
            listOf(phoneEvent(eventId = "evt-locate", beginMs = start, location = "Invented Street 1")),
        )
        val read = outcome.events.single()
        assertEquals(52.10, read.event.lat)
        assertEquals(20, read.event.travelMin)
        assertEquals(start - 20 * 60_000L - 5 * 60_000L, read.event.leaveByMs)
        assertTrue(!read.trafficNow)
        // More than 30 minutes ahead: the estimate is asked for the departure time.
        assertEquals(start - 5 * 60_000L, h.travel.requests.single().departureEpochMs)
        assertEquals(1, h.geocodeCalls)
    }

    @Test
    fun `leave-by falls back to current traffic when a departure estimate is rejected`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 15, trafficNow = true),
        )
        val start = T0 + 2 * 3_600_000L
        val outcome = agenda(
            h,
            listOf(phoneEvent(eventId = "evt-traffic", beginMs = start, location = "Invented Street 1")),
        )
        val read = outcome.events.single()
        assertTrue(read.trafficNow)
        assertEquals(start - 15 * 60_000L - 5 * 60_000L, read.event.leaveByMs)
    }

    @Test
    fun `leave-by without a maps key resolves the place but reports the missing key`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = false
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        val start = T0 + 2 * 3_600_000L
        val outcome = agenda(
            h,
            listOf(phoneEvent(eventId = "evt-nokey", beginMs = start, location = "Invented Street 1")),
        )
        val read = outcome.events.single()
        assertEquals(52.10, read.event.lat)
        assertNull(read.event.leaveByMs)
        assertEquals(setOf(LeaveNotice.NO_MAPS_KEY), outcome.notices)
        assertEquals(0, h.travel.requests.size)
    }

    @Test
    fun `unresolved location reports the notice and no leave-by`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = null
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "evt-unresolved",
                    beginMs = T0 + 2 * 3_600_000L,
                    location = "Nowhere Invented 99",
                ),
            ),
        )
        val read = outcome.events.single()
        assertNull(read.event.lat)
        assertNull(read.event.leaveByMs)
        assertEquals(setOf(LeaveNotice.LOCATION_UNRESOLVED), outcome.notices)
    }

    @Test
    fun `online meeting needs no resolution and no travel estimate`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "evt-online",
                    beginMs = T0 + 2 * 3_600_000L,
                    location = "https://meet.example.invalid/invented",
                ),
            ),
        )
        val read = outcome.events.single()
        assertTrue(read.event.online)
        assertNull(read.notice)
        assertEquals(0, h.geocodeCalls)
        assertEquals(0, h.travel.requests.size)
    }

    @Test
    fun `agenda uses the phone clock so an event already started there is not resolved`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        // The phone clock runs 10 minutes ahead of the car clock.
        h.syncPhoneClock(T0 + 600_000L)
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "evt-started",
                    beginMs = T0 + 300_000L,
                    location = "Invented Street 1",
                ),
            ),
        )
        assertEquals(1, outcome.total)
        assertNull(outcome.events.single().event.lat)
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `detail level comes from settings and defaults to full`() {
        val h = CalendarHarness()
        assertEquals(CalendarDetailLevel.FULL, h.service.detailLevel("cal-1"))
        assertEquals(CalendarDetailLevel.FULL, h.service.detailLevel(null))
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.BUSY))
        assertEquals(CalendarDetailLevel.BUSY, h.service.detailLevel("cal-1"))
        // An unknown id on a restricted account starts busy, but a known calendar on a
        // different, unrestricted account stays full.
        assertEquals(CalendarDetailLevel.BUSY, h.service.detailLevel("cal-unknown"))
        h.cacheCalendars.value = listOf(
            phoneCalendar(calendarId = "cal-1"),
            phoneCalendar(calendarId = "cal-2", accountName = "other@example.invalid"),
        )
        assertEquals(CalendarDetailLevel.FULL, h.service.detailLevel("cal-2"))
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.TIME_PLACE))
        assertEquals(CalendarDetailLevel.TIME_PLACE, h.service.detailLevel("cal-1"))
    }

    @Test
    fun `context snapshot shows upcoming events and clears with the link content`() = runTest {
        val h = CalendarHarness()
        h.cacheUpdatedAt.value = CalendarHarness.T0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-next", beginMs = T0 + 3_600_000L),
            phoneEvent(eventId = "evt-later", beginMs = T0 + 5 * 3_600_000L),
        )
        assertTrue(h.service.refreshNow())

        val store = EntityStore()
        val upcoming = h.service.upcoming(T0, store)
        assertEquals(listOf("evt-next"), upcoming.map { it.eventId })

        // AV-16 clearing empties the snapshot.
        h.service.clearLinkContent()
        assertEquals(0, h.service.upcoming(T0, store).size)
    }

    @Test
    fun `third party event is mapped with its organizer and attendees`() = runTest {
        val h = CalendarHarness()
        val outcome = agenda(
            h,
            listOf(
                phoneEvent(
                    eventId = "evt-theirs",
                    beginMs = T0 + 3_600_000L,
                    organizer = PhoneOrganizer(name = "Invented Organizer", self = false),
                    attendees = listOf(
                        PhoneAttendee(name = "Invented Guest", self = false, status = PhoneAttendeeStatus.ACCEPTED),
                    ),
                    attendeeCount = 1,
                ),
            ),
        )
        val event = outcome.events.single().event
        assertTrue(event.isThirdParty)
        assertEquals("Invented Organizer", event.organizerName)
        assertEquals(1, event.attendees.size)
    }

    @Test
    fun `snapshot prune clears only past the max age`() = runTest {
        val h = CalendarHarness()
        h.cacheUpdatedAt.value = CalendarHarness.T0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-next", beginMs = T0 + 3_600_000L),
        )
        assertTrue(h.service.refreshNow())

        val store = EntityStore()
        assertEquals(1, h.service.upcoming(T0, store).size)

        // Inside the max age the snapshot survives a prune.
        h.service.pruneLinkContent(nowWallMs = T0 + 59_999L, maxAgeMs = 60_000L)
        assertEquals(1, h.service.upcoming(T0, store).size)

        // Past the max age the snapshot (built at T0) is cleared.
        h.service.pruneLinkContent(nowWallMs = T0 + 60_001L, maxAgeMs = 60_000L)
        assertEquals(0, h.service.upcoming(T0, store).size)
    }

    @Test
    fun `leave-by refresh loop recomputes only the next two located events every ten minutes`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = false),
        )
        h.cacheUpdatedAt.value = CalendarHarness.T0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = T0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = T0 + 7_200_000L, location = "Invented Street 2"),
            phoneEvent(eventId = "evt-3", beginMs = T0 + 9_000_000L, location = "Invented Street 3"),
        )
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = backgroundScope,
        )

        service.start()
        runCurrent()
        // The initial snapshot computes leave-by for the next two located events only.
        assertEquals(2, h.travel.requests.size)

        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()

        // The ten-minute tick force-recomputes the same two monitored events; the third
        // located event is never monitored (MAX_MONITORED_EVENTS cap).
        assertEquals(4, h.travel.requests.size)
        val labels = h.travel.requests.mapNotNull { request ->
            (request.destination as? RouteDestination.Coordinates)?.label
        }
        assertEquals(listOf("Invented Street 1", "Invented Street 2"), labels.distinct())
    }

    // ---------------------------------------------------------------- CAL-14

    private fun monitoredService(
        h: CalendarHarness,
        scope: CoroutineScope,
        settings: AssistantSettings = h.settings,
    ): CalendarService {
        h.mapsKeyPresent = true
        h.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1",
            lat = 52.10,
            lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.cacheUpdatedAt.value = T0
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = T0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = T0 + 7_200_000L, location = "Invented Street 2"),
        )
        return CalendarService(
            port = h.port,
            cache = h.cache,
            settings = settings,
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = scope,
        )
    }

    @Test
    fun `CAL-14 a failed travel refresh retries only after the backoff elapses on the phone clock`() = runTest {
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
        h.syncPhoneClock(T0 + 10 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals("the failed attempt is counted", 4, h.travel.requests.size)

        // Phone +20 and +30 min: inside the 30-minute backoff since the failed attempt.
        h.syncPhoneClock(T0 + 20 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals(4, h.travel.requests.size)
        h.syncPhoneClock(T0 + 30 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals(4, h.travel.requests.size)

        // Phone +40 min: 30 minutes since the failed attempt, so the retry is sent again.
        h.syncPhoneClock(T0 + 40 * 60_000L)
        advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
        runCurrent()
        assertEquals("the backoff elapsed, so the retry asks again", 6, h.travel.requests.size)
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
            h.syncPhoneClock(T0 + 10 * 60_000L * (index + 1))
            advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
            runCurrent()
        }

        assertEquals("a terminal failure is never retried", 2, h.travel.requests.size)
    }

    @Test
    fun `CAL-14 unreadable calendar settings never trigger paid travel requests`() = runTest {
        val h = CalendarHarness()
        val throwingSettings = mockk<AssistantSettings>(relaxed = true) {
            every { registerPhoneContentListener(any()) } returns Unit
            every { calendarContextNext() } throws java.io.IOException("boom")
        }
        val service = monitoredService(h, backgroundScope, throwingSettings)

        service.start()
        runCurrent()
        repeat(2) {
            advanceTimeBy(CalendarService.LEAVE_BY_REFRESH_MS)
            runCurrent()
        }

        assertTrue(
            "a settings read failure means leave-by is not wanted: zero paid requests",
            h.travel.requests.isEmpty(),
        )
    }

    // ---------------------------------------------------------------- CAL-04 query projection

    @Test
    fun `CAL-04 busy query matches only the Busy label, never the hidden title or place`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.BUSY))
        val event = phoneEvent(
            eventId = "evt-hidden",
            title = "Hidden title sentinel",
            beginMs = T0 + 3_600_000L,
            location = "Invented Street 1",
        )

        val byTitle = agenda(h, listOf(event), query = "Hidden")
        assertEquals(0, byTitle.total)
        assertEquals(0, byTitle.events.size)

        val byPlace = agenda(h, listOf(event), query = "Invented Street")
        assertEquals(0, byPlace.total)
        assertEquals(0, byPlace.events.size)

        val byLabel = agenda(h, listOf(event), query = "Busy")
        assertEquals(1, byLabel.total)
        assertEquals("evt-hidden", byLabel.events.single().event.eventId)
    }

    @Test
    fun `CAL-04 time and place query matches the visible place, never the hidden title or people`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarDetailLevels(mapOf("cal-1" to CalendarDetailLevel.TIME_PLACE))
        val event = phoneEvent(
            eventId = "evt-hidden",
            title = "Hidden title sentinel",
            beginMs = T0 + 3_600_000L,
            location = "Invented Street 1",
            attendees = listOf(
                PhoneAttendee(name = "Jan Bakker", self = false, status = PhoneAttendeeStatus.ACCEPTED),
            ),
            attendeeCount = 1,
        )

        val byTitle = agenda(h, listOf(event), query = "Hidden")
        assertEquals(0, byTitle.total)
        assertEquals(0, byTitle.events.size)

        val byPerson = agenda(h, listOf(event), query = "Bakker")
        assertEquals(0, byPerson.total)

        val byPlace = agenda(h, listOf(event), query = "Invented Street")
        assertEquals(1, byPlace.total)
        assertEquals("evt-hidden", byPlace.events.single().event.eventId)
    }

    @Test
    fun `CAL-04 full query still matches title, person and place`() = runTest {
        val h = CalendarHarness()
        val event = phoneEvent(
            eventId = "evt-full",
            title = "Hidden title sentinel",
            beginMs = T0 + 3_600_000L,
            location = "Invented Street 1",
            attendees = listOf(
                PhoneAttendee(name = "Jan Bakker", self = false, status = PhoneAttendeeStatus.ACCEPTED),
            ),
            attendeeCount = 1,
        )

        assertEquals(1, agenda(h, listOf(event), query = "Hidden").total)
        assertEquals(1, agenda(h, listOf(event), query = "Bakker").total)
        assertEquals(1, agenda(h, listOf(event), query = "Invented Street").total)
    }

    @Test
    fun `CAL-04 an online meeting URL does not match a query for its address`() = runTest {
        val h = CalendarHarness()
        val event = phoneEvent(
            eventId = "evt-online",
            beginMs = T0 + 3_600_000L,
            location = "https://meet.example.invalid/invented",
            online = true,
        )

        val outcome = agenda(h, listOf(event), query = "meet.example.invalid")

        assertEquals(0, outcome.total)
        assertEquals(0, outcome.events.size)
    }

    // ---------------------------------------------------------------- D-1 switch-off

    @Test
    fun `D-1 calendars is empty and never calls the port while the calendar switch is off`() = runTest {
        val h = CalendarHarness()
        h.port.calendarsResult = LinkResult.Ok(listOf(phoneCalendar()))
        h.settings.setLinkUseCalendar(false)
        val denied = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            phoneContent = PhoneContentAccess(h.settings, PhoneContentEvictionPort { }),
        )

        assertEquals(
            LinkResult.Ok(listOf<com.bydmate.app.phonelink.PhoneCalendar>()),
            denied.calendars(),
        )
        assertEquals("the port must not be called while calendar is off", 0, h.port.calendarsCalls)

        // Control: with the switch on (the harness service has no denial), the same port answers.
        assertEquals(LinkResult.Ok(listOf(phoneCalendar())), h.service.calendars())
        assertEquals(1, h.port.calendarsCalls)
    }

    private companion object {
        val T0: Long = CalendarHarness.T0
        const val DAY_MS = 86_400_000L
    }
}
