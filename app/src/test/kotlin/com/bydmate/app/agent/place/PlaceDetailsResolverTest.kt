package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.RouteAnchor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.io.InterruptedIOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Policy contract of [PlaceDetailsResolver]: `auto` prefers Google with an OSM fallback and never
 * touches Brave, explicit backends fail honestly on a missing key, keys are read live, lookups are
 * cached for 180 s under normalized hashed keys (cached results keep the phone with no extra
 * backend call), and transport failures map to honest statuses.
 */
class PlaceDetailsResolverTest {

    private val settings = mockk<com.bydmate.app.data.repository.SettingsRepository>()
    private val google = mockk<GooglePlaceDetailsClient>()
    private val overpass = mockk<OverpassPlaceDetailsClient>()
    private val brave = mockk<com.bydmate.app.agent.poi.BravePlacePoiClient>()
    private val cache = PlaceDetailsCache()
    private lateinit var resolver: PlaceDetailsResolver

    private val fix = RouteAnchor(55.75, 37.61)

    @Before
    fun setup() {
        cache.clear()
        // U1: lookup runs the legacy-toggle migration before reading poi_source.
        coEvery { settings.migrateLegacyPlaceDetailsToggle() } returns Unit
        resolver = PlaceDetailsResolver(settings, google, overpass, brave, cache)
    }

