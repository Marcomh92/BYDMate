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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wire contract of [GoogleRoutesDetourClient]: protobuf durations become seconds, a missing or
 * empty `routes` key is a valid "no route", a present-but-unparseable route is a loud failure,
 * and cancellation aborts the measurement.
 */
class GoogleRoutesDetourClientTest {

    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private lateinit var client: GoogleRoutesDetourClient

    private val origin = RouteAnchor(55.0, 37.0)
    private val destination = RouteAnchor(55.2, 37.2)
    private val via = RouteAnchor(55.1, 37.1)

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        client = GoogleRoutesDetourClient(http)
        client.endpoint = server.url("/routes").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `whole-second duration parses with distance and polyline`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"routes":[{"duration":"1234s","distanceMeters":5000,"polyline":{"encodedPolyline":"abc"}}]}""",
            ),
        )

        val leg = client.measure(origin, destination, via = null, apiKey = "key").getOrThrow()

        assertNotNull(leg)
        assertEquals(1234, leg!!.seconds)
        assertEquals(5000, leg.meters)
        assertEquals("abc", leg.encodedPolyline)
    }

    @Test
    fun `fractional duration rounds to whole seconds`() = runTest {
        server.enqueue(MockResponse().setBody("""{"routes":[{"duration":"3.5s","distanceMeters":100}]}"""))

        val leg = client.measure(origin, destination, via = null, apiKey = "key").getOrThrow()

        assertEquals(4, leg!!.seconds)
    }

    @Test
    fun `missing routes key is no route`() = runTest {
        server.enqueue(MockResponse().setBody("{}"))

        assertNull(client.measure(origin, destination, via = null, apiKey = "key").getOrThrow())
    }

    @Test
    fun `empty routes array is no route`() = runTest {
        server.enqueue(MockResponse().setBody("""{"routes":[]}"""))

        assertNull(client.measure(origin, destination, via = null, apiKey = "key").getOrThrow())
    }

    @Test
    fun `present but malformed routes fail loudly`() = runTest {
        val bodies = listOf(
            """{"routes":[{}]}""" to "empty route",
            """{"routes":[{"duration":"10s"}]}""" to "missing distance",
            """{"routes":[{"distanceMeters":5}]}""" to "missing duration",
            """{"routes":[{"duration":"soon","distanceMeters":5}]}""" to "unparseable duration",
            """{"routes":[{"duration":"-5s","distanceMeters":5}]}""" to "negative duration",
            """{"routes":[{"duration":"10s","distanceMeters":-3}]}""" to "negative distance",
            """{"routes":[42]}""" to "non-object route",
        )
        bodies.forEach { server.enqueue(MockResponse().setBody(it.first)) }

        bodies.forEach { (body, name) ->
            val result = client.measure(origin, destination, via = null, apiKey = "key")
            assertTrue(name, result.isFailure)
            assertTrue(name, result.exceptionOrNull() is MapBadAnswer)
        }
        assertEquals(bodies.size, server.requestCount)
    }

    @Test
    fun `direct request has no intermediates while via marks the intermediate`() = runTest {
        repeat(2) {
            server.enqueue(
                MockResponse().setBody("""{"routes":[{"duration":"10s","distanceMeters":100}]}"""),
            )
        }

        client.measure(origin, destination, via = null, apiKey = "key")
        client.measure(origin, destination, via = via, apiKey = "key")

        val direct = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        val detour = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertFalse(direct.has("intermediates"))
        val stops = detour.getJSONArray("intermediates")
        assertEquals(1, stops.length())
        assertTrue(stops.getJSONObject(0).getBoolean("via"))
        val point = stops.getJSONObject(0).getJSONObject("location").getJSONObject("latLng")
        assertEquals(via.lat, point.getDouble("latitude"), 0.0)
        assertEquals(via.lon, point.getDouble("longitude"), 0.0)
    }

    @Test
    fun `request carries drive traffic fields mask and key`() = runTest {
        server.enqueue(MockResponse().setBody("""{"routes":[{"duration":"10s","distanceMeters":100}]}"""))

        client.measure(origin, destination, via = null, apiKey = "key")

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(recorded)
        val body = JSONObject(recorded!!.body.readUtf8())
        assertEquals("DRIVE", body.getString("travelMode"))
        assertEquals("TRAFFIC_AWARE", body.getString("routingPreference"))
        assertEquals(
            "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline",
            recorded.getHeader("X-Goog-FieldMask"),
        )
        assertEquals("key", recorded.getHeader("X-Goog-Api-Key"))
    }

    @Test
    fun `blank key fails before any call`() = runTest {
        val result = client.measure(origin, destination, via = null, apiKey = "  ")

        assertTrue(result.isFailure)
        assertEquals("Maps Platform key required in settings", result.exceptionOrNull()?.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `html body is a failure not an escape`() = runTest {
        server.enqueue(MockResponse().setBody("<html>portal</html>"))

        val result = client.measure(origin, destination, via = null, apiKey = "key")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is MapBadAnswer)
    }

    @Test
    fun `server error is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        assertTrue(client.measure(origin, destination, via = null, apiKey = "key").isFailure)
    }

    @Test
    fun `D10 a 400 for the departure time is retried once for current traffic`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))
        server.enqueue(MockResponse().setBody("""{"routes":[{"duration":"600s","distanceMeters":100}]}"""))

        val leg = client.measure(origin, destination, null, "key", departureEpochMs = 4_000_000_000_000L).getOrThrow()

        assertEquals(600, leg!!.seconds)
        assertTrue(leg.trafficNow)
        assertTrue(JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).has("departureTime"))
        assertFalse(JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).has("departureTime"))
    }

    @Test
    fun `L2 a request timeout or rate limit is not a final client error while 403 is`() = runTest {
        // Two answers for 408: the HTTP client itself repeats such a request once.
        repeat(2) { server.enqueue(MockResponse().setResponseCode(408)) }
        val timedOut = client.measure(origin, destination, via = null, apiKey = "key").exceptionOrNull()
        server.enqueue(MockResponse().setResponseCode(429))
        val limited = client.measure(origin, destination, via = null, apiKey = "key").exceptionOrNull()
        server.enqueue(MockResponse().setResponseCode(403))
        val refused = client.measure(origin, destination, via = null, apiKey = "key").exceptionOrNull()

        assertFalse("408: $timedOut", timedOut.isRoutesClientError())
        assertFalse("429: $limited", limited.isRoutesClientError())
        assertTrue("403: $refused", refused.isRoutesClientError())
    }

    @Test
    fun `cancellation aborts the measurement`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val deferred = async(Dispatchers.IO) { client.measure(origin, destination, via = null, apiKey = "key") }

        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        deferred.cancelAndJoin()

        assertTrue(deferred.isCancelled)
        assertTrue(deferred.getCompletionExceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertDrained()
    }

    /** The in-flight call is torn down, not left to run out the 8 s call timeout. */
    private fun assertDrained() {
        val deadline = System.currentTimeMillis() + 2_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(0, http.dispatcher.runningCallsCount())
    }
}
