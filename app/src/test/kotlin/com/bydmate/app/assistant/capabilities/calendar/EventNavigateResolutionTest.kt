package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.navigation.DestinationFailure
import com.bydmate.app.assistant.capabilities.navigation.DestinationResolution
import com.bydmate.app.assistant.capabilities.navigation.DestinationResolver
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `navigate{to:e1}` resolution (Section 4.4.4, P10-T1): an event whose location never resolved
 * routes by its location text with `approximate:true`, an event with coordinates routes to the
 * point exactly, and an online or location-less event answers `NO_LOCATION`. The navigation
 * suites already cover the tool-level `approximate` flag; this pins the resolver contract the
 * calendar leave-by resolution feeds.
 *
 * Logic verified: `DestinationResolver.resolve` for event refs over the local store.
 */
class EventNavigateResolutionTest {

    private class Fixture(
        detailLevel: CalendarDetailLevel = CalendarDetailLevel.FULL,
    ) {
        val store = EntityStore()
        val clock = FakeClock(startMs = T0)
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
            eventDetail = { detailLevel },
            zone = { java.time.ZoneId.of("Europe/Amsterdam") },
        )

        fun putEvent(
            title: String = "Invented event",
            location: String? = null,
            lat: Double? = null,
            lon: Double? = null,
            online: Boolean = false,
        ): String {
            val ref = store.allocate(EntityKind.EVENT)
            store.put(
                Entity.Event(
                    ref = ref,
                    level = EntityLevel.DETAIL,
                    provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                    instanceBeginMs = T0,
                    eventId = "evt-1",
                    title = title,
                    startMs = T0,
                    location = location,
                    lat = lat,
                    lon = lon,
                    online = online,
                ),
            )
            return ref.value
        }
    }

    @Test
    fun `unresolved event location routes by text as approximate`() = runTest {
        val f = Fixture()
        val ref = f.putEvent(location = "Invented Street 1")

        val resolution = f.resolver.resolve(ref) as DestinationResolution.Resolved

        assertTrue(resolution.approximate)
        val destination = resolution.destination as RouteDestination.Text
        assertEquals("Invented Street 1", destination.query)
        // O-3: the route label is always the neutral appointment label, never the event title.
        assertEquals("Appointment", destination.label)
    }

    @Test
    fun `resolved event coordinates route to the point without approximate`() = runTest {
        val f = Fixture()
        val ref = f.putEvent(location = "Invented Street 1", lat = 52.10, lon = 5.13)

        val resolution = f.resolver.resolve(ref) as DestinationResolution.Resolved

        assertFalse(resolution.approximate)
        val destination = resolution.destination as RouteDestination.Coordinates
        assertEquals(52.10, destination.lat, 1e-9)
        assertEquals(5.13, destination.lon, 1e-9)
        assertEquals("Appointment", destination.label)
    }

    @Test
    fun `online event answers NO_LOCATION`() = runTest {
        val f = Fixture()
        val ref = f.putEvent(location = "https://meet.example.invalid/invented", online = true)

        val resolution = f.resolver.resolve(ref)

        assertEquals(
            DestinationResolution.Failure(DestinationFailure.NO_LOCATION),
            resolution,
        )
    }

    @Test
    fun `event without location or coordinates answers NO_LOCATION`() = runTest {
        val f = Fixture()
        val ref = f.putEvent()

        val resolution = f.resolver.resolve(ref)

        assertEquals(
            DestinationResolution.Failure(DestinationFailure.NO_LOCATION),
            resolution,
        )
    }

    @Test
    fun `CAL-04 busy event with coordinates answers NO_LOCATION and leaks no place`() = runTest {
        val f = Fixture(detailLevel = CalendarDetailLevel.BUSY)
        val ref = f.putEvent(title = "Hidden title sentinel", location = "Invented Street 1", lat = 52.10, lon = 5.13)

        val resolution = f.resolver.resolve(ref)

        assertEquals(
            DestinationResolution.Failure(DestinationFailure.NO_LOCATION),
            resolution,
        )
    }

    @Test
    fun `CAL-04 time and place event routes to coordinates labelled Appointment`() = runTest {
        val f = Fixture(detailLevel = CalendarDetailLevel.TIME_PLACE)
        val ref = f.putEvent(title = "Hidden title sentinel", location = "Invented Street 1", lat = 52.10, lon = 5.13)

        val resolution = f.resolver.resolve(ref) as DestinationResolution.Resolved

        assertFalse(resolution.approximate)
        val destination = resolution.destination as RouteDestination.Coordinates
        assertEquals(52.10, destination.lat, 1e-9)
        assertEquals(5.13, destination.lon, 1e-9)
        assertEquals("Appointment", destination.label)
    }

    @Test
    fun `CAL-04 busy event with only location text answers NO_LOCATION`() = runTest {
        val f = Fixture(detailLevel = CalendarDetailLevel.BUSY)
        val ref = f.putEvent(title = "Hidden title sentinel", location = "Invented Street 1")

        val resolution = f.resolver.resolve(ref)

        assertEquals(
            DestinationResolution.Failure(DestinationFailure.NO_LOCATION),
            resolution,
        )
    }

    @Test
    fun `CAL-04 time and place event with only location text routes by text labelled Appointment`() = runTest {
        val f = Fixture(detailLevel = CalendarDetailLevel.TIME_PLACE)
        val ref = f.putEvent(title = "Hidden title sentinel", location = "Invented Street 1")

        val resolution = f.resolver.resolve(ref) as DestinationResolution.Resolved

        assertTrue(resolution.approximate)
        val destination = resolution.destination as RouteDestination.Text
        assertEquals("Invented Street 1", destination.query)
        assertEquals("Appointment", destination.label)
    }

    @Test
    fun `unknown event ref answers NOT_FOUND`() = runTest {
        val f = Fixture()

        val resolution = f.resolver.resolve("e99")

        assertEquals(
            DestinationResolution.Failure(DestinationFailure.NOT_FOUND),
            resolution,
        )
    }

    private companion object {
        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val T0: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, java.time.ZoneId.of("Europe/Amsterdam"),
        ).toInstant().toEpochMilli()
    }
}
