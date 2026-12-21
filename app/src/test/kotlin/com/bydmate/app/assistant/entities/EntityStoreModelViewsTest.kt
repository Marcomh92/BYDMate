package com.bydmate.app.assistant.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Entity refs, store allocation/upgrade and masked model views (Section 4.8). */
class EntityStoreModelViewsTest {

    private fun provenance(tool: String = "place_details") = Provenance(tool, "fake", turnId = 1L)

    private fun contact(
        ref: EntityRef,
        level: EntityLevel = EntityLevel.SUMMARY,
        name: String = "Jan Bakker",
        lookupKey: String? = "jan-bakker",
        numbers: List<Entity.ContactNumber> = emptyList(),
    ) = Entity.Contact(
        ref = ref,
        level = level,
        provenance = provenance("contact_details"),
        name = name,
        lookupKey = lookupKey,
        numbers = numbers,
    )

    @Suppress("LongParameterList") // test builder: every field is varied by some test
    private fun place(
        ref: EntityRef,
        level: EntityLevel = EntityLevel.SUMMARY,
        name: String = "Albert Heijn Damrak",
        address: String? = "Damrak 70, Amsterdam",
        phone: String? = null,
        lat: Double? = 52.374,
        lon: Double? = 4.899,
        providerId: String? = "ah-damrak",
    ) = Entity.Place(
        ref = ref,
        level = level,
        provenance = provenance(),
        name = name,
        address = address,
        lat = lat,
        lon = lon,
        phone = phone,
        hours = "07:00-22:00",
        openNow = true,
        closesAt = "22:00",
        distanceKm = 0.6,
        travelMin = 6,
        providerId = providerId,
    )

    @Test
    fun `refs allocate per kind and are never reused`() {
        val store = EntityStore()
        assertEquals("p1", store.allocate(EntityKind.PLACE).value)
        assertEquals("p2", store.allocate(EntityKind.PLACE).value)
        assertEquals("c1", store.allocate(EntityKind.CONTACT).value)
        assertEquals("a1", store.allocate(EntityKind.ADDRESS).value)
        assertEquals("w1", store.allocate(EntityKind.WEATHER).value)
        store.clear()
        // clear() is a test-only reset; a live store never reuses (covered by monotonic counters pre-clear).
        assertEquals("p1", store.allocate(EntityKind.PLACE).value)
    }

    @Test
    fun `putting an entity raises its kind counter`() {
        val store = EntityStore()
        store.put(place(EntityRef.of(EntityKind.PLACE, 5)))
        assertEquals("p6", store.allocate(EntityKind.PLACE).value)
    }

    @Test
    fun `ref parsing rejects card ids zero padded and unknown prefixes`() {
        assertEquals(EntityKind.PLACE, EntityRef.parseOrNull("p12")?.kind)
        assertEquals(12, EntityRef.parseOrNull("p12")?.ordinal)
        assertNull(EntityRef.parseOrNull("k1"))
        assertNull(EntityRef.parseOrNull("p0"))
        assertNull(EntityRef.parseOrNull("p01"))
        assertNull(EntityRef.parseOrNull("x1"))
        assertNull(EntityRef.parseOrNull("route2"))
        assertTrue(EntityRef.parseOrNull("route")!!.isRoute)
        assertEquals(EntityKind.WEATHER, EntityRef.parseOrNull(" w3 ")?.kind)
    }

    @Test
    fun `upgrade merges detail over summary keeping known fields`() {
        val store = EntityStore()
        val ref = store.allocate(EntityKind.PLACE)
        store.put(place(ref))
        val detail = place(
            ref = ref,
            level = EntityLevel.DETAIL,
            address = null,
            phone = "+31 20 555 0102",
        ).copy(provenance = Provenance("place_details", "fake", turnId = 2L))
        val merged = store.upgrade(detail) as Entity.Place

        assertEquals(EntityLevel.DETAIL, merged.level)
        assertEquals("+31 20 555 0102", merged.phone)
        assertEquals("summary address survives a null detail address", "Damrak 70, Amsterdam", merged.address)
        assertEquals(0.6, merged.distanceKm!!, 0.0)
        assertEquals(2L, merged.provenance.turnId)
    }

