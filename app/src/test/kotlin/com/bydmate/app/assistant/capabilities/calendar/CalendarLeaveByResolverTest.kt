package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.di.AssistantV3CalendarModule
import com.bydmate.app.phonelink.LinkContentGate
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `CalendarLeaveByResolver` (P10-T1): the Section 4.4.4 resolution order (saved place, then
 * Home/Work/memory slot, then confident geocode), the deferred answer when the caller's geocode
 * budget is spent, the per-text geocode cache and its AV-16 clearing, online markers, and the
 * leave-by computation (no key, departure-time request beyond 30 minutes, traffic fallback).
 *
 * Logic verified: `CalendarLeaveByResolver.resolvePlace` and `leaveBy` over the local harness.
 */
class CalendarLeaveByResolverTest {

    @Test
    fun `saved place with an exact name or address match wins without geocoding`() = runTest {
        val h = CalendarHarness()
        h.savedPlaces.foundPlace = SavedPlace(
            id = 1L, name = "Invented Office", address = "Invented Street 1", lat = 52.10, lon = 5.13,
        )
        h.geocodeResult = AddressCandidate(formatted = "Elsewhere 9", lat = 1.0, lon = 2.0)

        val byName = h.leaveBy.resolvePlace("invented office", online = false)
        assertEquals(EventPlace.Resolved(52.10, 5.13, "invented office"), byName)
        val byAddress = h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(EventPlace.Resolved(52.10, 5.13, "Invented Street 1"), byAddress)
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `saved place with only a partial name match falls through to geocoding`() = runTest {
        val h = CalendarHarness()
        // The contains-match the port returns still goes through the resolver's equality check.
        h.savedPlaces.foundPlace = SavedPlace(
            id = 1L, name = "Invented Office Park", address = null, lat = 52.10, lon = 5.13,
        )
        h.geocodeResult = AddressCandidate(formatted = "Invented Office 3", lat = 52.11, lon = 5.14)

        val place = h.leaveBy.resolvePlace("Invented Office", online = false)
        assertEquals(EventPlace.Resolved(52.11, 5.14, "Invented Office"), place)
        assertEquals(1, h.geocodeCalls)
    }

    @Test
    fun `home and work slots resolve through memory without geocoding`() = runTest {
        val h = CalendarHarness()
        h.memoryPlaceOutcome = PlaceSlotOutcome.Found(
            PlaceSlot(label = "home", address = "Invented Lane 2", lat = 52.20, lon = 5.20),
        )
        val place = h.leaveBy.resolvePlace("home", online = false)
        assertEquals(EventPlace.Resolved(52.20, 5.20, "home"), place)
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `confident geocode resolves once and is cached per location text`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)

        val first = h.leaveBy.resolvePlace("Invented Street 1", online = false)
        val second = h.leaveBy.resolvePlace("invented street 1", online = false)
        assertEquals(first, second)
        assertEquals(EventPlace.Resolved(52.10, 5.13, "Invented Street 1"), first)
        assertEquals(1, h.geocodeCalls)

        // AV-16 clearing empties the cache, so the next read geocodes again.
        h.leaveBy.clearLinkContent()
        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(2, h.geocodeCalls)
    }

