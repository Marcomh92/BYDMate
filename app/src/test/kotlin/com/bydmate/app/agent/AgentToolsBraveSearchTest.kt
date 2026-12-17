package com.bydmate.app.agent

import android.content.Context
import android.content.SharedPreferences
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
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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
        coEvery { brave.llmContext("brave-key", "погода", any()) } returns Result.success(braveBody)
        val out = tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        assertEquals(braveBody, out)
        coVerify(exactly = 1) { brave.llmContext("brave-key", "погода", any()) }
        coVerify(exactly = 0) { exa.search(any(), any()) }
        coVerify(exactly = 0) { openRouterClient.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // A stored key with surrounding whitespace is trimmed before the Brave call.
    @Test fun `whitespace-padded brave key is trimmed for the brave call`() = runTest {
        keys(braveKey = "  brave-key  ", exaKey = "exa-key")
        coEvery { brave.llmContext("brave-key", "погода", any()) } returns Result.success("""{"results":[]}""")
        tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        coVerify(exactly = 1) { brave.llmContext("brave-key", "погода", any()) }
    }

    // Brave empty 200 is a success: no fallthrough on an honest "nothing found".
    @Test fun `brave empty results do not fall through to exa`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any(), any()) } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"q"}""")))
        assertEquals(0, out.getJSONArray("results").length())
        coVerify(exactly = 0) { exa.search(any(), any()) }
        coVerify(exactly = 0) { openRouterClient.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // Brave failure falls through to Exa when the Exa key is set.
    @Test fun `brave failure falls through to exa`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any(), any()) } returns Result.failure(RuntimeException("HTTP 429"))
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}""")))
        assertTrue(out.has("results"))
        coVerify(exactly = 1) { exa.search("exa-key", "погода") }
    }

    // Brave + Exa failures reach the primary connection's native search.
    @Test fun `brave and exa failures fall back to native primary`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any(), any()) } returns Result.failure(RuntimeException("HTTP 500"))
        coEvery { exa.search(any(), any()) } returns Result.failure(RuntimeException("HTTP 401"))
        openRouterPrimary()
        val out = tools().execute(AgentToolCall("1", "web_search", """{"query":"x"}"""))
        assertEquals("найдено", out)
    }

    // Whole chain down on a Google primary -> fixed error, never a raw message.
    @Test fun `brave and exa failures on google primary report the fixed error`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        coEvery { brave.llmContext(any(), any(), any()) } returns Result.failure(RuntimeException("boom"))
        coEvery { exa.search(any(), any()) } returns Result.failure(RuntimeException("HTTP 401"))
        val conn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE, "Google", LlmConnectionResolver.GOOGLE_BASE_URL, "g-key",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        coEvery { llmConnections.primary() } returns conn
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"x"}""")))
        assertEquals("search unavailable", out.getString("error"))
    }

    // No Brave key: the injected client is never consulted, Exa flow is unchanged.
    @Test fun `blank brave key skips brave and keeps the exa flow`() = runTest {
        keys(braveKey = "", exaKey = "exa-key")
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        val out = JSONObject(tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}""")))
        assertTrue(out.has("results"))
        coVerify(exactly = 0) { brave.llmContext(any(), any(), any()) }
    }

    // Whitespace-only Brave key trims to blank: same as no key.
    @Test fun `whitespace brave key is treated as absent`() = runTest {
        keys(braveKey = "   ", exaKey = "exa-key")
        coEvery { exa.search("exa-key", "погода") } returns Result.success("""{"results":[]}""")
        tools().execute(AgentToolCall("1", "web_search", """{"query":"погода"}"""))
        coVerify(exactly = 0) { brave.llmContext(any(), any(), any()) }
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
        assertEquals("query not specified", out.getString("error"))
        coVerify(exactly = 0) { brave.llmContext(any(), any(), any()) }
        coVerify(exactly = 0) { exa.search(any(), any()) }
    }

    /** Point the app voice language at [code] so `search_lang` derivation is observable. */
    private fun voiceLanguage(code: String) {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(VoiceLanguage.PREF_KEY, null) } returns code
        every { context.getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
    }

    private fun webSearchFunction(schemas: JSONArray): JSONObject =
        (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == "web_search" }

    // Keyed call args reach the grounding client; search_lang comes from the app voice
    // language, never from a model-supplied argument.
    @Test fun `keyed web_search args are forwarded and search_lang follows the app voice language`() = runTest {
        keys(braveKey = "brave-key", exaKey = "exa-key")
        voiceLanguage("en")
        val opts = slot<BraveLlmContextOptions>()
        coEvery { brave.llmContext("brave-key", "погода", capture(opts)) } returns Result.success("""{"results":[]}""")
        tools().execute(
            AgentToolCall(
                "1",
                "web_search",
                """{"query":"погода","count":7,"maximum_number_of_tokens":2048,"freshness":"pw",""" +
                    """"country":"RU","spellcheck":false,"search_lang":"fr"}""",
            ),
        )
        val o = opts.captured
        assertEquals(7, o.count)
        assertEquals(2048, o.maximumNumberOfTokens)
        assertEquals("pw", o.freshness)
        assertEquals("RU", o.country)
        assertEquals(false, o.spellcheck)
        assertEquals("en: app voice language wins over the model-supplied search_lang", "en", o.searchLang)
        coVerify(exactly = 0) { exa.search(any(), any()) }
    }

    // Every voice language's Brave `search_lang` behaviour, pinned against an explicit
    // expectation map (never derived from production): kk/uz are outside Brave's allowlist and
    // must omit search_lang from the keyed llm_context request (the client then sends no
    // search_lang param); the other 10 codes pass through. The shared allowlist constant
    // itself is pinned to the same explicit members, so dropping a code from it fails here
    // even before the behavioural loop. Other option mapping must not change.
    @Test fun `unsupported voice language omits search_lang while allowlisted codes pass`() = runTest {
        keys(braveKey = "brave-key")
        val opts = slot<BraveLlmContextOptions>()
        coEvery { brave.llmContext(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        val expectedByCode: Map<String, String?> = mapOf(
            "ru" to "ru", "en" to "en", "es" to "es", "pl" to "pl", "ro" to "ro",
            "uk" to "uk", "ar" to "ar", "de" to "de", "tr" to "tr", "nl" to "nl",
            "kk" to null, "uz" to null,
        )
        assertEquals(
            "shared allowlist members (explicit, not derived from production)",
            setOf("ar", "de", "en", "es", "nl", "pl", "ro", "ru", "tr", "uk"),
            BRAVE_SEARCH_LANGS,
        )
        assertEquals(
            "every VoiceLanguage entry must have an explicit expectation above",
            expectedByCode.keys,
            VoiceLanguage.entries.map { it.code }.toSet(),
        )
        var braveCalls = 0
        for (entry in VoiceLanguage.entries) {
            val code = entry.code
            voiceLanguage(code)
            tools().execute(AgentToolCall("1", "web_search", """{"query":"q","count":7,"country":"RU"}"""))
            // A fresh Brave call per code: without this cumulative count, a skipped call on a
            // later code would silently re-assert the previous iteration's slot capture.
            braveCalls++
            coVerify(exactly = braveCalls) { brave.llmContext(any(), any(), any()) }
            val o = opts.captured
            assertEquals("'$code': search_lang expectation", expectedByCode[code], o.searchLang)
            assertEquals("'$code': other options must be unaffected", 7, o.count)
            assertEquals("'$code': other options must be unaffected", "RU", o.country)
        }
    }

    // Missing/invalid keyed args fall back to the schema defaults; blank strings and a
    // non-boolean spellcheck are treated as absent rather than coerced.
    @Test fun `invalid keyed web_search args fall back to defaults`() = runTest {
        keys(braveKey = "brave-key")
        voiceLanguage("ru")
        val opts = slot<BraveLlmContextOptions>()
        coEvery { brave.llmContext(any(), any(), capture(opts)) } returns Result.success("""{"results":[]}""")
        tools().execute(AgentToolCall("1", "web_search", """{"query":"q"}"""))
        var o = opts.captured
        assertEquals(BraveLlmContextOptions.DEFAULT_COUNT, o.count)
        assertEquals(BraveLlmContextOptions.DEFAULT_MAX_TOKENS, o.maximumNumberOfTokens)
        assertNull(o.freshness)
        assertNull(o.country)
        assertNull(o.spellcheck)
        assertEquals("ru", o.searchLang)

        tools().execute(
            AgentToolCall(
                "1",
                "web_search",
                """{"query":"q","freshness":"  ","country":" ","spellcheck":"yes"}""",
            ),
        )
        o = opts.captured
        assertNull(o.freshness)
        assertNull(o.country)
        assertNull(o.spellcheck)

        // The strict boolean helper also accepts the string forms "true"/"false", while a
        // non-string/non-boolean shape (a number here) is treated as absent, not coerced.
        tools().execute(
            AgentToolCall("1", "web_search", """{"query":"q","spellcheck":"false"}"""),
        )
        assertEquals(false, opts.captured.spellcheck)
        tools().execute(
            AgentToolCall("1", "web_search", """{"query":"q","spellcheck":"true"}"""),
        )
        assertEquals(true, opts.captured.spellcheck)
        tools().execute(
            AgentToolCall("1", "web_search", """{"query":"q","spellcheck":1}"""),
        )
        assertNull(opts.captured.spellcheck)
    }

    // The live schema follows the key: keyed exposes the six grounding params, keyless
    // stays the legacy minimal {query} schema.
    @Test fun `live web_search schema switches between six-param keyed and minimal keyless`() = runTest {
        keys(braveKey = "brave-key")
        val keyed = webSearchFunction(tools().schemas())
        val keyedProps = keyed.getJSONObject("parameters").getJSONObject("properties")
        assertEquals(
            setOf("query", "count", "maximum_number_of_tokens", "freshness", "country", "spellcheck"),
            (0 until keyedProps.length()).map { keyedProps.names()!!.getString(it) }.toSet(),
        )
        assertFalse("search_lang is derived internally, never exposed to the model", keyedProps.has("search_lang"))

        keys(braveKey = "")
        val keyless = webSearchFunction(tools().schemas())
        val keylessProps = keyless.getJSONObject("parameters").getJSONObject("properties")
        assertEquals(1, keylessProps.length())
        assertEquals("string", keylessProps.getJSONObject("query").getString("type"))
        assertEquals(
            "General web search for facts, news and explanations; not for place lookups or navigation. Returns results only.",
            keyless.getString("description"),
        )
    }

    // A cancelled Brave call propagates instead of collapsing into a fallback.
    @Test fun `brave cancellation propagates out of web_search`() = runTest {
        keys(braveKey = "brave-key")
        coEvery { brave.llmContext(any(), any(), any()) } throws CancellationException("stop")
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