    @Test
    fun `contact lookup by key finds the contact and ignores blanks unknowns and places`() {
        val store = EntityStore()
        val placeRef = store.allocate(EntityKind.PLACE)
        store.put(place(placeRef, providerId = "place-only-key"))
        val contactRef = store.allocate(EntityKind.CONTACT)
        store.put(contact(contactRef))

        assertEquals(contactRef, store.contactByLookupKey("jan-bakker")?.ref)
        assertEquals(placeRef, store.placeByProviderId("place-only-key")?.ref)
        // Kind isolation: a key carried only by the wrong kind must not resolve.
        assertNull(store.contactByLookupKey("place-only-key"))
        assertNull(store.placeByProviderId("jan-bakker"))
        assertNull(store.contactByLookupKey(""))
        assertNull(store.contactByLookupKey("   "))
        assertNull(store.contactByLookupKey("nobody"))
        assertNull(store.placeByProviderId(""))
        assertNull(store.placeByProviderId("  "))
        assertNull(store.placeByProviderId("nobody"))
    }

    @Test
    fun `place lookup by provider id stays inside its backend namespace`() {
        val store = EntityStore()
        val osmRef = store.allocate(EntityKind.PLACE)
        store.put(place(osmRef, providerId = "osm:ah-1"))
        val googleRef = store.allocate(EntityKind.PLACE)
        store.put(place(googleRef, providerId = "google:ah-1"))

        assertEquals(osmRef, store.placeByProviderId("osm:ah-1")?.ref)
        assertEquals(googleRef, store.placeByProviderId("google:ah-1")?.ref)
        assertNull(store.placeByProviderId("brave:ah-1"))
        assertNull(store.placeByProviderId("ah-1"))
    }

    @Test
    fun `contact lookup returns the first stored contact for a duplicate key`() {
        // Contract pinned here: earliest-registered wins, so a ref already shown or picked
        // stays the resolution target when a duplicate registration lands later.
        val store = EntityStore()
        val firstRef = store.allocate(EntityKind.CONTACT)
        store.put(contact(firstRef))
        val secondRef = store.allocate(EntityKind.CONTACT)
        store.put(contact(secondRef, name = "Jan Bakker (duplicate registration)"))

        assertEquals(firstRef, store.contactByLookupKey("jan-bakker")?.ref)
        assertEquals("Jan Bakker", store.contactByLookupKey("jan-bakker")?.name)
    }

    @Test
    fun `contact lookup key survives a summary to detail upgrade at the same ref`() {
        val store = EntityStore()
        val ref = store.allocate(EntityKind.CONTACT)
        store.put(contact(ref))

        // The detail leaves lookupKey unknown (null), so the summary key must survive the merge.
        val merged = store.upgrade(
            contact(
                ref = ref,
                level = EntityLevel.DETAIL,
                lookupKey = null,
                numbers = listOf(Entity.ContactNumber("mobile", "+31 6 5555 3302")),
            ),
        ) as Entity.Contact

        assertEquals(ref, merged.ref)
        assertEquals(EntityLevel.DETAIL, merged.level)
        assertEquals("jan-bakker", merged.lookupKey)
        assertEquals(1, merged.numbers.size)
        assertEquals(ref, store.contactByLookupKey("jan-bakker")?.ref)
    }

    @Test
    fun `model views never emit lookup keys or provider ids and contact numbers stay masked`() {
        val contactView = ModelViews.contactDetail(
            contact(
                EntityRef.of(EntityKind.CONTACT, 1),
                level = EntityLevel.DETAIL,
                numbers = listOf(Entity.ContactNumber("mobile", "+31 6 5555 3302")),
            ),
        )
        assertFalse(contactView.has("lookup_key"))
        assertFalse(contactView.has("lookupKey"))
        assertFalse("contact view must not leak its lookup key", contactView.toString().contains("jan-bakker"))
        assertFalse("contact view must not leak the raw number", contactView.toString().contains("5555 3302"))

        val placeView = ModelViews.placeDetail(
            place(EntityRef.of(EntityKind.PLACE, 1), level = EntityLevel.DETAIL, phone = "+31 20 555 0102"),
        )
        assertFalse(placeView.has("provider_id"))
        assertFalse(placeView.has("providerId"))
        assertFalse("place view must not leak its provider id", placeView.toString().contains("ah-damrak"))
        // D5.3: the detail view exposes the backend business phone; contacts stay masked above.
        assertEquals("+31 20 555 0102", placeView.getString("phone"))
    }

