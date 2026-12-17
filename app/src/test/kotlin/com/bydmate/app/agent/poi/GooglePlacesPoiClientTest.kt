package com.bydmate.app.agent.poi

import com.bydmate.app.data.charging.MapBadAnswer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Transport contract of [GooglePlacesPoiClient]: the request carries the corridor rectangle and
 * the narrow field mask, a blank key is rejected before any call, and the parse drops whatever
 * the driver could not use.
 */
class GooglePlacesPoiClientTest {

    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private lateinit var client: GooglePlacesPoiClient

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        client = GooglePlacesPoiClient(http, PoiSearchCache())
        client.endpoint = server.url("/places").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `blank key fails before any call`() = runTest {
        val result = client.search(request(), "   ", "ru")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Maps Platform key required in settings"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `request carries the corridor rectangle and the key headers`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        assertTrue(client.search(request(), "test-key", "ru").isSuccess)

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(recorded)
        val body = JSONObject(recorded!!.body.readUtf8())
        assertEquals("gas station", body.getString("textQuery"))
        assertEquals("ru", body.getString("languageCode"))
        assertEquals(15, body.getInt("pageSize"))
        val box = CorridorBounds.of(request().anchors)!!
        val rectangle = body.getJSONObject("locationRestriction").getJSONObject("rectangle")
        assertEquals(box.south, rectangle.getJSONObject("low").getDouble("latitude"), 0.0)
        assertEquals(box.west, rectangle.getJSONObject("low").getDouble("longitude"), 0.0)
        assertEquals(box.north, rectangle.getJSONObject("high").getDouble("latitude"), 0.0)
        assertEquals(box.east, rectangle.getJSONObject("high").getDouble("longitude"), 0.0)
        assertEquals("test-key", recorded.getHeader("X-Goog-Api-Key"))
    }

    @Test
    fun `field mask stays narrow`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search(request(), "test-key", "ru")

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(recorded)
        assertEquals(
            "places.id,places.displayName,places.formattedAddress,places.location,places.businessStatus",
            recorded!!.getHeader("X-Goog-FieldMask"),
        )
    }

    @Test
    fun `text queries are categorical and carry the language code`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search(request(PoiKind.FUEL), "test-key", "en")
        client.search(request(PoiKind.CHARGING), "test-key", "en")

        val fuel = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        val charging = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("gas station", fuel.getString("textQuery"))
        assertEquals("en", fuel.getString("languageCode"))
        assertEquals("electric vehicle charging station", charging.getString("textQuery"))
    }

    @Test
    fun `page size scales with the limit inside the cap`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody("""{"places":[]}""")) }

        client.search(request(limit = 1), "test-key", "ru")
        client.search(request(limit = 5), "test-key", "ru")
        client.search(request(limit = 20), "test-key", "ru")

        assertEquals(5, JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).getInt("pageSize"))
        assertEquals(15, JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).getInt("pageSize"))
        assertEquals(20, JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).getInt("pageSize"))
    }

    @Test
    fun `closed and incomplete places are skipped`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"places":[
                    {"id":"a","displayName":{"text":"Закрыта"},"formattedAddress":"Ленина 1",
                     "location":{"latitude":55.05,"longitude":37.05},"businessStatus":"CLOSED_PERMANENTLY"},
                    {"id":"b","formattedAddress":"Ленина 2",
                     "location":{"latitude":55.06,"longitude":37.06},"businessStatus":"OPERATIONAL"},
                    {"id":"c","displayName":{"text":"Без координат"},"businessStatus":"OPERATIONAL"},
                    {"id":"d","displayName":{"text":"Лукойл"},"formattedAddress":"Ленина 3",
                     "location":{"latitude":55.07,"longitude":37.07},"businessStatus":"OPERATIONAL"}
                ]}""",
            ),
        )

        val candidates = client.search(request(), "test-key", "ru").getOrThrow()

        assertEquals(listOf("Лукойл"), candidates.map { it.name })
    }

    @Test
    fun `valid places parse fully`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"places":[
                    {"id":"abc","displayName":{"text":"Лукойл"},"formattedAddress":"Ленина 1",
                     "location":{"latitude":55.05,"longitude":37.05},"businessStatus":"OPERATIONAL"}
                ]}""",
            ),
        )

        val candidates = client.search(request(), "test-key", "ru").getOrThrow()

        assertEquals(1, candidates.size)
        assertEquals("google:abc", candidates[0].id)
        assertEquals("Лукойл", candidates[0].name)
        assertEquals("Ленина 1", candidates[0].address)
        assertEquals(PoiKind.FUEL, candidates[0].kind)
        assertEquals(55.05, candidates[0].lat, 0.0)
        assertEquals(37.05, candidates[0].lon, 0.0)
    }

    @Test
    fun `second identical search is served from the cache`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search(request(), "test-key", "ru")
        client.search(request(), "test-key", "ru")

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `different kinds and languages miss the cache`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody("""{"places":[]}""")) }

        client.search(request(PoiKind.FUEL), "test-key", "ru")
        client.search(request(PoiKind.COFFEE), "test-key", "ru")
        client.search(request(PoiKind.FUEL), "test-key", "en")

        assertEquals(3, server.requestCount)
    }

    @Test
    fun `html body is a failure not an escape`() = runTest {
        server.enqueue(MockResponse().setBody("<html>portal</html>"))

        val result = client.search(request(), "test-key", "ru")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is MapBadAnswer)
    }

    @Test
    fun `server error is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        assertTrue(client.search(request(), "test-key", "ru").isFailure)
    }

    @Test
    fun `cancellation aborts the search`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val deferred = async(Dispatchers.IO) { client.search(request(), "test-key", "ru") }

        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        deferred.cancelAndJoin()

        assertTrue(deferred.isCancelled)
        assertTrue(deferred.getCompletionExceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertDrained()
    }

    /** The in-flight call is torn down, not left to run out the 6 s call timeout. */
    private fun assertDrained() {
        val deadline = System.currentTimeMillis() + 2_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(0, http.dispatcher.runningCallsCount())
    }

    private fun request(kind: PoiKind = PoiKind.FUEL, limit: Int = PoiSearchRequest.DEFAULT_LIMIT) =
        PoiSearchRequest(
            kind,
            listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.2, 37.2)),
            limit = limit,
        )
}
