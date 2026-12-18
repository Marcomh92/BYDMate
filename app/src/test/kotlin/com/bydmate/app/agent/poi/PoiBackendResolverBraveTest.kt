package com.bydmate.app.agent.poi

import com.bydmate.app.data.charging.MapBadAnswer
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Explicit `brave` source contract of [PoiBackendResolver]: English key-missing hint, alias
 * handling, no-fallback promise, source honesty, and auto staying Google-key-else-OSM.
 * The geometric/Google branches live in [PoiBackendResolverTest]; this file only adds Brave.
 */
class PoiBackendResolverBraveTest {

    private val settings = mockk<SettingsRepository>()
    private val overpass = mockk<OverpassPoiClient>()
    private val places = mockk<GooglePlacesPoiClient>()
    private val routes = mockk<GoogleRoutesDetourClient>()
    private val brave = mockk<BravePlacePoiClient>()
    private val resolver = PoiBackendResolver(settings, overpass, places, routes).also {
        it.injectBravePlaces(brave)
    }

    private val a = RouteAnchor(55.0, 37.0)
    private val b = RouteAnchor(55.1, 37.1)
    private val mid = PoiCandidate("brave:x", "Кафе", PoiKind.FOOD, 55.05, 37.05, "ул. Ленина 1", "09:00–21:00")

    private fun source(value: String, braveKey: String = "", mapsKey: String = "") {
        coEvery { settings.migrateLegacyPlaceDetailsToggle() } returns Unit
        coEvery { settings.getString(SettingsRepository.KEY_POI_SOURCE, "") } returns value
        coEvery { settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } returns braveKey
        coEvery { settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "") } returns mapsKey
    }

    private fun request() = PoiSearchRequest(PoiKind.FOOD, listOf(a, b))

    @Test fun `explicit brave without a key fails with the English key hint`() = runTest {
        source("brave")
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Brave Search key required in settings", (result as PoiSearchResult.Failed).reason)
        coVerify(exactly = 0) { overpass.search(any()) }
        coVerify(exactly = 0) { places.search(any(), any(), any()) }
    }

    @Test fun `alias brave_place_search behaves exactly like brave`() = runTest {
        source("brave_place_search")
        val missing = resolver.search(request(), "ru")
        assertTrue(missing is PoiSearchResult.Failed)
        assertEquals("Brave Search key required in settings", (missing as PoiSearchResult.Failed).reason)

        source("brave_place_search", braveKey = "key")
        coEvery { brave.search(any(), any(), any()) } returns Result.success(listOf(mid))
        val found = resolver.search(request(), "ru")
        assertTrue(found is PoiSearchResult.Found)
        assertEquals("brave", (found as PoiSearchResult.Found).source)
    }

    @Test fun `explicit brave is case-insensitive and trims whitespace`() = runTest {
        source("  BRAVE  ")
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Brave Search key required in settings", (result as PoiSearchResult.Failed).reason)
    }

    @Test fun `explicit brave success is an honest estimate source`() = runTest {
        source("brave", braveKey = "key")
        coEvery { brave.search(any(), any(), any()) } returns Result.success(listOf(mid))
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Found)
        val found = result as PoiSearchResult.Found
        assertEquals(DetourBasis.ESTIMATE, found.basis)
        assertEquals("brave", found.source)
        assertEquals(listOf("Кафе"), found.ranked.map { it.candidate.name })
        coVerify(exactly = 0) { overpass.search(any()) }
        coVerify(exactly = 0) { places.search(any(), any(), any()) }
        coVerify(exactly = 0) { routes.measure(any(), any(), any(), any()) }
    }

    @Test fun `explicit brave without an injected client fails with the brave hint`() = runTest {
        val uninjected = PoiBackendResolver(settings, overpass, places, routes)
        source("brave", braveKey = "key")
        val result = uninjected.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Brave search failed", (result as PoiSearchResult.Failed).reason)
    }

    // The resolver contract is hint + controlled safe reason code (shared with Google/OSM,
    // which also route their failures through reasonOf): arbitrary Throwable text never
    // reaches the model, but MapBadAnswer codes like HTTP 500 / bad JSON are stable and safe.
    @Test fun `brave client failure carries the hint plus a controlled safe reason code`() = runTest {
        source("brave", braveKey = "key")
        coEvery { brave.search(any(), any(), any()) } returns Result.failure(MapBadAnswer("HTTP 500"))
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Brave search failed: HTTP 500", (result as PoiSearchResult.Failed).reason)
    }

    @Test fun `brave empty answer is no candidates not a failure`() = runTest {
        source("brave", braveKey = "key")
        coEvery { brave.search(any(), any(), any()) } returns Result.success(emptyList())
        assertTrue(resolver.search(request(), "ru") is PoiSearchResult.NoCandidates)
    }

    @Test fun `auto never touches brave even with a brave key set`() = runTest {
        source("", braveKey = "key", mapsKey = "")
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Found)
        assertEquals("osm", (result as PoiSearchResult.Found).source)
        coVerify(exactly = 0) { brave.search(any(), any(), any()) }
    }

    @Test fun `auto with a maps key stays google and skips brave`() = runTest {
        source("auto", braveKey = "key", mapsKey = "maps-key")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        coEvery { routes.measure(any(), any(), isNull(), any()) } returns
            Result.success(MeasuredLeg(100, 5_000, null))
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(MeasuredLeg(150, 6_000, null))
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Found)
        assertEquals("google", (result as PoiSearchResult.Found).source)
        coVerify(exactly = 0) { brave.search(any(), any(), any()) }
    }

    @Test fun `auto falls back to osm with an honest source when google fails`() = runTest {
        source("auto", braveKey = "key", mapsKey = "maps-key")
        coEvery { places.search(any(), any(), any()) } returns
            Result.failure(MapBadAnswer("HTTP 500"))
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))
        val result = resolver.search(request(), "ru")
        assertTrue(result is PoiSearchResult.Found)
        assertEquals("osm", (result as PoiSearchResult.Found).source)
        coVerify(exactly = 0) { brave.search(any(), any(), any()) }
    }

    @Test fun `brave receives the request and the app language`() = runTest {
        source("brave", braveKey = "key")
        val seen = mutableListOf<Triple<PoiSearchRequest, String, String>>()
        coEvery { brave.search(any(), any(), any()) } coAnswers {
            seen += Triple(firstArg(), secondArg(), thirdArg())
            Result.success(listOf(mid))
        }
        resolver.search(request(), "be")
        assertEquals(1, seen.size)
        assertEquals(PoiKind.FOOD, seen.single().first.kind)
        assertEquals("key", seen.single().second)
        assertEquals("be", seen.single().third)
    }
}