    @Test
    fun `place summary view masks coordinates and phone`() {
        val view = ModelViews.placeSummary(place(EntityRef.of(EntityKind.PLACE, 1), phone = "+31 20 555 0102"))
        assertEquals("p1", view.getString("ref"))
        assertTrue(view.getBoolean("has_phone"))
        assertFalse("summary must not leak lat", view.has("lat"))
        assertFalse("summary must not leak lon", view.has("lon"))
        assertFalse("summary must not leak the raw phone", view.toString().contains("555 0102"))
        assertFalse("summary keeps has_phone only, never the phone key", view.has("phone"))
        assertFalse("summary must not leak provider id", view.has("provider_id"))
        assertEquals(0.6, view.getDouble("distance_km"), 0.0)
    }

    @Test
    fun `place summary without phone reports has_phone false`() {
        val view = ModelViews.placeSummary(place(EntityRef.of(EntityKind.PLACE, 1)))
        assertFalse(view.getBoolean("has_phone"))
    }

    @Test
    fun `place detail view adds hours and exposes the trimmed business phone`() {
        val view = ModelViews.placeDetail(
            place(
                EntityRef.of(EntityKind.PLACE, 1),
                level = EntityLevel.DETAIL,
                phone = "  +31 20 555 0102  ",
            ),
        )
        assertEquals("07:00-22:00", view.getString("hours"))
        assertTrue(view.getBoolean("has_phone"))
        assertEquals("+31 20 555 0102", view.getString("phone"))
    }

    @Test
    fun `place detail view keeps a dutch national number unchanged trimmed only`() {
        val stored = place(
            EntityRef.of(EntityKind.PLACE, 1),
            level = EntityLevel.DETAIL,
            phone = " 06 12345678 ",
        )

        val detail = ModelViews.placeDetail(stored)
        assertEquals("06 12345678", detail.getString("phone"))

        val summary = ModelViews.placeSummary(stored)
        assertTrue(summary.getBoolean("has_phone"))
        assertFalse("summary never carries the number itself", summary.has("phone"))
    }

    @Test
    fun `place detail view without a phone omits the phone key`() {
        val view = ModelViews.placeDetail(
            place(EntityRef.of(EntityKind.PLACE, 1), level = EntityLevel.DETAIL),
        )
        assertFalse(view.has("phone"))
        assertFalse(view.getBoolean("has_phone"))
    }

    @Test
    fun `contact detail view masks numbers to label and last four`() {
        val contact = Entity.Contact(
            ref = EntityRef.of(EntityKind.CONTACT, 1),
            level = EntityLevel.DETAIL,
            provenance = provenance("contact_details"),
            name = "Anna de Vries",
            numbers = listOf(
                Entity.ContactNumber(label = "mobile", number = "+31 6 1234 4821"),
                Entity.ContactNumber(label = null, number = "020 555 1170"),
            ),
            addresses = listOf("Prinsengracht 420, Amsterdam"),
        )
        val view = ModelViews.contactDetail(contact)
        val json = view.toString()
        assertFalse("raw number must never reach the model", json.contains("1234 4821"))
        assertFalse(json.contains("555 1170"))
        val numbers = view.getJSONArray("numbers")
        assertEquals(2, numbers.length())
        assertEquals("mobile", numbers.getJSONObject(0).getString("label"))
        assertEquals("4821", numbers.getJSONObject(0).getString("last4"))
        assertEquals(1, numbers.getJSONObject(0).getInt("index"))
        assertEquals("", numbers.getJSONObject(1).getString("label"))
        assertTrue(view.getBoolean("has_address"))
    }

