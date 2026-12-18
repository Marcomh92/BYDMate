package com.bydmate.app.agent.poi

import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Honesty contract of [PoiBackendResolver]: every verification outcome has its own answer, `auto`
 * falls back to OSM on a failure but never on a definitive "no driving route", and an explicit
 * `google` choice returns the failure instead of falling back.
 */
class PoiBackendResolverTest {

    private val settings = mockk<SettingsRepository>()
    private val overpass = mockk<OverpassPoiClient>()
    private val places = mockk<GooglePlacesPoiClient>()
    private val routes = mockk<GoogleRoutesDetourClient>()
    private val resolver = PoiBackendResolver(settings, overpass, places, routes)

    private val a = RouteAnchor(55.0, 37.0)
    private val b = RouteAnchor(55.1, 37.1)
    private val mid = PoiCandidate("osm:node/1", "Лукойл", PoiKind.FUEL, 55.05, 37.05, "Ленина 1")

    @Test
    fun `search migrates the legacy toggle exactly once per search`() = runTest {
        source("osm")
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        coVerify(exactly = 1) { settings.migrateLegacyPlaceDetailsToggle() }
    }

    @Test
    fun `measured but over budget is no candidates`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = success(100, 5_000), via = success(200, 9_001))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.NoCandidates)
    }

    @Test
    fun `direct leg failure is routes failed`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = Result.failure(IOException("boom")), via = success(200, 6_000))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Routes API did not confirm any option", (result as PoiSearchResult.Failed).reason)
    }

    @Test
    fun `via leg failure is routes failed`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = success(100, 5_000), via = Result.failure(IOException("boom")))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Routes API did not confirm any option", (result as PoiSearchResult.Failed).reason)
    }

    @Test
    fun `no driving connection on the direct leg is unreachable`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = noRoute(), via = success(200, 6_000))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Unreachable)
    }

    @Test
    fun `no driving connection on the via leg is unreachable`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = success(100, 5_000), via = noRoute())

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Unreachable)
    }

    @Test
    fun `cheaper via leg clamps to zero`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = success(100, 5_000), via = success(90, 4_000))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        val ranked = (result as PoiSearchResult.Found).ranked.single()
        assertEquals(0, ranked.detourMeters)
        assertEquals(0, ranked.detourSeconds)
    }

    @Test
    fun `deadline is a timeout failure`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        coEvery { routes.measure(any(), any(), any(), any()) } coAnswers {
            delay(30_000)
            success(200, 6_000)
        }

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Failed)
        assertEquals("Routes API did not answer in time — repeat the request", (result as PoiSearchResult.Failed).reason)
    }

    @Test
    fun `traffic-aware ranking is sorted by seconds`() = runTest {
        val off = PoiCandidate("osm:node/2", "Садко", PoiKind.FUEL, 55.06, 37.05)
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid, off))
        coEvery { routes.measure(any(), any(), any(), any()) } answers {
            when (invocation.args[2] as RouteAnchor?) {
                null -> success(100, 5_000)
                RouteAnchor(mid.lat, mid.lon) -> success(200, 8_000)
                else -> success(150, 6_000)
            }
        }

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        val found = result as PoiSearchResult.Found
        assertEquals(DetourBasis.TRAFFIC_AWARE, found.basis)
        assertEquals(listOf("Садко", "Лукойл"), found.ranked.map { it.candidate.name })
        assertEquals(listOf(50, 100), found.ranked.map { it.detourSeconds })
        assertEquals(listOf(1_000, 3_000), found.ranked.map { it.detourMeters })
    }

    @Test
    fun `ranking respects the request limit`() = runTest {
        val off = PoiCandidate("osm:node/2", "Садко", PoiKind.FUEL, 55.06, 37.05)
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid, off))
        coEvery { routes.measure(any(), any(), any(), any()) } answers {
            if (invocation.args[2] == null) success(100, 5_000) else success(150, 6_000)
        }

        val result = resolver.search(request(limit = 1), "ru")

        assertTrue(result is PoiSearchResult.Found)
        assertEquals(1, (result as PoiSearchResult.Found).ranked.size)
    }

    @Test
    fun `verification stays within the request budget`() = runTest {
        val candidates = (0..4).map { index ->
            PoiCandidate("osm:node/$index", "Place $index", PoiKind.FUEL, 55.0 + index * 0.001, 37.0)
        }
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.success(candidates)
        val legsSeen = mutableListOf<RouteAnchor?>()
        coEvery { routes.measure(any(), any(), any(), any()) } answers {
            val via = invocation.args[2] as RouteAnchor?
            legsSeen += via
            if (via == null) success(100, 5_000) else success(150, 6_000)
        }

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        assertEquals(1, legsSeen.count { it == null })
        assertEquals(4, legsSeen.count { it != null })
    }

    @Test
    fun `auto falls back to osm on failure`() = runTest {
        source("auto")
        coEvery { places.search(any(), any(), any()) } returns Result.failure(IOException("quota"))
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        val found = result as PoiSearchResult.Found
        assertEquals(DetourBasis.ESTIMATE, found.basis)
        assertEquals(listOf("Лукойл"), found.ranked.map { it.candidate.name })
    }

    @Test
    fun `auto does not fall back on unreachable`() = runTest {
        source("auto")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))
        legs(direct = noRoute(), via = noRoute())

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Unreachable)
        coVerify(exactly = 0) { overpass.search(any()) }
    }

    @Test
    fun `explicit google returns the failure without falling back`() = runTest {
        source("google")
        coEvery { places.search(any(), any(), any()) } returns Result.failure(IOException("quota"))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Failed)
        coVerify(exactly = 0) { overpass.search(any()) }
    }

    @Test
    fun `explicit google with a blank key fails without calling places`() = runTest {
        source("google", key = "")
        coEvery { places.search(any(), any(), any()) } returns Result.success(listOf(mid))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Failed)
        assertTrue((result as PoiSearchResult.Failed).reason.contains("key"))
        coVerify(exactly = 0) { places.search(any(), any(), any()) }
    }

    @Test
    fun `osm source never touches google`() = runTest {
        source("osm")
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))

        val result = resolver.search(request(), "ru")

        assertTrue(result is PoiSearchResult.Found)
        assertEquals(DetourBasis.ESTIMATE, (result as PoiSearchResult.Found).basis)
        coVerify(exactly = 0) { places.search(any(), any(), any()) }
        coVerify(exactly = 0) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `empty osm answer is no candidates`() = runTest {
        source("osm")
        coEvery { overpass.search(any()) } returns Result.success(emptyList())

        assertTrue(resolver.search(request(), "ru") is PoiSearchResult.NoCandidates)
    }

    @Test
    fun `blank and unknown sources behave as auto`() = runTest {
        source("")
        coEvery { places.search(any(), any(), any()) } returns Result.failure(IOException("quota"))
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))

        assertTrue(resolver.search(request(), "ru") is PoiSearchResult.Found)

        source("yandex")
        coEvery { overpass.search(any()) } returns Result.success(listOf(mid))

        assertTrue(resolver.search(request(), "ru") is PoiSearchResult.Found)
    }

    @Test
    fun `fewer than two anchors is no route without touching any backend`() = runTest {
        source("auto", key = "key")

        val result = resolver.search(request(listOf(a)), "ru")

        assertTrue(result is PoiSearchResult.NoRoute)
        coVerify(exactly = 0) { settings.getString(any(), any()) }
        coVerify(exactly = 0) { overpass.search(any()) }
        coVerify(exactly = 0) { places.search(any(), any(), any()) }
        coVerify(exactly = 0) { routes.measure(any(), any(), any(), any()) }
    }

    private fun request(
        anchors: List<RouteAnchor> = listOf(a, b),
        limit: Int = PoiSearchRequest.DEFAULT_LIMIT,
    ) = PoiSearchRequest(PoiKind.FUEL, anchors, limit = limit)

    private fun source(value: String, key: String = "key") {
        // U1: search runs the legacy-toggle migration before reading poi_source (real
        // SettingsRepository would no-op on a blank legacy key; the mock only stamps it).
        coEvery { settings.migrateLegacyPlaceDetailsToggle() } returns Unit
        coEvery { settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "") } returns key
        coEvery { settings.getString(SettingsRepository.KEY_POI_SOURCE, "") } returns value
    }

    private fun legs(direct: Result<MeasuredLeg?>, via: Result<MeasuredLeg?>) {
        coEvery { routes.measure(any(), any(), any(), any()) } answers {
            if (invocation.args[2] == null) direct else via
        }
    }

    private fun success(seconds: Int, meters: Int): Result<MeasuredLeg?> =
        Result.success(MeasuredLeg(seconds, meters, null))

    private fun noRoute(): Result<MeasuredLeg?> = Result.success<MeasuredLeg?>(null)
}
