package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.RouteAnchor
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Transport contract of [GooglePlaceDetailsClient]: the request carries the isolated extended
 * field mask (opening hours and phone live only here, never in the on-route POI mask), today's
 * hours are matched by localized weekday name — never by position — and the phone prefers the
 * national number, falls back to the international one, and stays null when neither is given.
 */
class GooglePlaceDetailsClientTest {

    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private lateinit var client: GooglePlaceDetailsClient

    private val anchor = RouteAnchor(55.75, 37.61)

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        client = GooglePlaceDetailsClient(http)
        client.endpoint = server.url("/places").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `blank key fails before any call`() = runTest {
        val result = client.search("Аптека", null, anchor, "   ", "ru")

        assertTrue(result.isFailure)
        assertEquals("Maps Platform key required in settings", result.exceptionOrNull()?.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `field mask carries the isolated extended opening-hours and phone mask`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search("Аптека", null, anchor, "test-key", "ru")

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals(
            "places.id,places.displayName,places.formattedAddress,places.location," +
                "places.businessStatus,places.currentOpeningHours,places.regularOpeningHours," +
                "places.nationalPhoneNumber,places.internationalPhoneNumber,places.types",
            recorded!!.getHeader("X-Goog-FieldMask"),
        )
        assertEquals("test-key", recorded.getHeader("X-Goog-Api-Key"))
    }

    @Test
    fun `sibling on-route mask stays narrow`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))
        val poi = com.bydmate.app.agent.poi.GooglePlacesPoiClient(
            http,
            com.bydmate.app.agent.poi.PoiSearchCache(),
        )
        poi.endpoint = server.url("/poi").toString()

        poi.search(
            com.bydmate.app.agent.poi.PoiSearchRequest(
                com.bydmate.app.agent.poi.PoiKind.FUEL,
                listOf(anchor, RouteAnchor(55.76, 37.62)),
            ),
            "test-key",
            "ru",
        )

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals(
            "places.id,places.displayName,places.formattedAddress,places.location,places.businessStatus",
            recorded!!.getHeader("X-Goog-FieldMask"),
        )
    }

    @Test
    fun `places types are parsed trimmed without blanks and absent types stay empty`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"places":[
                    {"id":"a","displayName":{"text":"Kerkstraat 12"},"formattedAddress":"Kerkstraat 12, Haarlem",
                     "location":{"latitude":52.38,"longitude":4.65},"businessStatus":"OPERATIONAL",
                     "types":["street_address","  route ",""]},
                    {"id":"b","displayName":{"text":"Haarlem"},"formattedAddress":"Haarlem",
                     "location":{"latitude":52.39,"longitude":4.66},"businessStatus":"OPERATIONAL"}
                ]}""",
            ),
        )
        todayIs(Calendar.MONDAY)

        val places = client.search("Kerkstraat 12", null, anchor, "test-key", "en").getOrThrow()

        assertEquals(listOf("street_address", "route"), places[0].types)
        assertEquals(
            "a result without types keeps an empty list so its precision stays UNKNOWN (D3.1)",
            emptyList<String>(),
            places[1].types,
        )
    }

    @Test
    fun `request carries city-joined query, language and biased circle`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search("Аптека 36.6", "Москва", anchor, "test-key", "ru")

        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("Аптека 36.6, Москва", body.getString("textQuery"))
        assertEquals("ru", body.getString("languageCode"))
        val center = body.getJSONObject("locationBias").getJSONObject("circle").getJSONObject("center")
        assertEquals(55.75, center.getDouble("latitude"), 0.0)
        assertEquals(37.61, center.getDouble("longitude"), 0.0)
        assertEquals(
            50_000.0,
            body.getJSONObject("locationBias").getJSONObject("circle").getDouble("radius"),
            0.0,
        )
    }

    @Test
    fun `no location means no bias`() = runTest {
        server.enqueue(MockResponse().setBody("""{"places":[]}"""))

        client.search("Аптека", null, null, "test-key", "ru")

        val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertTrue(!body.has("locationBias"))
    }

    @Test
    fun `sunday-first list matches sunday by name, not by position`() = runTest {
        server.enqueue(MockResponse().setBody(placesJson(sundayFirstDescriptions())))
        todayIs(Calendar.SUNDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow()

        // Positional indexing into a Monday-first assumption would return Monday's line.
        assertEquals("10:00–14:00", places.single().hoursToday)
    }

    @Test
    fun `monday-first list still matches by name`() = runTest {
        server.enqueue(MockResponse().setBody(placesJson(mondayFirstDescriptions())))
        todayIs(Calendar.SUNDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow()

        assertEquals("10:00–14:00", places.single().hoursToday)
    }

    @Test
    fun `russian weekday names match with russian locale`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(
                    listOf(
                        "понедельник: 09:00–18:00",
                        "вторник: 09:00–18:00",
                        "среда: 09:00–20:00",
                    ),
                    hoursKey = "regularOpeningHours",
                ),
            ),
        )
        todayIs(Calendar.WEDNESDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "ru").getOrThrow()

        assertEquals("09:00–20:00", places.single().hoursToday)
    }

    @Test
    fun `current hours win over regular hours for the same day`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(
                    listOf("Wednesday: 09:00–18:00"),
                    regular = listOf("Wednesday: 10:00–16:00"),
                ),
            ),
        )
        todayIs(Calendar.WEDNESDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow()

        assertEquals("09:00–18:00", places.single().hoursToday)
    }

    @Test
    fun `regular hours back the current ones up`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(listOf("Wednesday: 10:00–16:00"), hoursKey = "regularOpeningHours"),
            ),
        )
        todayIs(Calendar.WEDNESDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow()

        assertEquals("10:00–16:00", places.single().hoursToday)
    }

    @Test
    fun `unmatched weekday names yield null hours, never a guessed day`() = runTest {
        server.enqueue(MockResponse().setBody(placesJson(listOf("Xyzday: 09:00–18:00"))))
        todayIs(Calendar.MONDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "xx").getOrThrow()

        assertEquals(1, places.size)
        assertNull(places.single().hoursToday)
    }

    @Test
    fun `blank id falls back to a name and coordinate id`() = runTest {
        server.enqueue(MockResponse().setBody(placesJson(listOf("Monday: 09:00–18:00"), id = null)))
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertTrue(place.id.startsWith("google:"))
        assertTrue(place.id.contains("Аптека"))
    }

    @Test
    fun `google id is namespaced`() = runTest {
        server.enqueue(
            MockResponse().setBody(placesJson(listOf("Monday: 09:00–18:00"), id = "ChIJ123")),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("google:ChIJ123", place.id)
    }

    @Test
    fun `overlong names are returned unclipped, never truncated`() = runTest {
        // The shared name clip was removed (U1 cap-removal): a name is only trimmed, so an
        // overlong value must survive intact — no byte budget and no ellipsis.
        server.enqueue(
            MockResponse().setBody(
                placesJson(listOf("Monday: 09:00–18:00"), name = "А".repeat(300)),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("А".repeat(300), place.name)
    }

    @Test
    fun `closed and incomplete places are skipped`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"places":[
                    {"id":"a","displayName":{"text":"Закрыта"},"location":{"latitude":55.05,"longitude":37.05},"businessStatus":"CLOSED_PERMANENTLY"},
                    {"id":"b","displayName":{"text":"Без координат"},"businessStatus":"OPERATIONAL"},
                    {"id":"c","formattedAddress":"Ленина 2",
                     "location":{"latitude":55.06,"longitude":37.06},"businessStatus":"OPERATIONAL"},
                    {"id":"d","displayName":{"text":"Аптека"},"formattedAddress":"Ленина 1",
                     "location":{"latitude":55.07,"longitude":37.07},"businessStatus":"OPERATIONAL"}
                ]}""",
            ),
        )
        todayIs(Calendar.MONDAY)

        val places = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow()

        assertEquals(listOf("Аптека"), places.map { it.name })
        assertEquals("Ленина 1", places.single().address)
    }

    @Test
    fun `national phone wins over international and is trimmed`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(
                    listOf("Monday: 09:00–18:00"),
                    nationalPhone = "  +7 495 000-00-00  ",
                    internationalPhone = "+7 495 999-99-99",
                ),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("+7 495 000-00-00", place.phone)
    }

    @Test
    fun `international phone is the fallback when national is absent`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(listOf("Monday: 09:00–18:00"), internationalPhone = "+7 495 111-11-11"),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("+7 495 111-11-11", place.phone)
    }

    @Test
    fun `blank national phone falls back to international`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(
                    listOf("Monday: 09:00–18:00"),
                    nationalPhone = "   ",
                    internationalPhone = "  +7 495 222-22-22 ",
                ),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("+7 495 222-22-22", place.phone)
    }

    @Test
    fun `absent phone fields yield null phone, never a blank string`() = runTest {
        server.enqueue(MockResponse().setBody(placesJson(listOf("Monday: 09:00–18:00"))))
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertNull(place.phone)
    }

    @Test
    fun `blank phone fields yield null phone, never a blank string`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                placesJson(
                    listOf("Monday: 09:00–18:00"),
                    nationalPhone = "  ",
                    internationalPhone = " ",
                ),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertNull(place.phone)
    }

    @Test
    fun `explicit json null national phone falls back to international`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"places":[{"id":"ChIJ1","displayName":{"text":"Аптека"},"formattedAddress":"Ленина 1",
                    "location":{"latitude":55.751,"longitude":37.618},"businessStatus":"OPERATIONAL",
                    "nationalPhoneNumber":null,"internationalPhoneNumber":"+7 495 777-77-77"}]}""",
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals("+7 495 777-77-77", place.phone)
    }

    @Test
    fun `overlong phone is returned unclipped, never truncated`() = runTest {
        // Phone is only trimmed, never clipped to the name/address byte budgets: a truncated
        // number would be wrong and undialable, so an overlong value must survive intact.
        val longPhone = "+7 495 000-00-00 ext " + "1".repeat(200)
        assertTrue(longPhone.toByteArray(Charsets.UTF_8).size > 160)
        server.enqueue(
            MockResponse().setBody(
                placesJson(listOf("Monday: 09:00–18:00"), nationalPhone = "  $longPhone  "),
            ),
        )
        todayIs(Calendar.MONDAY)

        val place = client.search("Аптека", null, anchor, "test-key", "en").getOrThrow().single()

        assertEquals(longPhone, place.phone)
    }

    @Test
    fun `http error is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = client.search("Аптека", null, anchor, "test-key", "ru")

        assertTrue(result.isFailure)
    }

    private fun todayIs(day: Int) {
        client.todayCalendar = {
            Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, day) }
        }
    }

    private fun sundayFirstDescriptions(): List<String> = listOf(
        "Sunday: 10:00–14:00",
        "Monday: 09:00–18:00",
        "Tuesday: 09:00–18:00",
        "Wednesday: 09:00–18:00",
        "Thursday: 09:00–18:00",
        "Friday: 09:00–18:00",
        "Saturday: 10:00–16:00",
    )

    private fun mondayFirstDescriptions(): List<String> = listOf(
        "Monday: 09:00–18:00",
        "Tuesday: 09:00–18:00",
        "Wednesday: 09:00–18:00",
        "Thursday: 09:00–18:00",
        "Friday: 09:00–18:00",
        "Saturday: 10:00–16:00",
        "Sunday: 10:00–14:00",
    )

    @Suppress("LongParameterList") // test factory: one knob per response field the cases vary
    private fun placesJson(
        descriptions: List<String>,
        hoursKey: String = "currentOpeningHours",
        regular: List<String>? = null,
        id: String? = "ChIJ1",
        name: String = "Аптека",
        nationalPhone: String? = null,
        internationalPhone: String? = null,
    ): String {
        val descriptionsJson = descriptions.joinToString(",", "[", "]") { "\"$it\"" }
        val idJson = if (id == null) "" else """"id":"$id","""
        val regularJson = regular?.let {
            ""","regularOpeningHours":{"weekdayDescriptions":[${it.joinToString(",") { d -> "\"$d\"" }}]}"""
        }.orEmpty()
        val nationalJson = nationalPhone?.let { ""","nationalPhoneNumber":"$it"""" }.orEmpty()
        val internationalJson = internationalPhone?.let { ""","internationalPhoneNumber":"$it"""" }.orEmpty()
        return """{"places":[{${idJson}"displayName":{"text":"$name"},"formattedAddress":"Ленина 1",
            "location":{"latitude":55.751,"longitude":37.618},"businessStatus":"OPERATIONAL",
            "$hoursKey":{"weekdayDescriptions":$descriptionsJson}$regularJson$nationalJson$internationalJson}]}"""
    }
}