    @Test
    fun `lookup migrates the legacy toggle exactly once per lookup`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Found)
        coVerify(exactly = 1) { settings.migrateLegacyPlaceDetailsToggle() }
    }

    @Test
    fun `auto with a maps key uses google and never touches brave or osm`() = runTest {
        source("auto", mapsKey = "k")
        coEvery { google.search(any(), any(), any(), any(), any()) } returns success("google")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Found)
        assertEquals("google", (result as PlaceLookupResult.Found).source)
        coVerify(exactly = 0) { overpass.search(any(), any(), any()) }
        coVerify(exactly = 0) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `auto falls back to osm when google fails`() = runTest {
        source("auto", mapsKey = "k")
        coEvery { google.search(any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("quota"))
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Found)
        assertEquals("osm", (result as PlaceLookupResult.Found).source)
        coVerify(exactly = 0) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `auto without a maps key goes straight to osm`() = runTest {
        source("auto", mapsKey = "")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertEquals("osm", (result as PlaceLookupResult.Found).source)
        coVerify(exactly = 0) { google.search(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `blank and unknown sources behave as auto`() = runTest {
        source("", mapsKey = "")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")

        assertEquals("osm", (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).source)

        source("yandex", mapsKey = "")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")

        assertEquals("osm", (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).source)
        coVerify(exactly = 0) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `explicit google without a key fails without calling google`() = runTest {
        source("google", mapsKey = "  ")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Failed)
        assertEquals("key_missing", (result as PlaceLookupResult.Failed).status)
        assertEquals("Google Maps Platform key required in settings", result.hint)
        coVerify(exactly = 0) { google.search(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `explicit google failure is reported, never silently switched`() = runTest {
        source("google", mapsKey = "k")
        coEvery { google.search(any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("quota"))

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Failed)
        assertEquals("failed", (result as PlaceLookupResult.Failed).status)
        coVerify(exactly = 0) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `explicit brave without a key fails without calling brave`() = runTest {
        source("brave", braveKey = "")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertTrue(result is PlaceLookupResult.Failed)
        assertEquals("key_missing", (result as PlaceLookupResult.Failed).status)
        assertEquals("Brave Search key required in settings", result.hint)
        coVerify(exactly = 0) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `explicit brave alias without a key fails too`() = runTest {
        source("brave_place_search", braveKey = "")

        val result = resolver.lookup("Аптека", null, fix, "ru")

        assertEquals("key_missing", (result as PlaceLookupResult.Failed).status)
    }

    @Test
    fun `explicit brave joins city and omits ui_lang`() = runTest {
        source("brave", braveKey = "b")
        val query = slot<com.bydmate.app.agent.poi.BravePlaceQuery>()
        coEvery { brave.placeSearch(any(), capture(query)) } returns
            Result.success(listOf(bravePlace()))

        val result = resolver.lookup("Аптека", "Москва", fix, "ru")

        assertTrue(result is PlaceLookupResult.Found)
        assertEquals("brave", (result as PlaceLookupResult.Found).source)
        assertEquals("Аптека, Москва", query.captured.query)
        assertEquals(null, query.captured.uiLang)
        assertEquals("ru", query.captured.searchLang)
        assertEquals("ALL", query.captured.country)
        assertTrue("named search keeps bucket fallback", query.captured.includeBuckets)
    }

    @Test
    fun `explicit brave passes todayHours through to the place`() = runTest {
        source("brave", braveKey = "b")
        coEvery { brave.placeSearch(any(), any()) } returns
            Result.success(listOf(bravePlace { todayHours = "09:00–18:00" }))

        val places = (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).places

        assertEquals("09:00–18:00", places.single().hoursToday)
        assertTrue(places.single().id.startsWith("brave:"))
    }

    @Test
    fun `explicit brave phone is trimmed and carried into the place details`() = runTest {
        source("brave", braveKey = "b")
        coEvery { brave.placeSearch(any(), any()) } returns
            Result.success(listOf(bravePlace { phone = "  +375 17 000-00-00  " }))

        val places = (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).places

        assertEquals("+375 17 000-00-00", places.single().phone)
    }

    @Test
    fun `explicit brave blank or absent phone yields null phone`() = runTest {
        source("brave", braveKey = "b")
        coEvery { brave.placeSearch(any(), any()) } returnsMany listOf(
            Result.success(listOf(bravePlace { phone = "   " })),
            Result.success(listOf(bravePlace { phone = null })),
        )

        val blankPhone = (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).places
        val absentPhone = (resolver.lookup("Больница", null, fix, "ru") as PlaceLookupResult.Found).places

        assertNull(blankPhone.single().phone)
        assertNull(absentPhone.single().phone)
        // Both queries must reach the backend: a query-insensitive cache hit would still
        // satisfy the null assertions above, so pin the fetch count.
        coVerify(exactly = 2) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `brave phone survives the cache without a second backend call`() = runTest {
        source("brave", braveKey = "b")
        coEvery { brave.placeSearch(any(), any()) } returns
            Result.success(listOf(bravePlace { phone = "+375 17 000-00-00" }))
        resolver.nowMs = { 0L }

        val first = (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).places
        resolver.nowMs = { 179_999L }
        val second = (resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found).places

        assertEquals("+375 17 000-00-00", first.single().phone)
        assertEquals("+375 17 000-00-00", second.single().phone)
        coVerify(exactly = 1) { brave.placeSearch(any(), any()) }
    }

    @Test
    fun `bravePhone returns the trimmed backend phone by provider id`() = runTest {
        source("brave", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:abc") } returns bravePlace { id = "abc"; phone = "  06 12345678  " }

        // A Dutch national number survives trimmed only: no country code is added or replaced.
        assertEquals("06 12345678", resolver.bravePhone("brave:abc"))
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
    }

    @Test
    fun `bravePhone without a brave key returns null without calling brave`() = runTest {
        source("brave", braveKey = "   ")

        assertNull(resolver.bravePhone("brave:abc"))
        coVerify(exactly = 0) { brave.placeById(any(), any()) }
    }

    @Test
    fun `bravePhone propagates a missing entry and a blank phone as null`() = runTest {
        source("brave", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:none") } returns null
        coEvery { brave.placeById("b-key", "brave:blank") } returns bravePlace { id = "blank"; phone = "   " }

        assertNull(resolver.bravePhone("brave:none"))
        assertNull(resolver.bravePhone("brave:blank"))
    }

    // --- braveRefDetails (direct by-id read, unit P) ---

    @Test
    fun `braveRefDetails returns null without network for non brave empty and synthetic ids`() = runTest {
        // No source or key stubs: the id gate must reject before any settings or client access,
        // so an unstubbed settings read would fail this test instead of answering.
        val ids = listOf("google:abc", "", "brave:", "brave:   ", "brave:abc|def")

        ids.forEach { id -> assertNull("id <$id>", resolver.braveRefDetails(id)) }

        coVerify(exactly = 0) { brave.placeById(any(), any()) }
        coVerify(exactly = 0) { settings.migrateLegacyPlaceDetailsToggle() }
    }

    @Test
    fun `braveRefDetails returns null without network when brave is not the selected source`() = runTest {
        listOf("auto", "osm", "google").forEach { selected ->
            source(selected, braveKey = "b-key")

            assertNull(selected, resolver.braveRefDetails("brave:abc"))
        }

        coVerify(exactly = 0) { brave.placeById(any(), any()) }
    }

    @Test
    fun `braveRefDetails without a brave key returns null without calling brave`() = runTest {
        listOf("", "   ").forEach { key ->
            source("brave", braveKey = key)

            assertNull(resolver.braveRefDetails("brave:abc"))
        }

        coVerify(exactly = 0) { brave.placeById(any(), any()) }
    }

    @Test
    fun `braveRefDetails accepts the brave_place_search alias source`() = runTest {
        source("brave_place_search", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:abc") } returns bravePlace { id = "abc" }

        val details = resolver.braveRefDetails("brave:abc")

        assertEquals("brave:abc", details?.id)
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
        // Eligible ids run the legacy-toggle migration before reading poi_source, like lookup.
        coVerify(exactly = 1) { settings.migrateLegacyPlaceDetailsToggle() }
    }

    @Test
    fun `braveRefDetails trims the provider id and the brave key before calling the client`() = runTest {
        source("brave", braveKey = "  b-key  ")
        // The stub only matches the trimmed key and normalized id, so any untrimmed
        // passthrough to the client fails here instead of silently reaching the network.
        coEvery { brave.placeById("b-key", "brave:abc") } returns bravePlace { id = "abc" }

        val details = resolver.braveRefDetails("  brave:  abc  ")

        assertEquals("brave:abc", details?.id)
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
    }

    @Test
    fun `braveRefDetails maps id name address phone coordinates and hours`() = runTest {
        source("brave", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:abc") } returns bravePlace {
            id = "abc"
            name = "  Cafe  "
            lat = 52.0
            lon = 5.01
            address = "  Street 1  "
            todayHours = " 08:00-23:00 "
            phone = "  06 12345678  "
        }

        val details = resolver.braveRefDetails("brave:abc")

        // The returned place id matches the requested id, so its details are accepted as-is;
        // fields are trimmed like a search match, and a Dutch national number is never rewritten.
        assertEquals("brave:abc", details?.id)
        assertEquals("Cafe", details?.name)
        assertEquals("Street 1", details?.address)
        assertEquals("06 12345678", details?.phone)
        assertEquals(52.0, details?.lat ?: -1.0, 1e-9)
        assertEquals(5.01, details?.lon ?: -1.0, 1e-9)
        assertEquals("08:00-23:00", details?.hoursToday)
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
    }

    @Test
    fun `braveRefDetails returns null when the brave client has no entry for the id`() = runTest {
        source("brave", braveKey = "b-key")
        // The client reports a request failure or timeout as a null entry; the resolver
        // must surface exactly that null instead of inventing details.
        coEvery { brave.placeById("b-key", "brave:gone") } returns null

        assertNull(resolver.braveRefDetails("brave:gone"))
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:gone") }
    }

    // BUG-038 item 6: the resolver must not rewrite an unverified id onto returned details.
    @Test
    fun `braveRefDetails returns null when the returned place id does not match the requested id`() = runTest {
        source("brave", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:abc") } returns bravePlace { id = "ephemeral-1" }
        coEvery { brave.placeById("b-key", "brave:other") } returns bravePlace { id = "52.0|5.0|Cafe" }

        assertNull(resolver.braveRefDetails("brave:abc"))
        assertNull(resolver.braveRefDetails("brave:other"))
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:other") }
    }

    @Test
    fun `braveRefDetails returns null for a place without usable coordinates`() = runTest {
        source("brave", braveKey = "b-key")
        // Each fixture id matches its requested id, so the nulls below come from the
        // unusable coordinates, not from the id-equality gate.
        coEvery { brave.placeById("b-key", "brave:no-fix") } returns bravePlace { id = "no-fix"; lat = null }
        coEvery { brave.placeById("b-key", "brave:nan") } returns bravePlace { id = "nan"; lat = Double.NaN }
        coEvery { brave.placeById("b-key", "brave:no-lon") } returns bravePlace { id = "no-lon"; lon = null }
        coEvery { brave.placeById("b-key", "brave:inf-lon") } returns bravePlace { id = "inf-lon"; lon = Double.POSITIVE_INFINITY }

        assertNull(resolver.braveRefDetails("brave:no-fix"))
        assertNull(resolver.braveRefDetails("brave:nan"))
        assertNull(resolver.braveRefDetails("brave:no-lon"))
        assertNull(resolver.braveRefDetails("brave:inf-lon"))
    }

    @Test
    fun `braveRefDetails propagates cancellation from the brave client`() = runTest {
        source("brave", braveKey = "b-key")
        coEvery { brave.placeById("b-key", "brave:abc") } coAnswers {
            delay(Long.MAX_VALUE)
            bravePlace { id = "abc" }
        }

        val job = launch { resolver.braveRefDetails("brave:abc") }
        testScheduler.runCurrent() // let the client call actually suspend before cancelling
        job.cancel()
        job.join()

        assertTrue("cancellation at the suspension point must escape, not degrade to null", job.isCancelled)
        coVerify(exactly = 1) { brave.placeById("b-key", "brave:abc") }
    }

    @Test
    fun `unsupported search language omits search_lang`() = runTest {
        source("brave", braveKey = "b")
        val query = slot<com.bydmate.app.agent.poi.BravePlaceQuery>()
        coEvery { brave.placeSearch(any(), capture(query)) } returns Result.success(emptyList())

        resolver.lookup("Pharmacy", null, fix, "xx")

        assertEquals(null, query.captured.searchLang)
    }

    // Regression: the resolver normalizes the voice language through the shared allowlist
    // helper before building the Brave query — messy case/whitespace must arrive as "ru".
    @Test
    fun `messy supported search language is normalized into the brave query`() = runTest {
        source("brave", braveKey = "b")
        val query = slot<com.bydmate.app.agent.poi.BravePlaceQuery>()
        coEvery { brave.placeSearch(any(), capture(query)) } returns Result.success(emptyList())

        resolver.lookup("Аптека", null, fix, " RU ")

        assertEquals("ru", query.captured.searchLang)
    }

    @Test
    fun `brave places without usable coordinates or names are dropped`() = runTest {
        source("brave", braveKey = "b")
        coEvery { brave.placeSearch(any(), any()) } returns Result.success(
            listOf(
                bravePlace { lat = null },
                bravePlace { name = "   " },
                bravePlace { lat = Double.NaN },
            ),
        )

        val result = resolver.lookup("Аптека", null, fix, "ru") as PlaceLookupResult.Found

        assertTrue(result.places.isEmpty())
    }

    @Test
    fun `explicit osm without a fix reports no_fix`() = runTest {
        source("osm")

        val result = resolver.lookup("Аптека", null, null, "ru")

        assertTrue(result is PlaceLookupResult.Failed)
        assertEquals("no_fix", (result as PlaceLookupResult.Failed).status)
        assertTrue(result.hint.contains("GPS"))
        coVerify(exactly = 0) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `keys are read live on every call`() = runTest {
        source("google", mapsKey = "k")
        coEvery { google.search(any(), any(), any(), any(), any()) } returns success("google")
        assertTrue(resolver.lookup("Аптека", null, fix, "ru") is PlaceLookupResult.Found)

        source("google", mapsKey = "")

        val result = resolver.lookup("Больница", null, fix, "ru")

        assertEquals("key_missing", (result as PlaceLookupResult.Failed).status)
        coVerify(exactly = 1) { google.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `interrupted IO and place timeouts map to timeout`() = runTest {
        source("google", mapsKey = "k")
        coEvery { google.search(any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(InterruptedIOException("socket")),
            Result.failure(PlaceTimeoutException()),
            Result.failure(java.io.IOException("reset")),
        )

        assertEquals("timeout", (resolver.lookup("Раз", null, fix, "ru") as PlaceLookupResult.Failed).status)
        assertEquals("timeout", (resolver.lookup("Два", null, fix, "ru") as PlaceLookupResult.Failed).status)
        assertEquals("failed", (resolver.lookup("Три", null, fix, "ru") as PlaceLookupResult.Failed).status)
    }

    @Test
    fun `repeat lookup within 180 s is served from cache`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")
        resolver.nowMs = { 0L }

        resolver.lookup("Аптека", null, fix, "ru")
        resolver.nowMs = { 179_999L }
        resolver.lookup("Аптека", null, fix, "ru")

        coVerify(exactly = 1) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `lookup older than 180 s refetches`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")
        resolver.nowMs = { 0L }

        resolver.lookup("Аптека", null, fix, "ru")
        resolver.nowMs = { 180_001L }
        resolver.lookup("Аптека", null, fix, "ru")

        coVerify(exactly = 2) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `cache key ignores case, padding and city padding`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")
        resolver.nowMs = { 0L }

        resolver.lookup("Аптека", " Москва ", fix, "ru")
        resolver.lookup(" аптека ", "москва", fix, "ru")

        coVerify(exactly = 1) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `different city and language are separate cache entries`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")
        resolver.nowMs = { 0L }

        resolver.lookup("Аптека", "Москва", fix, "ru")
        resolver.lookup("Аптека", "Питер", fix, "ru")
        resolver.lookup("Аптека", "Москва", fix, "en")

        coVerify(exactly = 3) { overpass.search(any(), any(), any()) }
    }

    @Test
    fun `results sort nearest first and cap at five`() = runTest {
        source("osm")
        val places = (0..6).map {
            PlaceDetails("P$it", null, 55.0 + it * 0.01, 37.0, null, id = "osm:node/$it")
        }
        coEvery { overpass.search(any(), any(), any()) } returns Result.success(places.shuffled())
        resolver.nowMs = { 0L }

        val found = resolver.lookup("Еда", null, fix, "ru") as PlaceLookupResult.Found

        assertEquals(5, found.places.size)
        val distances = found.places.map {
            com.bydmate.app.data.automation.PlaceGeometry.distanceMeters(fix.lat, fix.lon, it.lat, it.lon)
        }
        assertEquals(distances.sorted(), distances)
    }

    @Test
    fun `lookup cache keys are hashed, never raw query text`() = runTest {
        source("osm")
        coEvery { overpass.search(any(), any(), any()) } returns success("osm")
        resolver.nowMs = { 0L }

        resolver.lookup("Аптека", null, fix, "ru")

        // A raw-text key would serve these; a hashed key does not.
        assertNull(cache.getLookup("Аптека", 0L))
        assertNull(cache.getLookup("l:osm:Аптека", 0L))
    }

    @Test
    fun `sha256Hex is a stable truncated hex digest`() {
        val digest = sha256Hex("Аптека|55.75,37.61")

        assertEquals(24, digest.length)
        assertTrue(digest.matches(Regex("[0-9a-f]+")))
        assertEquals(digest, sha256Hex("Аптека|55.75,37.61"))
        assertTrue(digest != sha256Hex("аптека|55.75,37.61"))
    }

    private fun source(value: String, mapsKey: String = "maps-key", braveKey: String = "brave-key") {
        coEvery { settings.getString(com.bydmate.app.data.repository.SettingsRepository.KEY_POI_SOURCE, "") } returns value
        coEvery { settings.getString(com.bydmate.app.data.repository.SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "") } returns mapsKey
        coEvery { settings.getString(com.bydmate.app.data.repository.SettingsRepository.KEY_BRAVE_API_KEY, "") } returns braveKey
    }

    private fun success(source: String): Result<List<PlaceDetails>> = Result.success(
        listOf(PlaceDetails("Место $source", "Улица 1", 55.751, 37.618, "09:00–18:00", id = "$source:1")),
    )

    /** Mutable spec for [bravePlace]; body vars keep it clear of LongParameterList. */
    private class BravePlaceFixture {
        var id: String = "ephemeral-1"
        var name: String = "Аптека 36.6"
        var lat: Double? = 55.751
        var lon: Double? = 37.618
        var address: String? = "Ленина 1"
        var todayHours: String? = null
        var phone: String? = null
    }

    private fun bravePlace(
        block: BravePlaceFixture.() -> Unit = {},
    ): com.bydmate.app.agent.poi.BravePlace {
        val fixture = BravePlaceFixture().apply(block)
        return com.bydmate.app.agent.poi.BravePlace(
            id = fixture.id,
            name = fixture.name,
            address = fixture.address,
            latitude = fixture.lat,
            longitude = fixture.lon,
            phone = fixture.phone,
            todayHours = fixture.todayHours,
            rating = null,
            categories = emptyList(),
            url = null,
        )
    }
}
