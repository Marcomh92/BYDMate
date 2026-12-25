package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13Event
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ReminderPlaceResolver` event-ref projection (D-13): a reminder placed at an event resolves
 * through the calendar's effective detail level — `busy` hides title and place (not found) —
 * and places taken from phone content get the neutral labels `Appointment` and `Destination`.
 *
 * Logic verified: [ReminderPlaceResolver.resolve] for event and contact refs over the local store.
 */
class ReminderPlaceResolverTest {

    private fun resolver(level: CalendarDetailLevel) = ReminderPlaceResolver(
        memory = mockk<MemoryStore>(relaxed = true),
        savedPlaces = mockk<SavedPlacesPort>(relaxed = true),
        calendar = mockk<CalendarReadPort>(relaxed = true) {
            every { detailLevel(any()) } returns level
            every { phoneZone() } returns P13_ZONE
        },
    )

    private fun eventRef(store: EntityStore): String = p13Event(
        store = store,
        startMs = p13At(9, 30),
        title = "Dentist",
        location = "Dentist Practice 1",
        lat = 52.10,
        lon = 5.13,
    ).ref.value

    @Test
    fun `busy event resolves as not found even with coordinates`() = runTest {
        val store = EntityStore()
        assertEquals(
            PlaceResolution.NotFound,
            resolver(CalendarDetailLevel.BUSY).resolve(eventRef(store), store),
        )
    }

    // M3: the label is stored and backed up, so it never carries the title or the address.
    @Test
    fun `event place gets the neutral appointment label at every visible detail level`() = runTest {
        for (level in listOf(CalendarDetailLevel.TIME_PLACE, CalendarDetailLevel.FULL)) {
            val store = EntityStore()
            val resolution = resolver(level).resolve(eventRef(store), store)

            assertTrue(resolution is PlaceResolution.Found)
            val place = (resolution as PlaceResolution.Found).place
            assertEquals("Appointment", place.label)
            assertEquals(52.10, place.lat, 1e-9)
            assertEquals(5.13, place.lon, 1e-9)
        }
    }

    @Test
    fun `contact address gets the neutral destination label`() = runTest {
        val store = EntityStore()
        val ref = store.allocate(EntityKind.CONTACT)
        store.put(
            Entity.Contact(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "test", backend = "fake", turnId = 0L),
                name = "Anna de Vries",
                addresses = listOf("Dorpsstraat 12, Utrecht"),
            ),
        )
        val places = mockk<SavedPlacesPort> {
            coEvery { lookupAddress("Dorpsstraat 12, Utrecht") } returns AddressLookupOutcome.Candidates(
                listOf(AddressCandidate("Dorpsstraat 12, Utrecht", 52.09, 5.12)),
                backend = "fake",
            )
        }
        val resolver = ReminderPlaceResolver(
            memory = mockk<MemoryStore>(relaxed = true),
            savedPlaces = places,
            calendar = mockk<CalendarReadPort>(relaxed = true),
        )

        val resolution = resolver.resolve(ref.value, store)

        assertEquals(PlaceResolution.Found(ResolvedPlace(52.09, 5.12, "Destination")), resolution)
    }
}
