package com.bydmate.app.agent

import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Open-Meteo client for the get_weather tool. No API key required for either endpoint.
 */
@Singleton
class WeatherClient @Inject constructor(private val http: OkHttpClient) {

    /** Failure whose message is model-facing English text, safe to surface in tool error JSON.
     *  Any other Throwable (HTTP codes, parse errors, timeouts) carries a technical English
     *  message and must be collapsed to a generic English error by the caller. */
    class UserError(message: String) : IOException(message)

    /** A non-2xx answer; [code] is safe to log, unlike the URL with the coordinates. */
    class HttpError(val code: Int) : IOException("HTTP $code")

    /** A geocoded location: coordinates plus the resolved place name, voiced back by the tool. */
    data class GeoPoint(val lat: Double, val lon: Double, val name: String)

    /**
     * Current conditions, the 3-day daily forecast and the additive hourly series, compacted into
     * the JSON `WeatherService` parses into a `WeatherReport`. `hourly` is empty when the response
     * has none; `now` and `days` keep their existing shape.
     */
    suspend fun forecast(
        lat: Double,
        lon: Double,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): Result<String> = withContext(Dispatchers.IO) {
        val startMs = System.nanoTime() / NANOS_PER_MS
        runCatching {
            val url = FORECAST_URL.toHttpUrl().newBuilder()
                .addQueryParameter("latitude", lat.toString())
                .addQueryParameter("longitude", lon.toString())
                .addQueryParameter("current",
                    "temperature_2m,apparent_temperature,weather_code,wind_speed_10m,relative_humidity_2m")
                .addQueryParameter("daily",
                    "temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max")
                .addQueryParameter("hourly", HOURLY_VARIABLES)
                .addQueryParameter("timezone", "auto")
                .addQueryParameter("forecast_days", "3")
                // Open-Meteo defaults to km/h; the JSON wind fields are wind_ms and gust_ms.
                .addQueryParameter("wind_speed_unit", "ms")
                .build()
            http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                    ?: throw IOException("empty body")
                val json = JSONObject(body)
                val current = json.getJSONObject("current")
                val now = JSONObject().apply {
                    put("temp_c", current.getDouble("temperature_2m"))
                    put("feels_c", current.getDouble("apparent_temperature"))
                    put("text", wmoText(current.getInt("weather_code"), language))
                    put("wind_ms", current.getDouble("wind_speed_10m"))
                    put("humidity", current.getInt("relative_humidity_2m"))
                }
                val daily = json.getJSONObject("daily")
                val dates = daily.getJSONArray("time")
                val maxT = daily.getJSONArray("temperature_2m_max")
                val minT = daily.getJSONArray("temperature_2m_min")
                val codes = daily.getJSONArray("weather_code")
                val precip = daily.getJSONArray("precipitation_probability_max")
                val days = JSONArray().apply {
                    for (i in 0 until dates.length()) {
                        put(JSONObject().apply {
                            put("date", dates.getString(i))
                            put("min_c", minT.getDouble(i))
                            put("max_c", maxT.getDouble(i))
                            put("text", wmoText(codes.getInt(i), language))
                            put("precip_prob", precip.getInt(i))
                        })
                    }
                }
                JSONObject().put("now", now).put("days", days).put("hourly", hourlySeries(json, language)).toString()
            }
        }.also { traced(FORECAST_URL, startMs, it) }
    }

    /**
     * The additive hourly series: local `time`, UTC `epoch_ms` and the fields around an arrival
     * hour (`temp_c`, `precip_mm`, `precip_prob`, `weather_code`, `text`, `gust_ms`). Missing
     * arrays or per-hour nulls are left out instead of failing the forecast.
     */
    private fun hourlySeries(json: JSONObject, language: VoiceLanguage): JSONArray {
        val hourly = json.optJSONObject("hourly") ?: return JSONArray()
        val times = hourly.optJSONArray("time") ?: return JSONArray()
        // Without a finite response offset the local hours cannot be placed on a UTC timeline.
        val offsetSeconds = json.opt("utc_offset_seconds") as? Number ?: return JSONArray()
        if (!offsetSeconds.toDouble().isFinite()) return JSONArray()
        val offsetMs = try {
            Math.multiplyExact(offsetSeconds.toLong(), 1000L)
        } catch (_: ArithmeticException) {
            return JSONArray()
        }
        val temperatures = hourly.optJSONArray("temperature_2m")
        val precipitation = hourly.optJSONArray("precipitation")
        val probabilities = hourly.optJSONArray("precipitation_probability")
        val codes = hourly.optJSONArray("weather_code")
        val gusts = hourly.optJSONArray("wind_gusts_10m")
        val series = JSONArray()
        for (index in 0 until times.length()) {
            val time = times.optString(index)
            val epochMs = localHourEpochMs(time, offsetMs) ?: continue
            val entry = JSONObject()
            entry.put("time", time)
            entry.put("epoch_ms", epochMs)
            doubleAt(temperatures, index)?.let { entry.put("temp_c", it) }
            doubleAt(precipitation, index)?.let { entry.put("precip_mm", it) }
            intAt(probabilities, index)?.let { entry.put("precip_prob", it) }
            val code = intAt(codes, index)
            if (code != null) {
                entry.put("weather_code", code)
                entry.put("text", wmoText(code, language))
            }
            doubleAt(gusts, index)?.let { entry.put("gust_ms", it) }
            series.put(entry)
        }
        return series
    }

    /** UTC epoch of Open-Meteo's local `yyyy-MM-ddTHH:mm` hour, or null when unparseable. */
    private fun localHourEpochMs(time: String, offsetMs: Long): Long? = try {
        val localSeconds = LocalDateTime.parse(time).toEpochSecond(ZoneOffset.UTC)
        Math.subtractExact(Math.multiplyExact(localSeconds, 1000L), offsetMs)
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    private fun doubleAt(array: JSONArray?, index: Int): Double? {
        if (array == null || index >= array.length() || array.isNull(index)) return null
        return array.optDouble(index).takeIf { it.isFinite() }
    }

    private fun intAt(array: JSONArray?, index: Int): Int? {
        if (array == null || index >= array.length()) return null
        return (array.opt(index) as? Number)?.toInt()
    }

    /** Open-Meteo geocoding: first match for a free-text city name. */
    suspend fun geocode(
        city: String,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): Result<GeoPoint> = withContext(Dispatchers.IO) {
        val startMs = System.nanoTime() / NANOS_PER_MS
        runCatching {
            val url = GEOCODE_URL.toHttpUrl().newBuilder()
                .addQueryParameter("name", city)
                .addQueryParameter("count", "1")
                .addQueryParameter("language", language.code)
                .build()
            http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                    ?: throw IOException("empty body")
                val results = JSONObject(body).optJSONArray("results")
                if (results == null || results.length() == 0) throw UserError("city not found")
                val r = results.getJSONObject(0)
                // admin1 is intentionally dropped: the short name reads best over TTS.
                GeoPoint(r.getDouble("latitude"), r.getDouble("longitude"), r.optString("name"))
            }
        }.also { traced(GEOCODE_URL, startMs, it) }
    }

    /** The trace event of one call; "city not found" is an answer, not a server failure. */
    private suspend fun traced(url: String, startMs: Long, result: Result<*>) {
        val error = result.exceptionOrNull()?.takeUnless { it is UserError }
        Trace.call("weather", url.toHttpUrl().host, System.nanoTime() / NANOS_PER_MS - startMs, error)
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        private const val FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
        private const val GEOCODE_URL = "https://geocoding-api.open-meteo.com/v1/search"
        private const val HOURLY_VARIABLES =
            "temperature_2m,precipitation,precipitation_probability,weather_code,wind_gusts_10m"

        private val WMO_RU = mapOf(
            0 to "ясно",
            1 to "малооблачно",
            2 to "переменная облачность",
            3 to "пасмурно",
            45 to "туман",
            48 to "изморозь в тумане",
            51 to "лёгкая морось",
            53 to "умеренная морось",
            55 to "сильная морось",
            56 to "лёгкая ледяная морось",
            57 to "сильная ледяная морось",
            61 to "небольшой дождь",
            63 to "умеренный дождь",
            65 to "сильный дождь",
            66 to "лёгкий ледяной дождь",
            67 to "сильный ледяной дождь",
            71 to "небольшой снег",
            73 to "умеренный снег",
            75 to "сильный снег",
            77 to "снежная крупа",
            80 to "небольшие ливни",
            81 to "умеренные ливни",
            82 to "сильные ливни",
            85 to "небольшой снегопад",
            86 to "сильный снегопад",
            95 to "гроза",
            96 to "гроза с небольшим градом",
            99 to "гроза с сильным градом",
        )

        private val WMO_EN = mapOf(
            0 to "clear sky",
            1 to "mainly clear",
            2 to "partly cloudy",
            3 to "overcast",
            45 to "fog",
            48 to "depositing rime fog",
            51 to "light drizzle",
            53 to "moderate drizzle",
            55 to "dense drizzle",
            56 to "light freezing drizzle",
            57 to "dense freezing drizzle",
            61 to "slight rain",
            63 to "moderate rain",
            65 to "heavy rain",
            66 to "light freezing rain",
            67 to "heavy freezing rain",
            71 to "slight snow",
            73 to "moderate snow",
            75 to "heavy snow",
            77 to "snow grains",
            80 to "slight rain showers",
            81 to "moderate rain showers",
            82 to "violent rain showers",
            85 to "slight snow showers",
            86 to "heavy snow showers",
            95 to "thunderstorm",
            96 to "thunderstorm with slight hail",
            99 to "thunderstorm with heavy hail",
        )

        /** [code] is the Open-Meteo WMO weather_code. Unknown codes fall back to a generic label. */
        fun wmoToRussian(code: Int): String = WMO_RU[code] ?: "неизвестная погода"

        /** WMO weather_code label: Russian for RU, English otherwise so the LLM translates cleanly. */
        fun wmoText(code: Int, language: VoiceLanguage): String =
            if (language == VoiceLanguage.RU) wmoToRussian(code)
            else WMO_EN[code] ?: "unknown weather"
    }
}
