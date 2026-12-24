package com.bydmate.app.agent

import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.fakes.FakeRouteStatusPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherHours
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.services.WeatherService
import com.bydmate.app.assistant.services.WeatherSources
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P13-U0 hourly weather (plan Section 4.9): the additive hourly series of [WeatherClient], its
 * passthrough through [WeatherService], and [WeatherHours.around] selection. Adversary angles:
 * offset-less or malformed hourly blocks, per-hour nulls, a bad timestamp poisoning the series,
 * window inclusivity at both edges, and the daily shape staying byte-identical without hourly.
 */
class WeatherHourlyTest {

    private lateinit var server: MockWebServer
    private lateinit var client: WeatherClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val rewrite = Interceptor { chain ->
            val request = chain.request()
            val url = request.url.newBuilder()
                .scheme(server.url("/").scheme)
                .host(server.url("/").host)
                .port(server.url("/").port)
                .build()
            chain.proceed(request.newBuilder().url(url).build())
        }
        client = WeatherClient(OkHttpClient.Builder().addInterceptor(rewrite).build())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setBody(body).setHeader("Content-Type", "application/json"))
    }

    private fun forecastJson(hourly: String?): String {
        val hourlyPart = hourly?.let { """"hourly":$it""" }?.let { ",$it" } ?: ""
        return """
            {"utc_offset_seconds":3600,
             "current":{"temperature_2m":4.5,"apparent_temperature":2.0,"weather_code":3,
                        "wind_speed_10m":5.0,"relative_humidity_2m":80},
             "daily":{"time":["2026-12-23"],"temperature_2m_max":[7.0],"temperature_2m_min":[1.0],
                      "weather_code":[61],"precipitation_probability_max":[40]}$hourlyPart}
        """.trimIndent()
    }

    @Test
    fun `forecast parses hourly fields and places local hours on the utc timeline`() = runTest {
        enqueue(
            forecastJson(
                """{"time":["2026-12-23T14:00","2026-12-23T15:00","2026-12-23T16:00"],
                    "temperature_2m":[4.0,null,6.0],"precipitation":[0.0,1.2,null],
                    "precipitation_probability":[10,null,90],"weather_code":[3,65,95],
                    "wind_gusts_10m":[3.0,16.7,null]}""",
            ),
        )

        val result = client.forecast(52.1, 5.12, VoiceLanguage.EN)
        val json = JSONObject(result.getOrThrow())
        val hourly = json.getJSONArray("hourly")

        assertEquals(3, hourly.length())
        val epoch15 = hourly.getJSONObject(1).getLong("epoch_ms")
        assertEquals(
            "15:00 at utc+1 is 14:00Z",
            java.time.Instant.parse("2026-12-23T14:00:00Z").toEpochMilli(),
            epoch15,
        )
        val first = hourly.getJSONObject(0)
        assertEquals("2026-12-23T14:00", first.getString("time"))
        assertEquals(4.0, first.getDouble("temp_c"), 0.001)
        assertEquals(65, hourly.getJSONObject(1).getInt("weather_code"))
        assertEquals("heavy rain", hourly.getJSONObject(1).getString("text"))
        assertEquals(16.7, hourly.getJSONObject(1).getDouble("gust_ms"), 0.001)
        // Nulls are omitted per-field, never poison the entry or the series.
        assertTrue("null temp omitted", !hourly.getJSONObject(1).has("temp_c"))
        assertTrue("null precip omitted", !hourly.getJSONObject(2).has("precip_mm"))
        assertTrue("null gust omitted", !hourly.getJSONObject(2).has("gust_ms"))
        // Daily shape unchanged.
        val days = json.getJSONArray("days")
        assertEquals("2026-12-23", days.getJSONObject(0).getString("date"))
        assertEquals(7.0, days.getJSONObject(0).getDouble("max_c"), 0.001)
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request recorded" }
        assertTrue(
            "hourly variables requested: ${request.path}",
            request.path.orEmpty().contains("hourly=temperature_2m"),
        )
    }

    @Test
    fun `forecast without an hourly block yields an empty hourly array and unchanged daily`() = runTest {
        enqueue(forecastJson(hourly = null))

        val json = JSONObject(client.forecast(52.1, 5.12, VoiceLanguage.EN).getOrThrow())

        assertEquals(0, json.getJSONArray("hourly").length())
        assertEquals(1, json.getJSONArray("days").length())
        assertEquals(4.5, json.getJSONObject("now").getDouble("temp_c"), 0.001)
    }

    @Test
    fun `forecast without a utc offset drops hourly but keeps daily`() = runTest {
        val body = forecastJson(
            """{"time":["2026-12-23T15:00"],"temperature_2m":[4.0]}""",
        ).replace(""""utc_offset_seconds":3600,""", "")
        enqueue(body)

        val json = JSONObject(client.forecast(52.1, 5.12, VoiceLanguage.EN).getOrThrow())

        assertEquals(0, json.getJSONArray("hourly").length())
        assertEquals(1, json.getJSONArray("days").length())
    }

    @Test
    fun `forecast skips an unparseable hour timestamp instead of failing`() = runTest {
        enqueue(
            forecastJson(
                """{"time":["not-a-time","2026-12-23T15:00"],
                    "temperature_2m":[1.0,4.0],"weather_code":[61,61]}""",
            ),
        )

        val hourly = JSONObject(client.forecast(52.1, 5.12, VoiceLanguage.EN).getOrThrow())
            .getJSONArray("hourly")

        assertEquals(1, hourly.length())
        assertEquals("2026-12-23T15:00", hourly.getJSONObject(0).getString("time"))
    }

    @Test
    fun `service passes hourly through and keeps it when the day is filtered`() = runTest {
        val clientJson = """
            {"now":{"temp_c":4.5,"feels_c":2.0,"text":"overcast","wind_ms":5.0,"humidity":80},
             "days":[{"date":"2026-12-23","min_c":1.0,"max_c":7.0,"text":"slight rain","precip_prob":40},
                     {"date":"2026-12-24","min_c":0.5,"max_c":6.0,"text":"clear","precip_prob":0}],
             "hourly":[{"time":"2026-12-23T15:00","epoch_ms":1000,"temp_c":4.0,"weather_code":65,
                        "text":"heavy rain","gust_ms":16.7}]}
        """.trimIndent()
        val weatherClient = mockk<WeatherClient>()
        coEvery { weatherClient.forecast(any(), any(), any()) } returns Result.success(clientJson)
        val service = WeatherService(
            WeatherSources(
                weatherClient = weatherClient,
                location = FakeLocationPort(),
                routeStatus = FakeRouteStatusPort(),
                memory = mockk(relaxed = true),
                savedPlaces = mockk(relaxed = true),
                placeRepository = mockk<PlaceRepository>(relaxed = true),
                assistantSettings = AssistantSettings(FakeSharedPreferences()),
            ),
        )
        service.nowMs = { java.time.Instant.parse("2026-12-23T12:00:00Z").toEpochMilli() }

        val today = service.report(WeatherRequest()) as WeatherOutcome.Found
        assertEquals(1, today.report.hourly.size)
        assertEquals(65, today.report.hourly.single().weatherCode)
        assertEquals(16.7, today.report.hourly.single().gustMs ?: -1.0, 0.001)

        val tomorrow = service.report(WeatherRequest(whenText = "tomorrow")) as? WeatherOutcome
        assertTrue("tomorrow filter keeps hourly unfiltered", tomorrow is WeatherOutcome.Found)
        val found = tomorrow as WeatherOutcome.Found
        assertEquals(1, found.report.hourly.size)
        assertTrue("forecast narrowed to tomorrow", found.report.forecast.single().date == "2026-12-24")
    }

    @Test
    fun `service without hourly in the client json reports an empty series`() = runTest {
        val clientJson = """
            {"now":{"temp_c":4.5,"feels_c":2.0,"text":"overcast","wind_ms":5.0,"humidity":80},
             "days":[{"date":"2026-12-23","min_c":1.0,"max_c":7.0,"text":"slight rain","precip_prob":40}]}
        """.trimIndent()
        val weatherClient = mockk<WeatherClient>()
        coEvery { weatherClient.forecast(any(), any(), any()) } returns Result.success(clientJson)
        val service = WeatherService(
            WeatherSources(
                weatherClient = weatherClient,
                location = FakeLocationPort(),
                routeStatus = FakeRouteStatusPort(),
                memory = mockk(relaxed = true),
                savedPlaces = mockk(relaxed = true),
                placeRepository = mockk<PlaceRepository>(relaxed = true),
                assistantSettings = AssistantSettings(FakeSharedPreferences()),
            ),
        )
        service.nowMs = { 0L }

        val found = service.report(WeatherRequest()) as WeatherOutcome.Found
        assertTrue(found.report.hourly.isEmpty())
        assertEquals(
            PortFailure.NOT_FOUND,
            (service.report(WeatherRequest(whenText = "bogus")) as? WeatherOutcome.Failure)?.reason,
        )
    }

    @Test
    fun `around includes both window edges sorts by time and ignores far hours`() {
        val series = listOf(
            WeatherHour(time = "b", epochMs = 7_200_000L),
            WeatherHour(time = "a", epochMs = 0L),
            WeatherHour(time = "c", epochMs = 3_600_000L),
            WeatherHour(time = "far", epochMs = 3_600_001L + 3_600_000L),
        )

        val around = WeatherHours.around(series, atEpochMs = 3_600_000L)

        assertEquals(listOf("a", "c", "b"), around.map { it.time })
        assertTrue(WeatherHours.around(series, atEpochMs = 100_000_100L).isEmpty())
        assertTrue(WeatherHours.around(emptyList(), atEpochMs = 0L).isEmpty())
    }

    @Test
    fun `around with a zero window keeps only the exact arrival hour`() {
        val series = listOf(
            WeatherHour(time = "before", epochMs = 3_599_999L),
            WeatherHour(time = "exact", epochMs = 3_600_000L),
            WeatherHour(time = "after", epochMs = 3_600_001L),
        )

        val around = WeatherHours.around(series, atEpochMs = 3_600_000L, windowMs = 0L)

        assertEquals(listOf("exact"), around.map { it.time })
    }
}
