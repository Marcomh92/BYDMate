package com.bydmate.app.agent.poi

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Transport contract of [OverpassPoiClient]: an Overpass `remark` error fails the host over to
 * the next mirror, cancellation aborts the search, and logs carry presence and length — never
 * the raw payload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OverpassPoiClientTest {

    private lateinit var first: MockWebServer
    private lateinit var second: MockWebServer
    private val http = OkHttpClient()
    private lateinit var client: OverpassPoiClient

    @Before
    fun setup() {
        ShadowLog.clear()
        first = MockWebServer()
        first.start()
        second = MockWebServer()
        second.start()
        client = OverpassPoiClient(http, PoiSearchCache())
        client.endpoints = listOf(
            first.url("/interpreter").toString(),
            second.url("/interpreter").toString(),
        )
    }

    @After
    fun tearDown() {
        first.shutdown()
        second.shutdown()
    }

    @Test
    fun `remark error moves to the next host`() = runTest {
        first.enqueue(MockResponse().setBody("""{"remark":"runtime error: query timed out","elements":[]}"""))
        second.enqueue(MockResponse().setBody(elements(place("Лукойл"))))

        val result = client.search(request())

        assertTrue(result.isSuccess)
        assertEquals(listOf("Лукойл"), result.getOrThrow().map { it.name })
        assertEquals(1, first.requestCount)
        assertEquals(1, second.requestCount)
    }

    @Test
    fun `benign remark parses normally and logs presence plus length only`() = runTest {
        val remark = "Query completed in 0.42s"
        second.enqueue(MockResponse().setBody("""{"remark":"$remark","elements":[${place("Лукойл")},null]}"""))
        client.endpoints = listOf(second.url("/interpreter").toString())

        val result = client.search(request())

        assertTrue(result.isSuccess)
        assertEquals(listOf("Лукойл"), result.getOrThrow().map { it.name })
        val lines = ShadowLog.getLogsForTag("OverpassPoiClient").map { it.msg }
        assertTrue(lines.any { it.contains("remark present") && it.contains("len=${remark.length}") })
        assertTrue(lines.none { it.contains("Query completed") })
    }

    @Test
    fun `successful answers never log the payload`() = runTest {
        second.enqueue(MockResponse().setBody(elements(place("СекретнаяЗаправкаТест", street = "УлицаСекретнаяТест"))))
        client.endpoints = listOf(second.url("/interpreter").toString())

        assertTrue(client.search(request()).isSuccess)

        val lines = ShadowLog.getLogsForTag("OverpassPoiClient").map { it.msg }
        assertTrue(lines.none { it.contains("СекретнаяЗаправкаТест") || it.contains("УлицаСекретнаяТест") })
        assertTrue(lines.any { it.contains("ok") })
    }

    @Test
    fun `node and way elements parse with brand fallback and street address`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    """{"type":"node","id":1,"lat":55.05,"lon":37.05,"tags":{"brand":"Газпром","addr:street":"Ленина","addr:housenumber":"1"}}""",
                    """{"type":"way","id":7,"center":{"lat":55.06,"lon":37.06},"tags":{"name":"Садко","operator":"Садко-Ойл"}}""",
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val candidates = client.search(request()).getOrThrow()

        assertEquals(listOf("Газпром", "Садко"), candidates.map { it.name })
        assertEquals("Ленина, 1", candidates[0].address)
        assertEquals("osm:node/1", candidates[0].id)
        assertEquals("osm:way/7", candidates[1].id)
        assertEquals(55.06, candidates[1].lat, 0.0)
    }

    @Test
    fun `nameless or locationless elements are skipped`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    """{"type":"node","id":1,"lat":55.05,"lon":37.05,"tags":{"shop":"bakery"}}""",
                    """{"type":"node","id":2,"tags":{"name":"Без координат"}}""",
                    place("Лукойл"),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val candidates = client.search(request()).getOrThrow()

        assertEquals(listOf("Лукойл"), candidates.map { it.name })
    }

    @Test
    fun `second identical search is served from the cache`() = runTest {
        second.enqueue(MockResponse().setBody(elements(place("Лукойл"))))
        client.endpoints = listOf(second.url("/interpreter").toString())

        val firstResult = client.search(request())
        val cached = client.search(request())

        assertEquals(1, second.requestCount)
        assertEquals(firstResult.getOrThrow(), cached.getOrThrow())
    }

    @Test
    fun `html body is a failure not an escape`() = runTest {
        second.enqueue(MockResponse().setBody("<html>portal</html>"))
        client.endpoints = listOf(second.url("/interpreter").toString())

        val result = client.search(request())

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `short anchor chain answers empty without any request`() = runTest {
        val result = client.search(PoiSearchRequest(PoiKind.FUEL, listOf(RouteAnchor(55.0, 37.0))))

        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow().isEmpty())
        assertEquals(0, first.requestCount)
        assertEquals(0, second.requestCount)
    }

    @Test
    fun `all hosts failing surfaces a failure without urls`() = runTest {
        first.enqueue(MockResponse().setResponseCode(503))
        second.enqueue(MockResponse().setResponseCode(503))

        val result = client.search(request())

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("POI servers unavailable"))
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertFalse(message.contains("http"))
        assertFalse(message.contains("127.0.0.1"))
        assertEquals(1, first.requestCount)
        assertEquals(1, second.requestCount)
    }

    @Test
    fun `cancellation aborts the search`() = runTest {
        first.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        second.enqueue(MockResponse().setBody(elements(place("Лукойл"))))

        val deferred = async(Dispatchers.IO) { client.search(request()) }

        assertNotNull(first.takeRequest(5, TimeUnit.SECONDS))
        deferred.cancelAndJoin()

        assertTrue(deferred.isCancelled)
        assertTrue(deferred.getCompletionExceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertDrained()
        assertEquals(0, second.requestCount)
    }

    private fun request() = PoiSearchRequest(
        PoiKind.FUEL,
        listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.2, 37.2)),
    )

    /** The in-flight call is torn down, not left to run out the 4 s per-host timeout. */
    private fun assertDrained() {
        val deadline = System.currentTimeMillis() + 2_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(0, http.dispatcher.runningCallsCount())
    }

    private fun place(name: String, street: String? = null): String {
        val address = street?.let { ",\"addr:street\":\"$it\"" } ?: ""
        return """{"type":"node","id":1,"lat":55.05,"lon":37.05,"tags":{"name":"$name"$address}}"""
    }

    private fun elements(vararg items: String) = """{"elements":[${items.joinToString(",")}]}"""
}
