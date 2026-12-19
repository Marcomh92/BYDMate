package com.bydmate.app.agent

import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 5A-0 survivors (P4-T1): failure-phrase localization for all AssistantFailure keys,
 * weather geocode language param, settlement accept-language, and the BackupManager
 * exclusion of the legacy agent_day_memory prefs key.
 */
class Wave5A0LanguagesAndCacheTest {










    @Test
    fun `VoiceOverlayText localizes all 8 AssistantFailure keys for all non RU languages`() {
        val failures = listOf(
            AssistantFailure.BAD_KEY,
            AssistantFailure.RATE_LIMIT,
            AssistantFailure.SERVER_UNAVAILABLE,
            AssistantFailure.NO_FUNDS,
            AssistantFailure.MODEL_NOT_FOUND,
            AssistantFailure.BAD_REQUEST,
            AssistantFailure.NO_CONNECTION,
            AssistantFailure.INTERRUPTED,
        )
        val cyrillic = Regex("[\\u0400-\\u04FF]")
        val latinAndArabic = setOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.UZ, VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR,
            VoiceLanguage.NL,
        )
        for (failure in failures) {
            val raw = failure.key
            assertEquals(
                VoiceOverlayText.failurePhrase(VoiceLanguage.RU, failure),
                VoiceOverlayText.localizeKnownError(VoiceLanguage.RU, raw),
            )
            for (lang in VoiceLanguage.entries.filter { it != VoiceLanguage.RU }) {
                val localized = VoiceOverlayText.failurePhrase(lang, failure)
                assertTrue("$lang blank for $raw", localized.isNotBlank())
                assertNotEquals("$lang still key for $raw", raw, localized)
                if (lang in latinAndArabic) {
                    assertFalse("$lang Cyrillic leaked: $localized", cyrillic.containsMatchIn(localized))
                }
            }
        }
    }

    @Test
    fun `weather client geocode passes language param and forecast localizes wmo text`() = runTest {
        var lastUrl = ""
        val forecastBody = """
            {
              "current":{"temperature_2m":20.0,"apparent_temperature":19.0,"weather_code":3,"wind_speed_10m":3.0,"relative_humidity_2m":50},
              "daily":{"time":["2026-07-04"],"temperature_2m_max":[24.0],"temperature_2m_min":[15.0],"weather_code":[0],"precipitation_probability_max":[10]}
            }
        """.trimIndent()
        val geocodeBody = """{"results":[{"name":"Berlin","latitude":52.52,"longitude":13.405}]}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            lastUrl = req.url.toString()
            val body = if (req.url.host == "geocoding-api.open-meteo.com") geocodeBody else forecastBody
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

        val client = WeatherClient(http)
        assertTrue(client.geocode("Berlin", VoiceLanguage.DE).isSuccess)
        assertTrue("expected language=de in $lastUrl", lastUrl.contains("language=de"))

        val enForecast = JSONObject(client.forecast(52.52, 13.405, VoiceLanguage.EN).getOrThrow())
        val nowEn = enForecast.getJSONObject("now").getString("text")
        val dayEn = enForecast.getJSONArray("days").getJSONObject(0).getString("text")
        assertNotEquals("пасмурно", nowEn)
        assertNotEquals("ясно", dayEn)
        assertEquals("overcast", nowEn.lowercase())
        assertEquals("clear sky", dayEn.lowercase())

        val ruForecast = JSONObject(client.forecast(52.52, 13.405, VoiceLanguage.RU).getOrThrow())
        assertEquals("пасмурно", ruForecast.getJSONObject("now").getString("text"))
    }

    @Test
    fun `settlement search lookup sends accept language for current voice language`() = runTest {
        val overpass = MockWebServer().apply { start() }
        val nominatim = MockWebServer().apply { start() }
        val minsk = requireNotNull(javaClass.classLoader?.getResource("nominatim/reverse-minsk.json")).readText()
        try {
            overpass.enqueue(MockResponse().setResponseCode(504))
            nominatim.enqueue(MockResponse().setBody(minsk))
            val client = SettlementSearchClient(OkHttpClient()).apply {
                endpoints = listOf(overpass.url("/api/interpreter").toString())
                nominatimUrl = nominatim.url("/reverse").toString()
            }
            val result = client.search(53.8946, 27.5474, 15_000, 50_000, VoiceLanguage.DE)
            assertTrue(result.isSuccess)
            val req = nominatim.takeRequest()
            assertEquals("de", req.requestUrl?.queryParameter("accept-language"))
        } finally {
            overpass.shutdown()
            nominatim.shutdown()
        }
    }





    @Test
    fun `backup manager excludes agent day memory from voice prefs`() {
        val excluded = BackupManager.EXCLUDED_PREFS_KEYS["voice"].orEmpty()
        assertTrue("agent_day_memory must be excluded from voice backup", "agent_day_memory" in excluded)
    }

}
