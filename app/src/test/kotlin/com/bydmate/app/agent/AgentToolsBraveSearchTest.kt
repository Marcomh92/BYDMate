package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `web_search` Brave-first chain: Brave `llm_context` when a key is set, failure-only
 * fallthrough to Exa then native search, and unchanged behavior without a Brave key.
 */
class AgentToolsBraveSearchTest {

    private val gate = mockk<VoiceGate>()
    private val battery = mockk<BatteryStateRepository>()
    private val range = mockk<RangeCalculator>()
    private val tripDao = mockk<TripDao>()
    private val chargeDao = mockk<ChargeDao>()
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
    private val ruleDao = mockk<RuleDao>()
    private val engine = mockk<AutomationEngine>()
    private val places = mockk<PlaceRepository>()
    private val weather = mockk<WeatherClient>()
    private val exa = mockk<ExaSearchClient>()
    private val openRouterClient = mockk<OpenRouterClient>()
    private val settingsRepository = mockk<SettingsRepository>()
    private val llmConnections = mockk<LlmConnectionResolver>()
    private val brave = mockk<BraveSearchClient>()

    private val context = mockk<Context>(relaxed = true)

    private fun tools(withBrave: Boolean = true) = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
        llmConnections = llmConnections,
    ).also { if (withBrave) it.injectBraveSearch(brave) }

    private fun keys(braveKey: String, exaKey: String = "") {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } returns braveKey
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns exaKey
    }

    private fun openRouterPrimary() {
        val conn = LlmConnection(
            LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", LlmConnectionResolver.OPENROUTER_BASE_URL, "or-key", "m",
        )
        coEvery { llmConnections.primary() } returns conn
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL, "or-key", "m", any(),
                match<JSONArray> { toolsArg ->
                    toolsArg.length() == 1 && toolsArg.getJSONObject(0).getString("type") == "openrouter:web_search"
                },
                any(),
            )
        } returns Result.success(JSONObject().put("content", "найдено"))
    }

    // Brave key set, client answers -> the exact Brave body, nothing else is spent.
    @Test fun `brave success short-circuits exa and native search`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        val braveBody = """{"results":[{"title":"T","url":"https://t.example","text":"s"}]}"""
        coEvery { brave.llmContext("brave-key", "погода") } returns Result.success(braveBody)
        val out = tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        assertEquals(braveBody, out)
        coVerify(exactly = 1) { brave.llmContext("brave-key", "погода") }
        coVerify(exactly = 0) { exa.search(any(), any()) }
        coVerify(exactly = 0) { openRouterClient.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // A stored key with surrounding whitespace is trimmed before the Brave call.
    @Test fun `whitespace-padded brave key is trimmed for the brave call`() = runTest {
        keys(braveKey = "  brave-key  ", exaKey = "exa-key")
        coEvery { brave.llmContext("brave-key", "погода") } returns Result.success("""{"results":[]}""")
        tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        coVerify(exactly = 1) { brave.llmContext("brave-key", "погода") }
    }

    // Brave empty 200 is a success: no fallthrough on an honest "nothing found".
    @Test fun `brave empty results do not fall through to exa`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any()) } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"q"}""")))
        assertEquals(0, out.getJSONArray("results").length())
        coVerify(exactly = 0) { exa.search(any(), any()) }
        coVerify(exactly = 0) { openRouterClient.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // Brave failure falls through to Exa when the Exa key is set.
    @Test fun `brave failure falls through to exa`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any()) } returns Result.failure(RuntimeException("HTTP 429"))
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}""")))
        assertTrue(out.has("results"))
        coVerify(exactly = 1) { exa.search("exa-key", "погода") }
    }

    // Brave + Exa failures reach the primary connection's native search.
    @Test fun `brave and exa failures fall back to native primary`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any()) } returns Result.failure(RuntimeException("HTTP 500"))
        coEvery { exa.search(any(), any()) } returns Result.failure(RuntimeException("HTTP 401"))
        openRouterPrimary()
        val out = tools().execute(AgentToolCall("1", "web_search", """{"query":"x"}"""))
        assertEquals("найдено", out)
    }

    // Whole chain down on a Google primary -> fixed error, never a raw message.
    @Test fun `brave and exa failures on google primary report the fixed error`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any()) } returns Result.failure(RuntimeException("boom"))
        coEvery { exa.search(any(), any()) } returns Result.failure(RuntimeException("HTTP 401"))
        val conn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE, "Google", LlmConnectionResolver.GOOGLE_BASE_URL, "g-key",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        coEvery { llmConnections.primary() } returns conn
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"x"}""")))
        assertEquals("поиск недоступен", out.getString("error"))
    }

    // No Brave key: the injected client is never consulted, Exa flow is unchanged.
    @Test fun `blank brave key skips brave and keeps the exa flow`() = runTest {
        keys(braveKey = "", exaKey = "exa-key")
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}""")))
        assertTrue(out.has("results"))
        coVerify(exactly = 0) { brave.llmContext(any(), any()) }
    }

    // Whitespace-only Brave key trims to blank: same as no key.
    @Test fun `whitespace brave key is treated as absent`() = runTest {
        keys(braveKey = "   ", exaKey = "exa-key")
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        coVerify(exactly = 0) { brave.llmContext(any(), any()) }
        coVerify(exactly = 1) { exa.search("exa-key", "погода") }
    }

    // Brave key set but no client injected: Exa is used, nothing crashes.
    @Test fun `brave key without an injected client falls back to exa`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools(withBrave = false).execute(AgentToolCall("1", "web_search", """{"query":"погода"}""")))
        assertTrue(out.has("results"))
        coVerify(exactly = 1) { exa.search("exa-key", "погода") }
    }

    // Blank query is rejected before any engine is spent, even with a Brave key.
    @Test fun `blank query reports missing query without spending any engine`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"  "}""")))
        assertEquals("не указан запрос", out.getString("error"))
        coVerify(exactly = 0) { brave.llmContext(any(), any()) }
        coVerify(exactly = 0) { exa.search(any(), any()) }
    }

    // A cancelled Brave call propagates instead of collapsing into a fallback.
    @Test fun `brave cancellation propagates out of web_search`() = runTest {
        keys(braveKey = "brave-key")
        coEvery { brave.llmContext(any(), any()) } throws CancellationException("stop")
        // Fail fast on regression: a swallowing implementation would hang here, not fail.
        withTimeout(10_000) {
            try {
                tools().execute(AgentToolCall("1", "web_search", """{"query":"q"}"""))
                assertTrue("expected CancellationException", false)
            } catch (e: CancellationException) {
                assertEquals("stop", e.message)
            }
        }
        coVerify(exactly = 0) { exa.search(any(), any()) }
    }
}