    @Test
    fun `geocode cache expires after the ten minute TTL`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)

        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(1, h.geocodeCalls)

        h.wallNow = T0 + CalendarLeaveByResolver.PLACE_CACHE_TTL_MS + 1
        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(2, h.geocodeCalls)
    }

    @Test
    fun `pruneLinkContent drops cached places older than the max age only`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)

        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(1, h.geocodeCalls)

        // A prune inside the max age keeps the entry; the next read stays cached.
        h.leaveBy.pruneLinkContent(nowWallMs = T0 + 59_999L, maxAgeMs = 60_000L)
        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(1, h.geocodeCalls)

        // Past the max age the entry is dropped, so the next read geocodes again even though
        // the wall clock (and therefore the TTL check) has not moved.
        h.leaveBy.pruneLinkContent(nowWallMs = T0 + 60_001L, maxAgeMs = 60_000L)
        h.leaveBy.resolvePlace("Invented Street 1", online = false)
        assertEquals(2, h.geocodeCalls)
    }

    @Test
    fun `budget-spent resolution defers without calling the geocoder`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        val resolution = h.leaveBy.resolvePlace(
            location = "Invented Street 1", online = false, allowGeocode = false,
        )
        assertEquals(EventPlace.Unresolved, resolution.place)
        assertTrue(resolution.deferred)
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `online markers and blank locations short-circuit`() = runTest {
        val h = CalendarHarness()
        assertEquals(
            EventPlace.Online,
            h.leaveBy.resolvePlace("Microsoft Teams meeting", online = false),
        )
        assertEquals(
            EventPlace.Online,
            h.leaveBy.resolvePlace("https://meet.example.invalid/x", online = false),
        )
        assertEquals(EventPlace.Online, h.leaveBy.resolvePlace(null, online = true))
        assertEquals(EventPlace.NoLocation, h.leaveBy.resolvePlace(null, online = false))
        assertEquals(EventPlace.NoLocation, h.leaveBy.resolvePlace("   ", online = false))
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `CAL-07 join-marker google meet link is online without geocoding`() = runTest {
        val h = CalendarHarness()
        assertEquals(
            EventPlace.Online,
            h.leaveBy.resolvePlace("Join with Google Meet: https://meet.google.com/abc-defg-hij", online = false),
        )
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `D-11 phone online flag with a street address still resolves the street`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Kerkstraat 1", lat = 52.10, lon = 5.13)

        val place = h.leaveBy.resolvePlace("Kerkstraat 1", online = true)

        assertEquals(EventPlace.Resolved(52.10, 5.13, "Kerkstraat 1"), place)
        assertEquals(1, h.geocodeCalls)
    }

    @Test
    fun `D-11 Microsoft Teams Meeting marker alone is online without geocoding`() = runTest {
        val h = CalendarHarness()

        val place = h.leaveBy.resolvePlace("Microsoft Teams Meeting", online = false)

        assertEquals(EventPlace.Online, place)
        assertEquals(0, h.geocodeCalls)
    }

    @Test
    fun `CAL-07 street address with a teams marker is not online and is geocoded`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = null
        assertEquals(
            EventPlace.Unresolved,
            h.leaveBy.resolvePlace("Kerkstraat 1; Teams Meeting", online = false),
        )
        assertTrue("a street address beats the online marker, so the geocoder is asked", h.geocodeCalls >= 1)
    }

    @Test
    fun `unmatched location stays unresolved`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = null
        assertEquals(
            EventPlace.Unresolved,
            h.leaveBy.resolvePlace("Nowhere Invented 99", online = false),
        )
    }

    @Test
    fun `leaveBy without a maps key never asks the travel port`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = false
        val outcome = h.leaveBy.leaveBy(
            startMs = T0 + 7_200_000L,
            place = EventPlace.Resolved(52.10, 5.13, "Invented Street 1"),
            nowMs = T0,
        )
        assertEquals(LeaveOutcome.NoMapsKey, outcome)
        assertEquals(0, h.travel.requests.size)
    }

    @Test
    fun `leaveBy asks for departure time only beyond thirty minutes`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = false),
        )
        val place = EventPlace.Resolved(52.10, 5.13, "Invented Street 1")

        val near = h.leaveBy.leaveBy(startMs = T0 + 10 * 60_000L, place = place, nowMs = T0)
        assertEquals(LeaveOutcome.Computed(T0 + 10 * 60_000L - 25 * 60_000L, 20, false), near)
        assertNull(h.travel.requests.last().departureEpochMs)

        val far = h.leaveBy.leaveBy(startMs = T0 + 2 * 3_600_000L, place = place, nowMs = T0)
        assertEquals(
            LeaveOutcome.Computed(T0 + 2 * 3_600_000L - 25 * 60_000L, 20, false),
            far,
        )
        assertEquals(T0 + 2 * 3_600_000L - 5 * 60_000L, h.travel.requests.last().departureEpochMs)
    }

    @Test
    fun `leaveBy is unavailable when the estimate has no positive minutes`() = runTest {
        val h = CalendarHarness()
        h.mapsKeyPresent = true
        h.travel.outcome = TravelTimeOutcome.Estimate(TravelTimeEstimate(minutes = null))
        val outcome = h.leaveBy.leaveBy(
            startMs = T0 + 7_200_000L,
            place = EventPlace.Resolved(52.10, 5.13, "Invented Street 1"),
            nowMs = T0,
        )
        assertEquals(LeaveOutcome.Unavailable, outcome)
    }

    @Test
    fun `D-1 the DI-registered resolver clears its place cache only when CALENDAR is revoked`() = runTest {
        // The production provider registers the resolver with PhoneContentKind.CALENDAR, so a
        // calendar switch-off (PhoneContentAccess -> gate.clearKind(CALENDAR)) empties the
        // geocode cache at once; revoking another kind must not.
        val h = CalendarHarness()
        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        val gate = LinkContentGate(backgroundScope, wallClock = { h.wallNow }, elapsedClock = { h.wallNow })
        val geocode = mockk<GeocodeChain> {
            coEvery { resolveConfident(any()) } answers {
                h.geocodeCalls += 1
                h.geocodeResult
            }
        }
        val resolver = AssistantV3CalendarModule.provideCalendarLeaveBy(
            settings = h.leaveBySettings,
            savedPlaces = h.savedPlaces,
            memory = h.memory,
            travelTime = h.travel,
            geocode = geocode,
            contentGate = gate,
            phoneTime = FakePhoneTimeSource.of({ h.wallNow }, java.time.ZoneId.of("Europe/Amsterdam")),
        )

        resolver.resolvePlace("Invented Street 1", online = false)
        resolver.resolvePlace("Invented Street 1", online = false)
        assertEquals(1, h.geocodeCalls)

        gate.clearKind(PhoneContentKind.MESSAGES)
        resolver.resolvePlace("Invented Street 1", online = false)
        assertEquals("a messages revocation must not clear the calendar place cache", 1, h.geocodeCalls)

        gate.clearKind(PhoneContentKind.CALENDAR)
        resolver.resolvePlace("Invented Street 1", online = false)
        assertEquals("calendar switch-off clears the geocode cache at once (D-1)", 2, h.geocodeCalls)
    }

    private companion object {
        val T0: Long = CalendarHarness.T0
    }

    // ---------------------------------------------------------------- take-over D7, D9, L3

    @Test
    fun `D7 Dutch Teams and bare product names are online while an address beside them is not`() {
        listOf("Microsoft Teams-vergadering", "Teams-vergadering", "Microsoft Teams", "Teams", "Online")
            .forEach { assertTrue(it, CalendarLeaveByResolver.isOnline(it, false)) }
        listOf("Teams, Hoofdstraat 1", "Teamsweg 4", "Onlinestraat 2")
            .forEach { assertTrue(it, !CalendarLeaveByResolver.isOnline(it, false)) }
    }

    @Test
    fun `D9 a lookup that found nothing is asked again after a few minutes`() = runTest {
        val h = CalendarHarness()
        h.geocodeResult = null
        assertEquals(EventPlace.Unresolved, h.leaveBy.resolvePlace("Invented Street 1", online = false))

        h.geocodeResult = AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        h.wallNow += 6 * 60_000L

        assertEquals(
            EventPlace.Resolved(52.10, 5.13, "Invented Street 1"),
            h.leaveBy.resolvePlace("Invented Street 1", online = false),
        )
        assertEquals(2, h.geocodeCalls)
    }

    @Test
    fun `L3 the DI resolver stamps places with the phone clock it is pruned with`() = runTest {
        // A phone clock years ahead of the car: a car-clock stamp would look long expired.
        val phoneNowMs = System.currentTimeMillis() + 10L * 365 * 24 * 3_600_000L
        val geocode = mockk<GeocodeChain>()
        coEvery { geocode.resolveConfident(any()) } returns
            AddressCandidate(formatted = "Invented Street 1", lat = 52.10, lon = 5.13)
        val h = CalendarHarness()
        val resolver = AssistantV3CalendarModule.provideCalendarLeaveBy(
            settings = h.leaveBySettings,
            savedPlaces = h.savedPlaces,
            memory = h.memory,
            travelTime = h.travel,
            geocode = geocode,
            contentGate = mockk<LinkContentGate>(relaxed = true),
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(
                { phoneNowMs },
                java.time.ZoneId.of(CalendarHarness.ZONE_ID),
            ),
        )
        resolver.resolvePlace("Invented Street 1", online = false)

        resolver.pruneLinkContent(phoneNowMs, 3_600_000L)
        resolver.resolvePlace("Invented Street 1", online = false)

        io.mockk.coVerify(exactly = 1) { geocode.resolveConfident(any()) }
    }
}