    @Test
    fun `contact summary carries no numbers at all`() {
        val contact = Entity.Contact(
            ref = EntityRef.of(EntityKind.CONTACT, 4),
            level = EntityLevel.SUMMARY,
            provenance = provenance("contact_details"),
            name = "Anna de Vries",
            numbers = listOf(Entity.ContactNumber("mobile", "+31 6 1234 4821")),
        )
        val view = ModelViews.contactSummary(contact)
        assertFalse(view.has("numbers"))
        assertFalse(view.getBoolean("has_address"))
    }

    @Test
    fun `address and weather views render refs and fields`() {
        val address = Entity.Address(
            ref = EntityRef.of(EntityKind.ADDRESS, 2),
            level = EntityLevel.SUMMARY,
            provenance = provenance("navigate"),
            formatted = "Kerkstraat 12, Haarlem",
            lat = 52.387,
            lon = 4.646,
        )
        val addressView = ModelViews.addressView(address)
        assertEquals("a2", addressView.getString("ref"))
        assertTrue(addressView.getBoolean("has_coordinates"))

        val weather = Entity.Weather(
            ref = EntityRef.of(EntityKind.WEATHER, 1),
            level = EntityLevel.DETAIL,
            provenance = provenance("get_weather"),
            location = "Amsterdam",
            now = Entity.WeatherNow(tempC = 18.0, text = "Clear", precipChancePct = 10),
            forecast = listOf(Entity.WeatherDay(date = "2026-12-19", text = "Cloudy", minC = 12.0, maxC = 19.0)),
        )
        val weatherView = ModelViews.weatherView(weather)
        assertEquals("w1", weatherView.getString("ref"))
        assertEquals("Amsterdam", weatherView.getString("where"))
        assertEquals(18.0, weatherView.getJSONObject("now").getDouble("temp_c"), 0.0)
        assertEquals(1, weatherView.getJSONArray("days").length())
    }

    @Test
    fun `spoken single applies only to a named found result`() {
        val log = PresentationLog { 1_000L }
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        val recorded = log.recordReply(
            LookupPresentation.Found(ref, "Albert Heijn Damrak"),
            replyText = "Yes, the Albert Heijn Damrak is open until ten.",
            turnId = 1L,
        )
        assertEquals(ref, recorded)
        assertEquals(PresentationHow.SPOKEN_SINGLE, log.latest(ref)?.how)
    }

    @Test
    fun `spoken single does not apply to multiple matches`() {
        val log = PresentationLog { 1_000L }
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        val recorded = log.recordReply(
            LookupPresentation.Multiple(listOf(ref)),
            replyText = "Albert Heijn Damrak is open.",
            turnId = 1L,
        )
        assertNull(recorded)
        assertNull(log.latest(ref))
    }

    @Test
    fun `spoken single requires the exact name as a whole word`() {
        val log = PresentationLog { 1_000L }
        val ref = EntityRef.of(EntityKind.CONTACT, 1)
        assertNull(
            "a short name must not match inside other words (can't, anyone)",
            log.recordReply(
                LookupPresentation.Found(ref, "An"),
                replyText = "I can't reach anyone now, the line is busy.",
                turnId = 1L,
            ),
        )
        assertEquals(
            ref,
            log.recordReply(
                LookupPresentation.Found(ref, "Anna"),
                replyText = "Calling Anna now.",
                turnId = 1L,
            ),
        )
        assertEquals(PresentationHow.SPOKEN_SINGLE, log.latest(ref)?.how)
    }

    @Test
    fun `presentation window requires an earlier turn inside ten minutes`() {
        var now = 100_000L
        val log = PresentationLog { now }
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        log.recordCard(ref, turnId = 1L, atMs = now)

        assertFalse("same turn never counts", log.wasPresented(ref, currentTurnId = 1L, nowMs = now))
        assertTrue(log.wasPresented(ref, currentTurnId = 2L, nowMs = now))
        assertTrue(
            "exactly ten minutes later still counts",
            log.wasPresented(ref, currentTurnId = 2L, nowMs = now + 600_000L),
        )
        assertFalse(
            "one millisecond past the window does not count",
            log.wasPresented(ref, currentTurnId = 2L, nowMs = now + 600_001L),
        )
        now = 0L
        assertFalse("a future-stamped record fails closed", log.wasPresented(ref, currentTurnId = 2L, nowMs = now))
    }
}
