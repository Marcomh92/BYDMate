package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2 + Wave 5B + Wave 6A: the static prefix the model re-reads on every turn. Tool schemas stay compact
 * (<= 15 KB), vehicle_control uses structured properties without dumping 124 ids, create_automation
 * stays lazy behind get_automation_builder_guide, and schemas never mutate when rules change.
 */
class AgentSchemaPrefixTest {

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
    private val context = mockk<Context>(relaxed = true)

    private fun tools() = agentTools(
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
    ).also { it.ruleWatchScope = CoroutineScope(Dispatchers.Unconfined) }

    private fun function(schemas: JSONArray, name: String): JSONObject? =
        (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }

    @Test fun command_catalog_is_serialized_once() = runTest {
        coEvery { ruleDao.getEnabled() } returns emptyList()
        every { ruleDao.getAll() } returns MutableStateFlow(emptyList())
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"
        val t = tools()
        val schemas = t.schemas()
        assertTrue("schemas len ${schemas.toString().length} > 15000", schemas.toString().length <= 15_000)

        val vc = function(schemas, "vehicle_control")!!
        val vcProps = vc.getJSONObject("parameters").getJSONObject("properties")
        assertFalse("vehicle_control must not dump idsDoc()", vc.getString("description").contains("windows_open_all"))
        assertFalse(vcProps.optJSONObject("command")?.has("enum") == true)
        listOf("device", "target", "action", "value").forEach { prop ->
            assertTrue("vehicle_control missing structured property $prop", vcProps.has(prop))
        }

        val createAuto = function(schemas, "create_automation")!!
        // U4 guide-first wording grew the schema past the old 1,200 pin (measured 1,239);
        // the binding budget is the legacy total <= 15,000 asserted above.
        println("SCHEMA_BUDGET legacy chars=${schemas.toString().length} create_automation chars=${createAuto.toString().length}")
        assertTrue("create_automation len ${createAuto.toString().length} >= 1300", createAuto.toString().length < 1_300)
        val triggerParam = createAuto.getJSONObject("parameters").getJSONObject("properties")
            .optJSONObject("trigger")?.optJSONObject("properties")?.optJSONObject("param")
        assertFalse("create_automation must not dump 49-trigger enum", triggerParam?.has("enum") == true)
        assertNotNull(function(schemas, "get_automation_builder_guide"))
        assertNull(function(t.schemas(includeAutomationTools = false), "get_automation_builder_guide"))
    }

    @Test fun schemas_are_byte_stable_until_a_rule_changes() = runTest {
        val rules = MutableStateFlow(listOf(
            RuleEntity(id = 1, name = "Ночной режим", triggers = "[]", actions = "[]"),
        ))
        coEvery { ruleDao.getEnabled() } returns rules.value
        every { ruleDao.getAll() } returns rules
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"

        val t = tools()
        val first = t.schemas().toString()
        yield()
        assertEquals("two turns must send the exact same prefix", first, t.schemas().toString())

        rules.value = rules.value + RuleEntity(id = 2, name = "Прогрев", triggers = "[]", actions = "[]")
        yield()
        val third = t.schemas().toString()
        assertEquals("adding a rule must leave schemas byte-identical", first, third)
        assertFalse(third.contains("Прогрев"))
        assertFalse(third.contains("Ночной режим"))
    }

    @Test fun disabled_rules_stay_out_of_the_enum() = runTest {
        val rules = MutableStateFlow(listOf(
            RuleEntity(id = 1, name = "Включено", triggers = "[]", actions = "[]", enabled = true),
            RuleEntity(id = 2, name = "Выключено", triggers = "[]", actions = "[]", enabled = false),
        ))
        coEvery { ruleDao.getEnabled() } returns rules.value.filter { it.enabled }
        every { ruleDao.getAll() } returns rules
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"

        val t = tools()
        val initial = t.schemas().toString()
        yield()
        val nameProp = function(t.schemas(), "run_automation")!!
            .getJSONObject("parameters").getJSONObject("properties").getJSONObject("name")
        assertFalse("run_automation name must not carry dynamic enum", nameProp.has("enum"))

        rules.value = rules.value.map { it.copy(enabled = !it.enabled) }
        yield()
        assertEquals("toggling rules must keep schemas byte-identical", initial, t.schemas().toString())
    }

    // U2's central contract is all-English instructions: a stray Russian fragment in any core
    // schema description would slip past the per-description spot pins elsewhere. Serialized
    // schemas carry only names/descriptions/enums — no tool-result data, which stays Russian.
    @Test fun `core schemas carry no cyrillic instruction text`() {
        val live = agentToolSchemas(true).toString()
        assertFalse("Cyrillic leaked into core live schemas", CYRILLIC.containsMatchIn(live))
        val detached = agentToolSchemas(false).toString()
        assertFalse("Cyrillic leaked into core detached schemas", CYRILLIC.containsMatchIn(detached))
    }

    private companion object {
        val CYRILLIC = Regex("[\\u0400-\\u04FF]")
    }

