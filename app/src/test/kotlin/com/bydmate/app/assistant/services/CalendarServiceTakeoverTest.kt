package com.bydmate.app.assistant.services

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.calendar.CalendarHarness
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.LeaveNotice
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneEventsPage
import io.mockk.mockk
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression cases of the take-over calendar read defects in [CalendarService]: C1 (events
 * before estimates), D8 (read deadline), D9 (an unresolved place is retried soon), L10 (a clear
 * during a rebuild) and L11 (one throwing lookup). Real service and resolver, virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalendarServiceTakeoverTest {

    private val t0: Long = CalendarHarness.T0

    private val estimate = TravelTimeOutcome.Estimate(TravelTimeEstimate(minutes = 20, trafficNow = false))

    private val candidate = AddressCandidate(
        formatted = "Invented Street 1",
        lat = 52.10,
        lon = 5.13,
        precision = AddressPrecision.HOUSE,
    )

    private class TravelPort(private val answer: suspend (TravelTimeRequest) -> TravelTimeOutcome) : TravelTimePort {
        override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome = answer(request)
    }

    private fun CalendarHarness.serviceWith(
        travelPort: TravelTimePort,
        calendarPort: CalendarPort = port,
        scope: CoroutineScope? = null,
        elapsed: () -> Long = { wallNow },
    ): CalendarService {
        mapsKeyPresent = true
        val resolver = CalendarLeaveByResolver(
            settings = leaveBySettings,
            savedPlaces = savedPlaces,
            memory = memory,
            travelTime = travelPort,
            resolveAddress = { geocodeResult },
            wallClock = { wallNow },
        )
        return CalendarService(
            port = calendarPort,
            cache = cache,
            settings = settings,
            phoneTime = FakePhoneTimeSource(
                phoneNow = { clockSync.phoneNowMs() },
                zone = { ZoneId.of(CalendarHarness.ZONE_ID) },
                elapsed = elapsed,
            ),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = resolver,
            scope = scope,
        )
    }

    private fun CalendarHarness.fillCache() {
        geocodeResult = candidate
        cacheCalendars.value = listOf(phoneCalendar())
        cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = t0 + 7_200_000L, location = "Invented Street 2"),
        )
        cacheUpdatedAt.value = t0
    }

    @Test
    fun `C1 the event list is published before the travel estimates answer`() = runTest {
        val h = CalendarHarness()
        h.fillCache()
        val service = h.serviceWith(TravelPort { awaitCancellation() }, scope = backgroundScope)

        service.start()
        runCurrent()

        assertEquals(t0, service.rebuiltFromMs.value)
        assertEquals(2, service.upcoming(t0, EntityStore()).size)

        service.clearLinkContent()
        assertNull(service.rebuiltFromMs.value)
    }

    @Test
    fun `L10 a clear during a rebuild leaves the snapshot empty when the estimate arrives`() = runTest {
        val h = CalendarHarness()
        h.fillCache()
        val answer = CompletableDeferred<TravelTimeOutcome>()
        val service = h.serviceWith(TravelPort { answer.await() }, scope = backgroundScope)
        service.start()
        runCurrent()

        service.clearLinkContent()
        answer.complete(estimate)
        runCurrent()

        assertTrue(service.upcoming(t0, EntityStore()).isEmpty())
        assertNull(service.rebuiltFromMs.value)
    }

    @Test
    fun `L11 a throwing lookup for one event does not stop the next one`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = candidate
        h.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
                phoneEvent(eventId = "evt-2", beginMs = t0 + 7_200_000L, location = "Invented Street 2"),
            ),
            truncated = false,
        )
        val service = h.serviceWith(
            TravelPort { request ->
                val label = (request.destination as RouteDestination.Coordinates).label
                if (label == "Invented Street 1") error("invented failure")
                estimate
            },
        )

        val outcome = service.readAgenda(t0, t0 + DAY_MS, null, 8, EntityStore(), 1L) as AgendaOutcome.Events

        assertEquals(2, outcome.events.size)
        assertNotNull(outcome.events[1].event.leaveByMs)
    }

    @Test
    fun `D8 a slow phone read and a hanging lookup still answer inside the tool timeout`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = candidate
        h.port.eventsPage = PhoneEventsPage(
            listOf(phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1")),
            truncated = false,
        )
        val slowPort = object : CalendarPort by h.port {
            override suspend fun events(query: CalendarEventsQuery): LinkResult<PhoneEventsPage> {
                delay(4_500L)
                return h.port.events(query)
            }
        }
        val service = h.serviceWith(
            TravelPort { awaitCancellation() },
            calendarPort = slowPort,
            elapsed = { testScheduler.currentTime },
        )

        val outcome = service.readAgenda(t0, t0 + DAY_MS, null, 8, EntityStore(), 1L) as AgendaOutcome.Events

        assertEquals(1, outcome.events.size)
        assertTrue("read took ${testScheduler.currentTime} ms", testScheduler.currentTime <= 5_000L)
    }

    @Test
    fun `D9 an address unresolved while offline is looked up again five minutes later`() = runTest {
        val h = CalendarHarness()
        h.cacheCalendars.value = listOf(phoneCalendar())
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
        )
        h.cacheUpdatedAt.value = t0
        h.geocodeResult = null
        val service = h.serviceWith(TravelPort { estimate }, scope = backgroundScope)
        service.start()
        runCurrent()

        h.geocodeResult = candidate
        h.wallNow = t0 + 6 * 60_000L
        h.syncPhoneClock(h.wallNow)
        h.port.eventsPage = PhoneEventsPage(h.cacheEvents.value, truncated = false)
        val outcome = service.readAgenda(h.wallNow, t0 + DAY_MS, null, 8, EntityStore(), 1L) as AgendaOutcome.Events

        assertNotNull(outcome.events.single().event.leaveByMs)
        assertTrue(LeaveNotice.LOCATION_UNRESOLVED !in outcome.notices)
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
