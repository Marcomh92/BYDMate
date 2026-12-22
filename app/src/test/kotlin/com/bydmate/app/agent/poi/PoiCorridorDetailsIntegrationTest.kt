package com.bydmate.app.agent.poi

import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.OverpassPlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetailsCache
import com.bydmate.app.agent.place.PlaceDetailsResolver
import com.bydmate.app.agent.place.PlaceLookupResult
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Item-5 POI path with the real [BravePlacePoiClient] wired into the real
 * [PlaceDetailsResolver] (the per-class suites mock one side or the other): a named
 * lookup's `brave:` id round-trips into `braveRefDetails`, where a `/pois` answer whose
 * returned id differs from the requested id resolves to null instead of being rewritten
 * onto the requested id, and a matching answer keeps its own id and phone. The same
 * empty-results body also proves the corridor/named split end to end: the corridor
 * search reads no buckets while the named lookup returns the bucket places.
 */
class PoiCorridorDetailsIntegrationTest {

    private lateinit var server: MockWebServer
    private lateinit var client: BravePlacePoiClient
    private lateinit var resolver: PlaceDetailsResolver

    private val anchorA = RouteAnchor(55.0, 37.0)
    private val anchorB = RouteAnchor(55.1, 37.1)
    private val fix = RouteAnchor(55.05, 37.05)

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        client = BravePlacePoiClient(OkHttpClient(), PoiSearchCache()).also {
            it.endpoint = server.url("/res/v1/local/place_search").toString()
            it.poisEndpoint = server.url("/res/v1/local/pois").toString()
            it.nowMs = { NOW_MS }
        }
        val settings = mockk<SettingsRepository>()
        coEvery { settings.migrateLegacyPlaceDetailsToggle() } returns Unit
        coEvery {
            settings.getString(SettingsRepository.KEY_POI_SOURCE, "")
        } returns PoiBackendResolver.SOURCE_BRAVE
        coEvery {
            settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "")
        } returns "key"
        coEvery {
            settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "")
        } returns ""
        resolver = PlaceDetailsResolver(
            settings,
            mockk<GooglePlaceDetailsClient>(),
            mockk<OverpassPlaceDetailsClient>(),
            client,
            PlaceDetailsCache(),
        )
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setBody(body))
    }

    // The named lookup mints `brave:abc`; braveRefDetails must accept only a /pois entry
    // whose own id is `abc` and must never rewrite a mismatched entry onto `brave:abc`.
    @Test fun `named lookup id round trips to braveRefDetails and a mismatched pois id stays null`() = runTest {
        enqueue(
            """{"results":[{"id":"abc","title":"Cafe","coordinates":[55.05,37.05],""" +
                """"contact":{"telephone":"+31 20 555 0100"}}]}""",
        )
        val found = resolver.lookup("Cafe", null, fix, "en") as PlaceLookupResult.Found
        val place = found.places.single()
        assertEquals("brave", found.source)
        assertEquals("brave:abc", place.id)
        assertEquals("+31 20 555 0100", place.phone)

        enqueue(
            """{"pois":[{"id":"xyz","title":"Other Cafe","coordinates":[55.05,37.05],""" +
                """"contact":{"telephone":"+31 20 555 0199"}}]}""",
        )
        assertNull(
            "a mismatched returned id is never rewritten onto the requested id",
            resolver.braveRefDetails(place.id),
        )

        enqueue(
            """{"pois":[{"id":"abc","title":"Cafe","coordinates":[55.05,37.05],""" +
                """"contact":{"telephone":"+31 20 555 0101"}}]}""",
        )
        val details = resolver.braveRefDetails(place.id)
        assertEquals("brave:abc", details?.id)
        assertEquals("+31 20 555 0101", details?.phone)
        assertEquals("one search plus two pois reads, no extra request", 3, server.requestCount)
    }

    // One empty-results body, two readers: the corridor search drops the address and
    // street buckets even though both places sit inside the corridor box, while the
    // named lookup over the same body returns both bucket places with brave: ids.
    @Test fun `corridor search excludes buckets that the named lookup returns for the same body`() = runTest {
        val body = """{"results":[],""" +
            """"addresses":[{"pois":[{"id":"a1","title":"Address Cafe",""" +
            """"coordinates":[55.05,37.05],"contact":{"telephone":"+31 20 555 0100"}}]}],""" +
            """"streets":[{"pois":[{"id":"s1","title":"Street Bakery","coordinates":[55.06,37.06]}]}]}"""

        enqueue(body)
        val corridor = client.search(
            PoiSearchRequest(PoiKind.FOOD, listOf(anchorA, anchorB), limit = 5),
            "key",
            "en",
        ).getOrThrow()
        assertTrue("corridor buckets stay unread: $corridor", corridor.isEmpty())

        enqueue(body)
        val found = resolver.lookup("Cafe", null, fix, "en") as PlaceLookupResult.Found
        assertEquals("brave", found.source)
        assertEquals(
            setOf("brave:a1", "brave:s1"),
            found.places.map { it.id }.toSet(),
        )
        assertEquals("+31 20 555 0100", found.places.single { it.id == "brave:a1" }.phone)
        assertEquals(2, server.requestCount)
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
