package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.tools.ToolSelection
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Schema budget and provider-safety guard (plan Section 4.6, P1-T1):
 * the full tool set stays within 20,000 UTF-8 bytes, descriptions within 600 chars,
 * serialization is byte-stable, forbidden constructs never appear, and the automation
 * subset is pinned so a policy change is a deliberate, visible act.
 */
class AssistantSchemaBudgetTest {

    private fun definitionsJson(tools: List<com.bydmate.app.assistant.tools.Tool>): String {
        val array = JSONArray()
        for (tool in tools.sortedBy { it.name }) {
            array.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", JSONObject(tool.schema.json)),
            )
        }
        return array.toString()
    }

    @Test
    fun `full tool schema set fits the 20000 UTF-8 byte budget`() {
        val tools = realTools(FakePorts())
        val bytes = definitionsJson(tools).toByteArray(Charsets.UTF_8).size
        assertTrue("Schema set is $bytes bytes, budget is 20000", bytes <= MAX_SCHEMA_BYTES)
        assertTrue("Expected the 26 production tools, got ${tools.map { it.name }}", tools.size == 26)
    }

    @Test
    fun `every tool description fits 600 characters`() {
        val violations = realTools(FakePorts())
            .filter { it.description.length > MAX_DESCRIPTION_CHARS }
            .map { "${it.name} (${it.description.length})" }
        assertTrue("Descriptions over 600 chars: $violations", violations.isEmpty())
    }

    @Test
    fun `schema serialization is byte-stable within one build`() {
        val tools = realTools(FakePorts())
        for (tool in tools) {
            val first = tool.schema.json
            val second = tool.schema.json
            assertEquals("Schema of ${tool.name} changed between reads", first, second)
        }
        assertEquals(definitionsJson(tools), definitionsJson(tools))
    }

    @Test
    fun `schema serialization is byte-stable across registry builds`() {
        val first = definitionsJson(realTools(FakePorts()))
        val second = definitionsJson(realTools(FakePorts()))
        assertEquals(first, second)
    }

    @Test
    fun `no forbidden schema constructs appear in any tool schema`() {
        val violations = mutableListOf<String>()
        for (tool in realTools(FakePorts())) {
            collectViolations(tool.name, JSONObject(tool.schema.json), violations)
        }
        assertTrue("Forbidden constructs:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `parameterless tools emit an empty object schema`() {
        val byName = realTools(FakePorts()).associateBy { it.name }
        val expected = "{\"type\":\"object\",\"properties\":{}}"
        for (name in listOf("route_status", "close_card", "end_conversation")) {
            assertEquals("Schema of $name", expected, byName.getValue(name).schema.json)
        }
    }

    @Test
    fun `automation subset is pinned`() = runTest {
        val registry = ToolRegistry(realTools(FakePorts()).toSet())
        val offer = registry.offer(ToolSelection(ToolOrigin.AUTOMATION, cardsEnabled = true))
        val names = offer.tools.map { it.name }.toSet()
        assertEquals(EXPECTED_AUTOMATION_TOOLS, names)
    }

    @Test
    fun `card tools are hidden when cards are off`() = runTest {
        val registry = ToolRegistry(realTools(FakePorts()).toSet())
        val offer = registry.offer(ToolSelection(ToolOrigin.VOICE, cardsEnabled = false))
        val names = offer.tools.map { it.name }
        for (cardTool in listOf("show_card", "show_list", "show_info", "close_card")) {
            assertTrue("$cardTool must be hidden with cards off", cardTool !in names)
            assertTrue("$cardTool must not be offered", !offer.offers(cardTool))
        }
    }

    private fun collectViolations(path: String, node: Any?, violations: MutableList<String>) {
        when (node) {
            is JSONObject -> {
                if (node.optString("type") == "object" && !node.has("properties")) {
                    violations += "$path: free-form object without properties"
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key in FORBIDDEN_KEYS) violations += "$path: forbidden key \"$key\""
                    if (key == "type" && node.opt("type") == "null") {
                        violations += "$path: nullable type"
                    }
                    if (key == "type" && node.opt("type") is JSONArray) {
                        violations += "$path: type array (nullable union)"
                    }
                    collectViolations("$path.$key", node.opt(key), violations)
                }
            }
            is JSONArray -> {
                for (index in 0 until node.length()) {
                    collectViolations("$path[$index]", node.opt(index), violations)
                }
            }
            else -> Unit
        }
    }

    private companion object {
        const val MAX_SCHEMA_BYTES = 20_000
        const val MAX_DESCRIPTION_CHARS = 600

        val FORBIDDEN_KEYS = setOf("oneOf", "anyOf", "allOf", "additionalProperties", "nullable")

        /**
         * ALLOWED tools only (Sections 4.7/4.17/Appendix B): the P1 five plus the P3
         * vehicle/car-data/media/system/automation-list/help/session tools. A policy change
         * here must be reviewed against Section 4.17; dangerous vehicle commands and sentry-off
         * are refused inside the tools during automation turns even though the tools are offered.
         */
        val EXPECTED_AUTOMATION_TOOLS = setOf(
            "find_chargers",
            "get_weather",
            "navigate",
            "route_status",
            "travel_time",
            "vehicle_status",
            "vehicle_control",
            "car_data",
            "log_charge",
            "media",
            "system_control",
            "automations",
            "app_help",
            "end_conversation",
        )
    }
}
