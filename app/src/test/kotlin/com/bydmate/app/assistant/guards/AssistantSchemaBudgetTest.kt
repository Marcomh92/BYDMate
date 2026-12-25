package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.tools.ToolSelection
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Schema budget and provider-safety guard (plan Section 4.6, P1-T1; raised in P14-U2, Section
 * 4.10 item 8, ADR-022): the full 33-tool set stays within 26,000 UTF-8 bytes, descriptions
 * within 600 chars, serialization is byte-stable, forbidden constructs never appear, the
 * automation subset and the per-capability subsets are pinned so a policy or availability
 * change is a deliberate, visible act.
 *
 * Measured in P14-U2: 23,511 bytes for all 33 schemas before the wording changes and 23,536
 * bytes after finalizing the descriptions (the 26 v2 tools alone: 18,296 → 18,321 bytes).
 */
class AssistantSchemaBudgetTest {

    private fun definitionsJson(tools: List<Tool>): String {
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
    fun `full tool schema set fits the 26000 UTF-8 byte budget`() {
        val tools = allProductionTools()
        val bytes = definitionsJson(tools).toByteArray(Charsets.UTF_8).size
        assertTrue("Schema set is $bytes bytes, budget is 26000", bytes <= MAX_SCHEMA_BYTES)
        assertTrue("Expected the 33 production tools, got ${tools.map { it.name }}", tools.size == 33)
    }

    @Test
    fun `every tool description fits 600 characters`() {
        val violations = allProductionTools()
            .filter { it.description.length > MAX_DESCRIPTION_CHARS }
            .map { "${it.name} (${it.description.length})" }
        assertTrue("Descriptions over 600 chars: $violations", violations.isEmpty())
    }

    // No within-build read-twice test: ToolSchema.json is a stored val computed once at
    // construction, so comparing two reads (or definitionsJson against itself) cannot
    // fail. Determinism that can fail is pinned across registry builds below.

    @Test
    fun `schema serialization is byte-stable across registry builds`() {
        val first = definitionsJson(allProductionTools())
        val second = definitionsJson(allProductionTools())
        assertEquals(first, second)
    }

    @Test
    fun `no forbidden schema constructs appear in any tool schema`() {
        val violations = mutableListOf<String>()
        for (tool in allProductionTools()) {
            collectViolations(tool.name, JSONObject(tool.schema.json), violations)
        }
        assertTrue("Forbidden constructs:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `parameterless tools emit an empty object schema`() {
        val byName = allProductionTools().associateBy { it.name }
        val expected = "{\"type\":\"object\",\"properties\":{}}"
        for (name in listOf("route_status", "close_card", "end_conversation")) {
            assertEquals("Schema of $name", expected, byName.getValue(name).schema.json)
        }
    }

    @Test
    fun `automation subset is pinned`() = runTest {
        val registry = ToolRegistry(allProductionTools().toSet())
        val offer = registry.offer(ToolSelection(ToolOrigin.AUTOMATION, cardsEnabled = true))
        val names = offer.tools.map { it.name }.toSet()
        assertEquals(EXPECTED_AUTOMATION_TOOLS, names)

        registry.updateAvailability(CapabilityAvailability(calendar = true))
        val withCalendar = registry.offer(ToolSelection(ToolOrigin.AUTOMATION, cardsEnabled = true))
        assertEquals(EXPECTED_AUTOMATION_TOOLS + "calendar", withCalendar.tools.map { it.name }.toSet())
    }

    @Test
    fun `card tools are hidden when cards are off`() = runTest {
        val registry = ToolRegistry(allProductionTools().toSet())
        val offer = registry.offer(ToolSelection(ToolOrigin.VOICE, cardsEnabled = false))
        val names = offer.tools.map { it.name }
        for (cardTool in listOf("show_card", "show_list", "show_info", "close_card")) {
            assertTrue("$cardTool must be hidden with cards off", cardTool !in names)
            assertTrue("$cardTool must not be offered", !offer.offers(cardTool))
        }
    }

    @Test
    fun `per-capability voice subsets are pinned from the persisted snapshot`() = runTest {
        val registry = ToolRegistry(allProductionTools().toSet())
        val v2 = V2_TOOL_NAMES
        val noPhone = v2 + setOf("reminders", "confirm")

        registry.updateAvailability(CapabilityAvailability())
        assertEquals("no paired phone: 26 v2 tools plus reminders and confirm", noPhone, offeredVoice(registry))

        registry.updateAvailability(CapabilityAvailability(linkCalls = true))
        assertEquals("link call log adds call_history", noPhone + "call_history", offeredVoice(registry))

        registry.updateAvailability(CapabilityAvailability(pbapCalls = true))
        assertEquals("PBAP fallback alone adds call_history", noPhone + "call_history", offeredVoice(registry))

        registry.updateAvailability(CapabilityAvailability(calendar = true))
        assertEquals(
            "calendar adds calendar and calendar_change",
            noPhone + setOf("calendar", "calendar_change"),
            offeredVoice(registry),
        )

        registry.updateAvailability(CapabilityAvailability(messages = true))
        assertEquals(
            "messages adds messages and send_message",
            noPhone + setOf("messages", "send_message"),
            offeredVoice(registry),
        )

        registry.updateAvailability(CapabilityAvailability())
        assertEquals("reset to the no-phone snapshot", noPhone, offeredVoice(registry))

        registry.updateAvailability(CapabilityAvailability(calendar = true, messages = true, linkCalls = true))
        assertEquals("full v3 capabilities offer all 33 tools", ALL_TOOL_NAMES, offeredVoice(registry))
    }

    @Test
    fun `Hilt tool set equals the production tool names`() {
        // TST-12: the budget above measures `realTools(FakePorts())`; this pins that hand-
        // built list against the real Hilt `@IntoSet` providers in di/**, so a tool added
        // in production wiring (or dropped from the fake mirror) fails here instead of
        // silently escaping the 26,000-byte budget. Source scan, like the other guards:
        // every `@IntoSet` provider returning `: Tool` contributes its pass-through
        // parameter type (or its constructed type), mapped to the tool `name` literal
        // declared by that class in the assistant tree.
        val hiltNames = hiltToolNames()
        assertEquals("Expected the 33 Hilt-bound tools, got $hiltNames", 33, hiltNames.size)
        assertEquals(
            "Hilt @IntoSet tool names diverged from realTools(FakePorts())",
            allProductionTools().map { it.name }.toSet(),
            hiltNames,
        )
    }

    private fun sourceRoot(): File =
        listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from user.dir=${System.getProperty("user.dir")}")

    private fun kotlinFilesUnder(relativeDir: String): List<File> {
        val dir = File(sourceRoot(), relativeDir)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown().filter { file -> file.isFile && file.extension == "kt" }.sortedBy { it.path }.toList()
    }

    /** Tool class bound by each `@IntoSet ... : Tool` provider in the di package, pass-through or constructed. */
    private fun hiltToolClasses(): List<String> {
        val funSignature = Regex("""fun\s+\w+\s*\(([^)]*)\)\s*:\s*([A-Za-z]+)""")
        val classes = mutableListOf<String>()
        for (file in kotlinFilesUnder("di")) {
            val chunks = file.readText(Charsets.UTF_8).split("@IntoSet").drop(1)
            for (chunk in chunks) {
                val signature = funSignature.find(chunk)
                if (signature == null || signature.groupValues[2] != "Tool") continue
                val fromParams = Regex("""\b(\w+Tool)\b""").find(signature.groupValues[1])?.groupValues?.get(1)
                // The constructed type only: the provider's own name (provideShowCardTool) also
                // ends in "Tool" and is followed by "(", so an unanchored body scan would capture
                // it instead of the ShowCardTool(...) construction in the return expression.
                val fromBody = (Regex("""=\s*(\w+Tool)\s*\(""").find(chunk)
                    ?: Regex("""return\s+(\w+Tool)\s*\(""").find(chunk))?.groupValues?.get(1)
                val toolClass = fromParams ?: fromBody
                assertTrue("No *Tool class found for @IntoSet provider in ${file.path}", toolClass != null)
                classes += toolClass!!
            }
        }
        return classes
    }

    /** Tool `name` literal per tool class, from the last class declaration before each literal. */
    private fun toolNameByClass(): Map<String, String> {
        val classDecl = Regex("""\bclass\s+(\w+)""")
        val nameLiteral = Regex("""override val name(?:: String)?\s*=\s*"([^"]+)"""")
        val names = mutableMapOf<String, String>()
        for (file in kotlinFilesUnder("assistant")) {
            val text = file.readText(Charsets.UTF_8)
            val declarations = classDecl.findAll(text).map { it.range.first to it.groupValues[1] }.toList()
            for (literal in nameLiteral.findAll(text)) {
                val owner = declarations.lastOrNull { it.first < literal.range.first }?.second ?: continue
                names[owner] = literal.groupValues[1]
            }
        }
        return names
    }

    private fun hiltToolNames(): Set<String> {
        val byClass = toolNameByClass()
        val classes = hiltToolClasses()
        assertTrue("Hilt tool scan looks vacuous, classes=$classes", classes.size >= 30)
        return classes.map { toolClass ->
            byClass[toolClass] ?: error("No tool name literal found for Hilt-bound class $toolClass")
        }.toSet()
    }

    private suspend fun offeredVoice(registry: ToolRegistry): Set<String> =
        registry.offer(ToolSelection(ToolOrigin.VOICE, cardsEnabled = true)).tools.map { it.name }.toSet()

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
        const val MAX_SCHEMA_BYTES = 26_000
        const val MAX_DESCRIPTION_CHARS = 600

        val FORBIDDEN_KEYS = setOf("oneOf", "anyOf", "allOf", "additionalProperties", "nullable")

        /** The seven v3 production tool names (Section 4.11, Appendix A). */
        val V3_TOOL_NAMES = setOf(
            "calendar", "calendar_change", "reminders", "messages", "send_message", "call_history", "confirm",
        )

        /** The full 33 production tool names ([allProductionTools]). */
        val ALL_TOOL_NAMES: Set<String> by lazy { allProductionTools().map { it.name }.toSet() }

        /** The 26 v2 production tool names: the full set minus the seven v3 tools. */
        val V2_TOOL_NAMES: Set<String> by lazy { ALL_TOOL_NAMES - V3_TOOL_NAMES }

        /**
         * ALLOWED tools only (Sections 4.7/4.17/Appendix B; Section 4.10 item 11): the P1 five
         * plus the P3 vehicle/car-data/media/system/automation-list/help/session tools, and the
         * car-local `reminders` tool (always offered, its create/cancel actions denied per action
         * in the executor). `calendar` joins only when the persisted calendar capability offers
         * it (asserted separately). A policy change here must be reviewed against Section 4.17;
         * dangerous vehicle commands and sentry-off are refused inside the tools during
         * automation turns even though the tools are offered.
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
            "reminders",
        )
    }
}

/**
 * The full 33 production tools (Section 4.10 item 8): [realTools] now mirrors all 33 —
 * the 26 v2 tools plus the seven v3 tools over working fakes (P14-U3B) — so this is a
 * straight pass-through with exactly 33 unique names.
 */
internal fun allProductionTools(): List<Tool> = realTools(FakePorts())
