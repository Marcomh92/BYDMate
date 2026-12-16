package com.bydmate.app.agent

import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `get_weather` card side-channel: a successful tool call emits an
 * [AssistantCard.Weather] through the injected presenter while the returned
 * tool JSON stays byte-identical to the no-presenter result. Emission is
 * suppressed on automation-origin turns and contained on presenter failure,
 * so the LLM-visible string can never change because of a card.
 */
class CardEmissionWeatherTest {

    private val weather = mockk<WeatherClient>()
    private val places = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() }
    private val presenter = FakeCardPresenter()
    private val gate = CardEmissionGate()

    @Before
    fun setUp() {
        presenter.reset()
        gate.endTurn()
    }

    private fun tools(withCards: Boolean = true): AgentTools {
        val t = agentTools(placeRepository = places, weatherClient = weather)
        if (withCards) t.injectCardEmission(presenter, gate)
        return t
    }

    private fun call(city: String?) =
        AgentToolCall("1", "get_weather", if (city == null) "{}" else """{"city":"$city"}""")

    private fun stubCityPath() {
        coEvery { weather.geocode("Сочи") } returns
            Result.success(WeatherClient.GeoPoint(43.5855, 39.7231, "Сочи"))
        coEvery { weather.forecast(43.5855, 39.7231) } returns Result.success(FORECAST_JSON)
    }

    @Test fun `success emits a weather card and leaves the tool JSON byte-identical`() = runTest {
        stubCityPath()

        val baseline = tools(withCards = false).execute(call("Сочи"))
        val emitted = tools().execute(call("Сочи"))

        assertEquals(baseline, emitted)
        assertEquals("Сочи", JSONObject(emitted).getString("location"))
        val card = presenter.shown.single() as AssistantCard.Weather
        assertEquals("Сочи", card.location)
        assertEquals(21, card.tempC)
        assertEquals(19, card.feelsC)
        assertEquals("Ясно", card.summary)
        assertEquals(3, card.windMs)
        assertEquals(40, card.humidityPct)
        assertEquals(1, card.days.size)
        assertEquals("2026-12-15", card.days[0].date)
    }

    @Test fun `suppressed turn emits no card but keeps the JSON`() = runTest {
        stubCityPath()
        gate.beginTurn(userPresent = false)

        val result = tools().execute(call("Сочи"))

        assertTrue(presenter.shown.isEmpty())
        assertEquals("Сочи", JSONObject(result).getString("location"))
        assertEquals(21.4, JSONObject(result).getJSONObject("now").getDouble("temp_c"), 0.0)
    }

    @Test fun `no presenter injected returns the JSON without a card`() = runTest {
        stubCityPath()

        val result = tools(withCards = false).execute(call("Сочи"))

        assertEquals("Сочи", JSONObject(result).getString("location"))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `throwing presenter leaves the tool JSON byte-identical`() = runTest {
        stubCityPath()
        val baseline = tools(withCards = false).execute(call("Сочи"))
        presenter.showThrows = RuntimeException("overlay dead")

        val result = tools().execute(call("Сочи"))

        assertEquals(baseline, result)
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `unavailable presenter skips show and keeps the JSON`() = runTest {
        stubCityPath()
        val baseline = tools(withCards = false).execute(call("Сочи"))
        presenter.available = false

        val result = tools().execute(call("Сочи"))

        assertEquals(baseline, result)
        assertEquals(0, presenter.showCalls)
    }

    @Test fun `throwing isAvailable leaves the tool JSON byte-identical`() = runTest {
        stubCityPath()
        val baseline = tools(withCards = false).execute(call("Сочи"))
        presenter.availableThrows = RuntimeException("permission check dead")

        val result = tools().execute(call("Сочи"))

        assertEquals(baseline, result)
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `weather failure returns error JSON and emits no card`() = runTest {
        coEvery { weather.geocode("Атлантида") } returns Result.failure(RuntimeException("HTTP 500"))

        val out = JSONObject(tools().execute(call("Атлантида")))

        assertEquals("погода недоступна", out.getString("error"))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `gps path without a saved place returns the forecast verbatim with a location-less card`() = runTest {
        val t = tools()
        t.locationProvider = { 55.7512 to 37.6184 }
        coEvery { weather.forecast(55.7512, 37.6184) } returns Result.success(FORECAST_JSON)

        val result = t.execute(call(null))

        assertEquals(FORECAST_JSON, result)
        val card = presenter.shown.single() as AssistantCard.Weather
        assertNull(card.location)
        assertEquals(21, card.tempC)
    }

    @Test fun `forecast without conditions emits no card but returns intact`() = runTest {
        val t = tools()
        t.locationProvider = { 55.7512 to 37.6184 }
        coEvery { weather.forecast(55.7512, 37.6184) } returns Result.success("""{"days":[]}""")

        val result = t.execute(call(null))

        assertEquals("""{"days":[]}""", result)
        assertTrue(presenter.shown.isEmpty())
    }

    private companion object {
        const val FORECAST_JSON =
            """{"now":{"temp_c":21.4,"feels_c":19.2,"text":"Ясно","wind_ms":3.0,"humidity":40},""" +
            """"days":[{"date":"2026-12-15","min_c":18.0,"max_c":23.0,"text":"Ясно","precip_prob":10}]}"""
    }
}

/*
 * Logic Verified: get_weather success emits AssistantCard.Weather with the resolved location
 * and rounded fields while the tool JSON stays byte-identical to the no-presenter result;
 * automation-suppressed gate, missing/throwing/unavailable presenter, tool failure, GPS path
 * without a saved place, and condition-less forecasts all leave the JSON intact and emit
 * nothing (or a location-less card on the GPS path).
 * Bugs Documented: none (no production defect found).
 * Fakes Updated: none (reuses agent/cards FakeCardPresenter; no shared doubles touched).
 * Review Status: not yet reviewed.
 */
