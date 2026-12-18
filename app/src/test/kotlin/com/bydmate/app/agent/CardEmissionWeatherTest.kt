package com.bydmate.app.agent

import com.bydmate.app.agent.cards.testCardEmissionGate

import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardSurfaceHints
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * `get_weather` card side-channel (U2 surface contract): with a gate present and
 * cards allowed, the returned JSON gains additive `surface`/`hint` fields that
 * honestly report the disposition (shown/deferred/queued/failed/unavailable,
 * deferred while a speech hold keeps the card off screen until TTS starts); with no
 * gate or on an automation-origin turn the forecast JSON is returned raw.
 * Presenter failures never throw into the tool result.
 */
class CardEmissionWeatherTest {

    private val weather = mockk<WeatherClient>()
    private val places = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() }
    private val presenter = FakeCardPresenter()
    private val gate = testCardEmissionGate()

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

    @Test fun `success emits a weather card and reports surface shown with the forecast intact`() = runTest {
        stubCityPath()

        val emitted = tools().execute(call("Сочи"))
        val json = JSONObject(emitted)

        assertEquals("shown", json.getString("surface"))
        assertEquals(
            "The weather card is on screen; use only the forecast data in this result.",
            json.getString("hint"),
        )
        assertEquals("Сочи", json.getString("location"))
        assertEquals(21.4, json.getJSONObject("now").getDouble("temp_c"), 0.0)
        assertEquals(1, json.getJSONArray("days").length())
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
        assertTrue(
            "automation turn must return the raw forecast JSON with no surface/hint",
            !JSONObject(result).has("surface") && !JSONObject(result).has("hint"),
        )
    }

    @Test fun `no presenter injected returns the JSON without a card`() = runTest {
        stubCityPath()

        val result = tools(withCards = false).execute(call("Сочи"))

        assertEquals("Сочи", JSONObject(result).getString("location"))
        assertTrue("no gate means raw forecast JSON", !JSONObject(result).has("surface"))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `throwing presenter reports surface failed and keeps the forecast`() = runTest {
        stubCityPath()
        presenter.showThrows = RuntimeException("overlay dead")

        val result = JSONObject(tools().execute(call("Сочи")))

        assertEquals("failed", result.getString("surface"))
        assertEquals(
            "The card could not be shown; do not say it is on screen.",
            result.getString("hint"),
        )
        assertEquals("Сочи", result.getString("location"))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `unavailable presenter skips show and reports surface unavailable`() = runTest {
        stubCityPath()
        presenter.available = false

        val result = JSONObject(tools().execute(call("Сочи")))

        assertEquals("unavailable", result.getString("surface"))
        assertEquals("Screen unavailable: no card is on screen.", result.getString("hint"))
        assertEquals(0, presenter.showCalls)
    }

    @Test fun `throwing isAvailable reports surface unavailable and keeps the forecast`() = runTest {
        stubCityPath()
        presenter.availableThrows = RuntimeException("permission check dead")

        val result = JSONObject(tools().execute(call("Сочи")))

        assertEquals("unavailable", result.getString("surface"))
        assertEquals(21.4, result.getJSONObject("now").getDouble("temp_c"), 0.0)
        assertTrue(presenter.shown.isEmpty())
    }

    // L1.6: behind a choice foreground the weather card queues — the result says so
    // honestly (surface=queued + queued hint), nothing is shown, forecast stays intact.
    @Test fun `blocked surface queues the card and reports surface queued`() = runTest {
        stubCityPath()
        val lease = com.bydmate.app.agent.SessionSurfaceLease(
            com.bydmate.app.agent.choice.ChoiceClock { 0L })
        val arbiter = com.bydmate.app.agent.cards.testCardSurfaceArbiter(lease)
        val queuedGate = testCardEmissionGate(arbiter)
        val t = agentTools(placeRepository = places, weatherClient = weather)
            .also { it.injectCardEmission(presenter, queuedGate) }
        arbiter.beginChoicePresentation("c-queued")

        val result = JSONObject(t.execute(call("Сочи")))

        assertEquals("queued", result.getString("surface"))
        assertEquals(
            "The card is queued and will appear after the driver answers the current list; " +
                "do not say it is on screen and do not ask a second question now.",
            result.getString("hint"),
        )
        assertEquals("Сочи", result.getString("location"))
        assertEquals(21.4, result.getJSONObject("now").getDouble("temp_c"), 0.0)
        assertTrue("the card waits behind the choice foreground", presenter.shown.isEmpty())
    }

    // U4: during a speech hold the weather card is deferred — the result says so honestly
    // (surface=deferred + deferred hint), nothing is shown yet, the forecast stays intact.
    @Test fun `held weather card reports surface deferred`() = runTest {
        stubCityPath()
        val heldGate = testCardEmissionGate()
        val dispatched = mutableListOf<() -> Unit>()
        val hold = heldGate.beginSpeechHold { dispatched += it }
        val t = agentTools(placeRepository = places, weatherClient = weather)
            .also { it.injectCardEmission(presenter, heldGate) }

        val result = JSONObject(t.execute(call("Сочи")))

        assertEquals("deferred", result.getString("surface"))
        assertEquals(
            CardSurfaceHints.DEFERRED,
            result.getString("hint"),
        )
        assertEquals("Сочи", result.getString("location"))
        assertEquals(21.4, result.getJSONObject("now").getDouble("temp_c"), 0.0)
        assertTrue("the card is held for speech start", presenter.shown.isEmpty())

        hold.onSpeechStarted()
        dispatched.forEach { it() }
        assertEquals(1, presenter.shown.size)
    }

    // L1.6: a forecast that is not JSON at all cannot even be re-serialized with the
    // surface fields — the raw forecast string comes back untouched (no card, no throw).
    @Test fun `unparseable forecast returns the raw result without surface fields`() = runTest {
        val t = tools()
        t.locationProvider = { 55.7512 to 37.6184 }
        coEvery { weather.forecast(55.7512, 37.6184) } returns Result.success("not json at all")

        val result = t.execute(call(null))

        assertEquals("not json at all", result)
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `weather failure returns error JSON and emits no card`() = runTest {
        coEvery { weather.geocode("Атлантида") } returns Result.failure(RuntimeException("HTTP 500"))

        val out = JSONObject(tools().execute(call("Атлантида")))

        assertEquals("weather unavailable", out.getString("error"))
        assertTrue(presenter.shown.isEmpty())
    }

    @Test fun `gps path without a saved place returns the forecast with surface shown and a location-less card`() = runTest {
        val t = tools()
        t.locationProvider = { 55.7512 to 37.6184 }
        coEvery { weather.forecast(55.7512, 37.6184) } returns Result.success(FORECAST_JSON)

        val result = t.execute(call(null))
        val json = JSONObject(result)

        assertEquals("shown", json.getString("surface"))
        assertEquals(21.4, json.getJSONObject("now").getDouble("temp_c"), 0.0)
        val card = presenter.shown.single() as AssistantCard.Weather
        assertNull(card.location)
        assertEquals(21, card.tempC)
    }

    @Test fun `forecast without conditions emits no card and reports surface failed`() = runTest {
        val t = tools()
        t.locationProvider = { 55.7512 to 37.6184 }
        coEvery { weather.forecast(55.7512, 37.6184) } returns Result.success("""{"days":[]}""")

        val result = JSONObject(t.execute(call(null)))

        // Card construction returns null for a condition-less forecast: honest failed.
        assertEquals("failed", result.getString("surface"))
        assertEquals(
            "The card could not be shown; do not say it is on screen.",
            result.getString("hint"),
        )
        assertEquals(0, result.getJSONArray("days").length())
        assertTrue(presenter.shown.isEmpty())
    }

    private companion object {
        const val FORECAST_JSON =
            """{"now":{"temp_c":21.4,"feels_c":19.2,"text":"Ясно","wind_ms":3.0,"humidity":40},""" +
            """"days":[{"date":"2026-12-15","min_c":18.0,"max_c":23.0,"text":"Ясно","precip_prob":10}]}"""
    }
}

/*
 * Logic Verified: get_weather with a gate present emits AssistantCard.Weather (gate
 * eligibility + tool/kind match permitting) and adds surface/hint fields reporting the
 * honest disposition — shown, deferred (held for speech start, forecast intact, shown
 * on release), queued (behind a choice foreground), failed (throwing
 * presenter, condition-less forecast) or unavailable (unavailable/throwing presenter).
 * The forecast data itself is preserved in every case. With no gate or on an
 * automation-suppressed turn the raw forecast JSON is returned with no surface fields.
 * An unparseable forecast comes back as the raw string untouched. Presenter failures
 * never throw into the tool result.
 * Bugs Documented: none (no production defect found).
 * Fakes Updated: none (reuses agent/cards FakeCardPresenter; no shared doubles touched).
 * Review Status: not yet reviewed.
 */