    // W1/A1: the keyed web_search variant exposes exactly the six grounding params with the
    // client defaults/ranges; the keyless variant is the legacy minimal {query} schema.
    // search_lang is derived from the app voice language and never exposed to the model.
    @Test fun `keyed web_search schema exposes exactly six params with defaults and ranges`() {
        val fn = function(agentToolSchemas(true, braveWebSearch = true), "web_search")!!
        assertEquals(
            "Brave grounding search for facts, news and explanations: returns results with " +
                "extracted page content (title, url, snippets). Raise maximum_number_of_tokens " +
                "for deeper answers. Not for one named place (place_details when offered), " +
                "area/near-me search (brave_place_search), chargers (find_chargers) or " +
                "on-route places (find_on_route).",
            fn.getString("description"),
        )
        val params = fn.getJSONObject("parameters")
        val props = params.getJSONObject("properties")
        assertEquals(
            setOf("query", "count", "maximum_number_of_tokens", "freshness", "country", "spellcheck"),
            (0 until props.length()).map { props.names()!!.getString(it) }.toSet(),
        )
        assertEquals("string", props.getJSONObject("query").getString("type"))
        assertEquals("integer", props.getJSONObject("count").getString("type"))
        assertEquals("1..50, default 4", props.getJSONObject("count").getString("description"))
        assertEquals("integer", props.getJSONObject("maximum_number_of_tokens").getString("type"))
        assertEquals(
            "1024..8192, default 4096",
            props.getJSONObject("maximum_number_of_tokens").getString("description"),
        )
        assertEquals("string", props.getJSONObject("freshness").getString("type"))
        assertEquals(
            "pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD",
            props.getJSONObject("freshness").getString("description"),
        )
        assertEquals("string", props.getJSONObject("country").getString("type"))
        assertEquals("boolean", props.getJSONObject("spellcheck").getString("type"))
        assertFalse(props.has("search_lang"))
        assertEquals(
            listOf("query"),
            (0 until params.getJSONArray("required").length()).map { params.getJSONArray("required").getString(it) },
        )
        // No separate brave_web_search tool is advertised in either variant.
        assertNull(function(agentToolSchemas(true, braveWebSearch = true), "brave_web_search"))
        // The defaults in the schema mirror the client constants.
        assertEquals(4, BraveLlmContextOptions.DEFAULT_COUNT)
        assertEquals(50, BraveLlmContextOptions.MAX_COUNT)
        assertEquals(4096, BraveLlmContextOptions.DEFAULT_MAX_TOKENS)
        assertEquals(1024, BraveLlmContextOptions.MIN_TOKENS)
        assertEquals(8192, BraveLlmContextOptions.MAX_TOKENS)
    }

    @Test fun `keyless web_search schema stays the legacy minimal query schema`() {
        for (live in listOf(true, false)) {
            val fn = function(agentToolSchemas(live, braveWebSearch = false), "web_search")!!
            assertEquals(
                "General web search for facts, news and explanations; not for place lookups or " +
                    "navigation. Returns results only.",
                fn.getString("description"),
            )
            val params = fn.getJSONObject("parameters")
            val props = params.getJSONObject("properties")
            assertEquals(1, props.length())
            assertEquals("string", props.getJSONObject("query").getString("type"))
            assertEquals(
                listOf("query"),
                (0 until params.getJSONArray("required").length()).map {
                    params.getJSONArray("required").getString(it)
                },
            )
        }
        // The default (no brave flag) keeps legacy callers keyless.
        val byDefault = function(agentToolSchemas(true), "web_search")!!
        assertEquals(1, byDefault.getJSONObject("parameters").getJSONObject("properties").length())
    }

    // U5: remember_fact/forget_fact document the pinned slot values in the property
    // description, derived from the same enum the schema advertises — the two must never drift.
    @Test fun `memory slot descriptions match the advertised slot enum`() {
        val expectedSlots = DriverMemory.Slot.entries.map { it.key }
        assertEquals(listOf("name", "climate_pref", "seat_pref", "charge_pref", "nav_pref"), expectedSlots)
        for (tool in listOf("remember_fact", "forget_fact")) {
            val slot = function(agentToolSchemas(true), tool)!!
                .getJSONObject("parameters").getJSONObject("properties").getJSONObject("slot")
            assertEquals(
                "$tool slot description",
                if (tool == "remember_fact") "Pinned slot; updates by slot" else "Pinned slot",
                slot.getString("description"),
            )
            val enumValues = slot.getJSONArray("enum")
            assertEquals(
                "$tool slot enum must equal DriverMemory.Slot keys",
                expectedSlots,
                (0 until enumValues.length()).map { enumValues.getString(it) },
            )
        }
    }

    @Test fun `core schemas expose 35 live tools and 29 detached tools`() {
        val live = agentToolSchemas(true)
        val detached = agentToolSchemas(false)
        assertEquals(35, live.length())
        assertEquals(29, detached.length())
        val liveNames = (0 until live.length())
            .map { live.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
        val detachedNames = (0 until detached.length())
            .map { detached.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
        val withheld = setOf(
            "run_automation", "set_automation_enabled", "get_automation_builder_guide",
            "create_automation", "remember_fact", "forget_fact",
        )
        assertTrue(withheld.all { it in liveNames })
        assertTrue(withheld.none { it in detachedNames })
        assertEquals(liveNames - withheld, detachedNames)
        // The keyed web_search variant replaces the tool in place: counts are unchanged.
        assertEquals(35, agentToolSchemas(true, braveWebSearch = true).length())
        assertEquals(29, agentToolSchemas(false, braveWebSearch = true).length())
    }
}
