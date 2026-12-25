package com.bydmate.app.assistant.services

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.calendar.CalendarHarness
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.EventPlace
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.phonelink.LinkContentGate
import io.mockk.mockk
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second take-over round of the calendar read path: C6 (when leave times count as published),
 * F6 (nothing more is looked up or kept after a clear) and F8 (hyphenated meeting words).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalendarReadSecondRoundTest {

    private val t0: Long = CalendarHarness.T0
    private val candidate = AddressCandidate(
        formatted = "Invented Street 1",
        lat = 52.10,
        lon = 5.13,
        precision = AddressPrecision.HOUSE,
    )

    private class TravelPort(private val answer: suspend () -> TravelTimeOutcome) : TravelTimePort {
        var calls = 0
        override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome {
            calls++
            return answer()
        }
    }

    private fun CalendarHarness.resolver(
        travel: TravelTimePort,
        geocode: suspend (String) -> AddressCandidate? = { candidate },
    ) = CalendarLeaveByResolver(
        settings = leaveBySettings,
        savedPlaces = savedPlaces,
        memory = memory,
        travelTime = travel,
        resolveAddress = geocode,
        wallClock = { wallNow },
    )

    private fun CalendarHarness.service(leaveBy: CalendarLeaveByResolver, scope: CoroutineScope): CalendarService {
        mapsKeyPresent = true
        cacheCalendars.value = listOf(phoneCalendar())
        cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L, location = "Invented Street 1"),
            phoneEvent(eventId = "evt-2", beginMs = t0 + 7_200_000L, location = "Invented Street 2"),
        )
        cacheUpdatedAt.value = t0
        return CalendarService(
            port = port,
            cache = cache,
            settings = settings,
            phoneTime = FakePhoneTimeSource(
                phoneNow = { clockSync.phoneNowMs() },
                zone = { ZoneId.of(CalendarHarness.ZONE_ID) },
                elapsed = { wallNow },
            ),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = leaveBy,
            scope = scope,
        )
    }

    @Test
    fun `C6 leave times count as published once throwing lookups are over`() = runTest {
        val h = CalendarHarness()
        val service = h.service(h.resolver(TravelPort { error("invented failure") }), backgroundScope)

        service.start()
        runCurrent()

        assertEquals(t0, service.leaveTimesReadyFromMs.value)
    }

    @Test
    fun `C6 leave times are pending while travel hangs and published after its timeout`() = runTest {
        val h = CalendarHarness()
        val service = h.service(h.resolver(TravelPort { awaitCancellation() }), backgroundScope)
        service.start()
        runCurrent()
        assertEquals(t0, service.rebuiltFromMs.value)
        assertNull(service.leaveTimesReadyFromMs.value)

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(t0, service.leaveTimesReadyFromMs.value)
    }

    @Test
    fun `C6 after a clear no leave times count as published`() = runTest {
        val h = CalendarHarness()
        val service = h.service(h.resolver(TravelPort { error("invented failure") }), backgroundScope)
        service.start()
        runCurrent()

        service.clearLinkContent()

        assertNull(service.rebuiltFromMs.value)
        assertNull(service.leaveTimesReadyFromMs.value)
    }

    @Test
    fun `C6 with nobody wanting leave-by the state is published at once`() = runTest {
        val h = CalendarHarness()
        h.settings.setCalendarContextNext(false)
        h.settings.setProactiveLeave(false)
        h.settings.setProactiveLate(false)
        h.settings.setProactiveBriefing(ProactiveBriefing.OFF)
        val travel = TravelPort { awaitCancellation() }
        val service = h.service(h.resolver(travel), backgroundScope)

        service.start()
        runCurrent()

        assertEquals(t0, service.leaveTimesReadyFromMs.value)
        assertEquals(0, travel.calls)
    }

    @Test
    fun `F6 a clear during the first lookup stops the rebuild and keeps nothing`() = runTest {
        val h = CalendarHarness()
        val answer = CompletableDeferred<AddressCandidate?>()
        val asked = mutableListOf<String>()
        val travel = TravelPort { awaitCancellation() }
        val resolver = h.resolver(travel) { text ->
            asked += text
            answer.await()
        }
        val service = h.service(resolver, backgroundScope)
        service.start()
        runCurrent()

        service.clearLinkContent()
        resolver.clearLinkContent()
        answer.complete(candidate)
        runCurrent()

        assertEquals(listOf("Invented Street 1"), asked)
        assertEquals("no travel request after the clear", 0, travel.calls)
        val kept = resolver.resolvePlace("Invented Street 1", online = false, allowGeocode = false)
        assertEquals(EventPlace.Unresolved, kept.place)
    }

    @Test
    fun `F8 hyphenated meeting words are online unless an address stands beside them`() {
        listOf("Teams-meeting", "Zoom-meeting", "Skype-meeting", "Online-meeting")
            .forEach { assertTrue(it, CalendarLeaveByResolver.isOnline(it, false)) }
        assertTrue(!CalendarLeaveByResolver.isOnline("Zoom-meeting, Hoofdstraat 1", false))
    }
}
