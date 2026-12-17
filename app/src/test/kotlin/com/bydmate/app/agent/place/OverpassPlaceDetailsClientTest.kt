package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.RouteAnchor
import java.net.URLDecoder
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Transport contract of [OverpassPlaceDetailsClient]: category keywords map to tag filters,
 * free text becomes an escaped name regex, city keeps untagged entries and drops mismatches,
 * the phone is the first non-blank `;`-separated number from `phone` then `contact:phone`
 * (trimmed, or null when neither tag carries one), and mirror/total-timeout failures stay honest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OverpassPlaceDetailsClientTest {

    private lateinit var first: MockWebServer
    private lateinit var second: MockWebServer
    private val http = OkHttpClient()
    private lateinit var client: OverpassPlaceDetailsClient

    private val anchor = RouteAnchor(55.75, 37.61)

    @Before
    fun setup() {
        first = MockWebServer()
        first.start()
        second = MockWebServer()
        second.start()
        client = OverpassPlaceDetailsClient(http)
        client.endpoints = listOf(
            first.url("/interpreter").toString(),
            second.url("/interpreter").toString(),
        )
        client.calendar = { Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, Calendar.MONDAY) } }
    }

    @After
    fun tearDown() {
        first.shutdown()
        second.shutdown()
    }

    @Test
    fun `pharmacy keyword builds a category query without a name regex`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("аптека", anchor)

        val query = decodedQuery()
        assertTrue(query.contains("""node["amenity"="pharmacy"]"""))
        assertTrue(!query.contains("~"))
    }

    @Test
    fun `filler words are stripped before the category match`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("аптека рядом", anchor)

        val query = decodedQuery()
        assertTrue(query.contains("""node["amenity"="pharmacy"]"""))
        assertTrue(!query.contains("~"))
    }

    @Test
    fun `free text becomes an escaped name regex`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("Аптека 36.6 (круглосуточно)", anchor)

        val query = decodedQuery()
        assertTrue(query.contains("""["name"~"Аптека 36\.6 \(круглосуточно\)",i]"""))
        assertTrue(query.contains("""["brand"~"""))
    }

    @Test
    fun `choice label searches the leading name segment`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("Аптека, Ленина 1", anchor)

        val query = decodedQuery()
        assertTrue(query.contains(""""name"~"Аптека",i"""))
        assertTrue(!query.contains("Ленина"))
    }

    @Test
    fun `regex specials in a name cannot break the query`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("A.B|^$*+?()[{", anchor)

        val query = decodedQuery()
        assertTrue(query.contains("""A\.B\|\^\$\*\+\?\(\)\[\{"""))
    }

    @Test
    fun `query carries the overpass limit`() = runTest {
        second.enqueue(MockResponse().setBody(elements()))
        client.endpoints = listOf(second.url("/interpreter").toString())

        client.search("аптека", anchor)

        assertTrue(decodedQuery().contains("out center 150;"))
    }

    @Test
    fun `per-day 24-7 tag becomes always-open`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(node(tags = """"name":"Аптека","opening_hours":"Mo 24/7""""))),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("круглосуточно", places.single().hoursToday)
    }

    @Test
    fun `unparseable opening hours yield null, never a guess`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(node(tags = """"name":"Аптека","opening_hours":"open daily""""))),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals(1, places.size)
        assertEquals(null, places.single().hoursToday)
    }

    @Test
    fun `phone tag is trimmed and wins over contact phone`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(
                        tags = """"name":"Аптека","phone":"  +7 495 111-11-11 ","contact:phone":"+7 495 222-22-22"""",
                    ),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 111-11-11", places.single().phone)
    }

    @Test
    fun `contact phone is used when the phone tag is absent`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(node(tags = """"name":"Аптека","contact:phone":"  +7 495 222-22-22"""")),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 222-22-22", places.single().phone)
    }

    @Test
    fun `contact phone is used when the phone tag is blank`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(tags = """"name":"Аптека","phone":"   ","contact:phone":"+7 495 333-33-33""""),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 333-33-33", places.single().phone)
    }

    @Test
    fun `semicolon separated numbers keep the first one trimmed`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(node(tags = """"name":"Аптека","phone":"  +7 495 111-11-11 ; +7 495 222-22-22"""")),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 111-11-11", places.single().phone)
    }

    @Test
    fun `blank semicolon segments are skipped for the first non-blank number`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(node(tags = """"name":"Аптека","phone":" ;  +7 495 222-22-22 ; +7 495 333-33-33"""")),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 222-22-22", places.single().phone)
    }

    @Test
    fun `all-blank semicolon phone falls through to contact phone`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(tags = """"name":"Аптека","phone":" ; ","contact:phone":"+7 495 444-44-44""""),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 444-44-44", places.single().phone)
    }

    @Test
    fun `contact phone semicolon list keeps the first non-blank number`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(
                        tags = """"name":"Аптека","contact:phone":" ; +7 495 555-55-55 ; +7 495 666-66-66"""",
                    ),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals("+7 495 555-55-55", places.single().phone)
    }

    @Test
    fun `missing or blank phone tags yield null phone, never a blank string`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(id = 1, tags = """"name":"Без телефона""""),
                    node(id = 2, tags = """"name":"Пустой телефон","phone":"  ","contact:phone":" ;""""),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals(2, places.size)
        assertNull(places.first { it.name == "Без телефона" }.phone)
        assertNull(places.first { it.name == "Пустой телефон" }.phone)
    }

    @Test
    fun `city keeps untagged entries and drops mismatched tagged ones`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(id = 1, tags = """"name":"Наша","addr:city":"Москва""""),
                    node(id = 2, tags = """"name":"Без города""""),
                    node(id = 3, tags = """"name":"Чужая","addr:city":"Питер""""),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor, city = "Москва").getOrThrow()

        assertEquals(listOf("Наша", "Без города"), places.map { it.name })
    }

    @Test
    fun `city match is exact after trimming`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(id = 1, tags = """"name":"Область","addr:city":"Московская область""""),
                    node(id = 2, tags = """"name":"Наша","addr:city":"  москва  """"),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor, city = "Москва").getOrThrow()

        assertEquals(listOf("Наша"), places.map { it.name })
    }

    @Test
    fun `remark error moves to the next mirror`() = runTest {
        first.enqueue(MockResponse().setBody("""{"remark":"runtime error: query timed out","elements":[]}"""))
        second.enqueue(MockResponse().setBody(elements(node(tags = """"name":"Аптека""""))))

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals(listOf("Аптека"), places.map { it.name })
        assertEquals(1, first.requestCount)
        assertEquals(1, second.requestCount)
    }

    @Test
    fun `benign remark parses normally`() = runTest {
        second.enqueue(
            MockResponse().setBody("""{"remark":"Query completed","elements":[${node(tags = """"name":"Аптека"""")}]}"""),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals(listOf("Аптека"), places.map { it.name })
    }

    @Test
    fun `http error on every mirror is a failure`() = runTest {
        first.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        second.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = client.search("Аптека", anchor)

        assertTrue(result.isFailure)
        assertTrue(
            "message was: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.startsWith("OSM servers unavailable:") == true,
        )
        assertEquals(1, first.requestCount)
        assertEquals(1, second.requestCount)
    }

    @Test
    fun `total timeout is a place timeout failure`() = runTest {
        val stalled = MockWebServer()
        stalled.start()
        try {
            stalled.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            client.endpoints = listOf(stalled.url("/interpreter").toString())
            client.callTimeoutMs = 30_000L
            client.totalTimeoutMs = 500L

            val result = client.search("Аптека", anchor)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is PlaceTimeoutException)
        } finally {
            stalled.shutdown()
        }
    }

    @Test
    fun `untrusted tags normalize - long names stay unclipped, nameless and coordless drop`() = runTest {
        second.enqueue(
            MockResponse().setBody(
                elements(
                    node(id = 1, tags = """"name":"${"А".repeat(300)}""""),
                    node(id = 2, tags = """"addr:street":"Ленина""""),
                    node(id = 3, lat = null, tags = """"name":"Без координат""""),
                    way(id = 7, tags = """"brand":"Сеть","addr:street":"Ленина","addr:housenumber":"1""""),
                ),
            ),
        )
        client.endpoints = listOf(second.url("/interpreter").toString())

        val places = client.search("Аптека", anchor).getOrThrow()

        assertEquals(2, places.size)
        // The shared name clip was removed (U1 cap-removal): an overlong tag value is only
        // trimmed, so it survives intact — no byte budget and no ellipsis.
        assertEquals("А".repeat(300), places[0].name)
        assertEquals("Сеть", places[1].name)
        assertEquals("Ленина, 1", places[1].address)
        assertEquals("osm:way/7", places[1].id)
    }

    private fun decodedQuery(): String {
        val recorded = second.takeRequest(5, TimeUnit.SECONDS)!!
        return URLDecoder.decode(recorded.body.readUtf8(), "UTF-8")
    }

    private fun elements(vararg items: String): String =
        """{"elements":[${items.joinToString(",")}]}"""

    private fun node(id: Long = 1, lat: Double? = 55.751, tags: String): String {
        val coords = if (lat == null) "" else """"lat":$lat,"lon":37.618,"""
        return """{"type":"node","id":$id,${coords}"tags":{$tags}}"""
    }

    private fun way(id: Long, tags: String): String =
        """{"type":"way","id":$id,"center":{"lat":55.752,"lon":37.619},"tags":{$tags}}"""
}
