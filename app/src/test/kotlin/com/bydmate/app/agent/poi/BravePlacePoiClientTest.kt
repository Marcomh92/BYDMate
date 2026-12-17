package com.bydmate.app.agent.poi

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Contract of [BravePlacePoiClient]: corridor request shape, compact parsing, client-side
 * corridor filtering, `b:`-isolated caching, and failure mapping (including the malformed-endpoint
 * `IllegalArgumentException` seam). Tier T2 with the T1-relevant corruption angles.
 */
class BravePlacePoiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: BravePlacePoiClient
    private lateinit var cache: PoiSearchCache
    private var now = 1_000_000L

    private val a = RouteAnchor(55.0, 37.0)
    private val b = RouteAnchor(55.1, 37.1)

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        cache = PoiSearchCache()
        client = BravePlacePoiClient(OkHttpClient(), cache).also {
            it.endpoint = server.url("/res/v1/local/place_search").toString()
            it.nowMs = { now }
        }
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun request(limit: Int = 5) = PoiSearchRequest(PoiKind.FOOD, listOf(a, b), limit = limit)

    private fun placeJson(
        title: String = "Кафе",
        coords: String = "[55.05, 37.05]",
        extra: String = "",
    ): String = """{"title":"$title","coordinates":$coords$extra}"""

    // --- request shape ---

    @Test fun `route search sends corridor center covering radius and country ALL`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "ru")
        val url = server.takeRequest().requestUrl!!
        assertEquals("/res/v1/local/place_search", url.encodedPath)
        assertEquals(55.05, url.queryParameter("latitude")!!.toDouble(), 1e-9)
        assertEquals(37.05, url.queryParameter("longitude")!!.toDouble(), 1e-9)
        // The covering radius reaches the corridor's farthest corner (min 500 m floor).
        val expectedRadius = CorridorBounds.of(listOf(a, b))!!.coveringRadiusMeters()
        assertTrue(expectedRadius >= 500)
        assertEquals(expectedRadius.toString(), url.queryParameter("radius"))
        assertEquals("ALL", url.queryParameter("country"))
        assertEquals("15", url.queryParameter("count"))
        // FOOD kind maps to the restaurant category query.
        assertEquals("restaurant", url.queryParameter("q"))
    }

    @Test fun `unprefixed cache entries never serve brave searches`() = runTest {
        val box = CorridorBounds.of(listOf(a, b))!!
        cache.put("FOOD:${box.key()}:5:ru", now, listOf(PoiCandidate("junk", "Мусор", PoiKind.FOOD, 55.05, 37.05)))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        assertTrue(client.search(request(), "key", "ru").getOrThrow().isEmpty())
        // The unprefixed seed was ignored: a real request went out.
        assertEquals(1, server.requestCount)
        // The populated entry lives under the b: prefix and serves the repeat.
        assertEquals(emptyList<PoiCandidate>(), cache.get("b:FOOD:${box.key()}:5:ru", now))
        assertTrue(client.search(request(), "key", "ru").getOrThrow().isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test fun `poi count is tripled then clamped to five-twenty`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(limit = 1), "key", "ru")
        assertEquals("5", server.takeRequest().requestUrl!!.queryParameter("count"))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(limit = 7), "key2", "ru")
        assertEquals("20", server.takeRequest().requestUrl!!.queryParameter("count"))
    }

    @Test fun `supported search lang is sent unsupported omitted`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "ru")
        assertEquals("ru", server.takeRequest().requestUrl!!.queryParameter("search_lang"))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "kk")
        assertNull(server.takeRequest().requestUrl!!.queryParameter("search_lang"))
    }

    // Regression: the cache key segment is the NORMALIZED language (shared allowlist helper),
    // so messy variants of one code share an entry instead of each missing the cache.
    @Test fun `cache key uses the normalized search lang`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", " RU ")
        assertEquals("ru", server.takeRequest().requestUrl!!.queryParameter("search_lang"))

        client.search(request(), "key", "ru").getOrThrow()

        assertEquals("the normalized variant must hit the same cache entry", 1, server.requestCount)
    }

    @Test fun `different unsupported search langs share one cache entry`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "kk")
        assertNull(server.takeRequest().requestUrl!!.queryParameter("search_lang"))

        client.search(request(), "key", "xx").getOrThrow()

        assertEquals("both normalize to the empty segment, so one entry serves both", 1, server.requestCount)
    }

    @Test fun `request carries the subscription key and the app user agent`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "secret-key", "ru")
        val req = server.takeRequest()
        assertEquals("secret-key", req.getHeader("X-Subscription-Token"))
        assertEquals("application/json", req.getHeader("Accept"))
        assertTrue(req.getHeader("User-Agent")!!.startsWith("BYDMate/"))
        assertEquals("GET", req.method)
    }

    // --- parsing ---

    @Test fun `full place parses every field with lat-lon coordinate order`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{""" +
                """"id":"abc","title":"Кафе","coordinates":[55.05,37.05],""" +
                """"postal_address":{"displayAddress":"ул. Ленина 1"},""" +
                """"contact":{"telephone":"+375 17 000-00-00"},""" +
                """"opening_hours":{"current_day":[{"opens":"09:00","closes":"21:00"}]},""" +
                """"rating":{"ratingValue":4.5},""" +
                """"categories":["cafe","coffee"],""" +
                """"profile":{"url":"https://profile.example/x"}}]}"""))
        val candidates = client.search(request(), "key", "ru").getOrThrow()
        assertEquals(1, candidates.size)
        val c = candidates.single()
        assertEquals("brave:abc", c.id)
        assertEquals("Кафе", c.name)
        assertEquals(PoiKind.FOOD, c.kind)
        assertEquals(55.05, c.lat, 1e-9)
        assertEquals(37.05, c.lon, 1e-9)
        assertEquals("ул. Ленина 1", c.address)
        assertEquals("09:00–21:00", c.openingHours)
        assertEquals("+375 17 000-00-00", c.phone)
        // The corridor-mapped candidate drops Brave-only fields (rating, categories, url)
        // but keeps the phone; the raw parse keeps every field.
        server.enqueue(MockResponse().setBody(
            """{"results":[{""" +
                """"id":"abc","title":"Кафе","coordinates":[55.05,37.05],""" +
                """"contact":{"telephone":"  +375 17 000-00-00  "},""" +
                """"rating":{"ratingValue":4.5},""" +
                """"categories":["cafe","coffee"],""" +
                """"profile":{"url":"https://profile.example/x"}}]}"""))
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q")).single()
        // The raw parse itself trims the telephone, before any candidate mapping.
        assertEquals("+375 17 000-00-00", raw.phone)
        assertEquals("4.5", raw.rating)
        assertEquals(listOf("cafe", "coffee"), raw.categories)
        assertEquals("https://profile.example/x", raw.url)
    }

    @Test fun `candidate phone is trimmed`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[${placeJson(extra = "," + """"contact":{"telephone":"  +375 17 111-11-11  "}""")}]}"""))
        val candidates = client.search(request(), "key", "ru").getOrThrow()
        assertEquals("+375 17 111-11-11", candidates.single().phone)
    }

    @Test fun `absent or blank telephone yields null candidate phone`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[""" +
                """{"title":"Без телефона","coordinates":[55.05,37.05]},""" +
                """{"title":"Пустой телефон","coordinates":[55.06,37.06],""" +
                """"contact":{"telephone":"   "}},""" +
                """{"title":"Контакт без телефона","coordinates":[55.07,37.07],""" +
                """"contact":{"email":"cafe@example.com"}}]}"""))
        val candidates = client.search(request(), "key", "ru").getOrThrow()
        assertEquals(3, candidates.size)
        assertNull(candidates.first { it.name == "Без телефона" }.phone)
        assertNull(candidates.first { it.name == "Пустой телефон" }.phone)
        assertNull(candidates.first { it.name == "Контакт без телефона" }.phone)
    }

    @Test fun `cached corridor search keeps candidate phone without a second request`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[${placeJson(extra = "," + """"contact":{"telephone":"+375 17 222-22-22"}""")}]}"""))
        val first = client.search(request(), "key", "ru").getOrThrow()
        assertEquals("+375 17 222-22-22", first.single().phone)

        val secondResult = client.search(request(), "key", "ru").getOrThrow()

        assertEquals("+375 17 222-22-22", secondResult.single().phone)
        assertEquals(1, server.requestCount)
    }

    @Test fun `profile url wins over the top-level url and the top level is the fallback`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[${placeJson(extra = "," + """"url":"https://top.example","profile":{"url":"https://profile.example"}""")}]}}"""))
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q"))
        assertEquals("https://profile.example", raw.single().url)
        server.enqueue(MockResponse().setBody(
            """{"results":[${placeJson(extra = "," + """"url":"https://top.example"""")}]}}"""))
        assertEquals("https://top.example", runPlaceSearchRaw("key", BravePlaceQuery(query = "q")).single().url)
    }

    @Test fun `nameless results are skipped invalid coordinates become null`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"","coordinates":[55.05,37.05]},""" +
                """{"title":"Без координат"},""" +
                """{"title":"Мимо","coordinates":[56.0,38.0]}]}"""))
        // Raw parse skips the nameless entry but keeps the coordinate-less one
        // (dropping it is the corridor search step's job).
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q"))
        assertEquals(2, raw.size)
        assertNull(raw.first { it.name == "Без координат" }.latitude)
        // Corridor search drops both the coordinate-less and the out-of-box entries.
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"","coordinates":[55.05,37.05]},""" +
                """{"title":"Без координат"},""" +
                """{"title":"Мимо","coordinates":[56.0,38.0]}]}"""))
        assertTrue(client.search(request(), "key", "ru").getOrThrow().isEmpty())
    }

    @Test fun `non-numeric coordinates become null instead of failing`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[{"title":"Строки","coordinates":["55.05","abc"]},""" +
                """{"title":"Короткие","coordinates":[55.05]}]}"""))
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q"))
        assertEquals(2, raw.size)
        assertEquals(55.05, raw[0].latitude!!, 1e-9)
        assertNull(raw[0].longitude)
        assertEquals(55.05, raw[1].latitude!!, 1e-9)
        assertNull(raw[1].longitude)
    }

    @Test fun `missing id falls back to coordinates and name`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[${placeJson()}]}}"""))
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q"))
        assertEquals("55.05|37.05|Кафе", raw.single().id)
    }

    @Test fun `rating maps numbers null stays null categories skip blanks`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[""" +
                """{"title":"Первое","coordinates":[55.05,37.05],""" +
                """"rating":{"ratingValue":4.5},"categories":["a","","b",null]},""" +
                """{"title":"Второе","coordinates":[55.05,37.05],""" +
                """"rating":{"ratingValue":null}},""" +
                """{"title":"Третье","coordinates":[55.05,37.05]}]}"""))
        val raw = runPlaceSearchRaw("key", BravePlaceQuery(query = "q"))
        assertEquals("4.5", raw[0].rating)
        assertEquals(listOf("a", "b"), raw[0].categories)
        assertNull(raw[1].rating)
        assertNull(raw[2].rating)
        assertTrue(raw[2].categories.isEmpty())
    }

    @Test fun `duplicate ids are returned once per search`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"results":[${placeJson()},${placeJson()}]}}"""))
        assertEquals(1, client.search(request(), "key", "ru").getOrThrow().size)
    }

    // --- cache ---

    @Test fun `second identical search is served from the cache`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "ru")
        client.search(request(), "key", "ru")
        assertEquals(1, server.requestCount)
    }

    @Test fun `language is part of the cache key`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "ru")
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        client.search(request(), "key", "en")
        assertEquals(2, server.requestCount)
    }

    // --- failures ---

    @Test fun `blank key fails without a request`() = runTest {
        assertTrue(client.search(request(), "   ", "ru").isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun `malformed json body is a bad-json failure`() = runTest {
        server.enqueue(MockResponse().setBody("""{"results": broken"""))
        val result = client.search(request(), "key", "ru")
        assertTrue(result.isFailure)
        assertEquals("bad JSON", result.exceptionOrNull()?.message)
    }

    @Test fun `empty body is a failure not an empty success`() = runTest {
        server.enqueue(MockResponse().setBody("   "))
        assertTrue(client.search(request(), "key", "ru").isFailure)
    }

    @Test fun `cancellation drops the in-flight place search`() = runBlocking {
        client.callTimeoutMs = 60_000L
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { client.placeSearch("key", BravePlaceQuery(query = "q")) }
        assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
        // Fail fast on regression: a non-cancellable client would hang until the 60 s timeout.
        withTimeout(10_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }

    @Test fun `http error is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(client.search(request(), "key", "ru").isFailure)
    }

    @Test fun `malformed endpoint is a failure never a throw`() = runTest {
        client.endpoint = "ht!tp://::bad"
        assertTrue(client.search(request(), "key", "ru").isFailure)
    }

    @Test fun `fewer than two anchors succeeds empty without a request`() = runTest {
        val one = PoiSearchRequest(PoiKind.FOOD, listOf(a))
        assertTrue(client.search(one, "key", "ru").getOrThrow().isEmpty())
        assertEquals(0, server.requestCount)
    }

    private suspend fun runPlaceSearchRaw(apiKey: String, query: BravePlaceQuery) =
        client.placeSearch(apiKey, query).getOrThrow()
}
