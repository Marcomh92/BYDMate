package com.bydmate.app.agent

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.choice.ChoiceToolContributor
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentFeatureToolsTest {

    @Test
    fun `schemas follow contributor key order`() {
        val tools = AgentFeatureTools(
            setOf(
                fake(key = "zebra", schemaNames = listOf("tool_z")),
                fake(key = "apple", schemaNames = listOf("tool_a")),
                fake(key = "middle", schemaNames = listOf("tool_m")),
            ),
        )

        assertEquals(listOf("tool_a", "tool_m", "tool_z"), schemaNames(tools.schemas()))
    }

    @Test
    fun `schemas are identical for registries built in opposite orders`() {
        val packs = listOf(
            fake(key = "zebra", schemaNames = listOf("tool_z")),
            fake(key = "apple", schemaNames = listOf("tool_a")),
            fake(key = "middle", schemaNames = listOf("tool_m")),
        )
        val forward = AgentFeatureTools(LinkedHashSet(packs))
        val reverse = AgentFeatureTools(LinkedHashSet(packs.reversed()))

        assertEquals(
            forward.schemas().map(JSONObject::toString),
            reverse.schemas().map(JSONObject::toString),
        )
    }

    @Test
    fun `schemas hide automation-opted-out packs when excluded`() {
        val tools = AgentFeatureTools(
            setOf(
                fake(key = "choice", schemaNames = listOf("present_options"), offered = false),
                fake(key = "nav", schemaNames = listOf("navigate")),
            ),
        )

        assertEquals(listOf("navigate"), schemaNames(tools.schemas(includeAutomationTools = false)))
        assertEquals(
            listOf("present_options", "navigate"),
            schemaNames(tools.schemas(includeAutomationTools = true)),
        )
    }

    @Test
    fun `execute skips automation-opted-out packs when not allowed`() = runTest {
        val optedOut = fake(key = "choice", supported = setOf("present_options"), offered = false)
        val tools = AgentFeatureTools(setOf(optedOut))

        val result = tools.execute(
            AgentToolCall("1", "present_options", "{}"),
            JSONObject(),
            allowAutomationTools = false,
        )

        assertNull(result)
        assertTrue(optedOut.executed.isEmpty())
    }

    @Test
    fun `execute reaches automation-opted-out packs when allowed`() = runTest {
        val tools = AgentFeatureTools(
            setOf(fake(key = "choice", supported = setOf("present_options"), offered = false)),
        )

        val result = tools.execute(
            AgentToolCall("1", "present_options", "{}"),
            JSONObject(),
            allowAutomationTools = true,
        )

        assertEquals("ok-choice", result)
    }

    @Test
    fun `execute returns null for unknown tools`() = runTest {
        val tools = AgentFeatureTools(setOf(fake(key = "nav", supported = setOf("navigate"))))

        val result = tools.execute(AgentToolCall("1", "nope", "{}"), JSONObject())

        assertNull(result)
    }

    @Test
    fun `execute skips packs that do not support the name`() = runTest {
        val first = fake(key = "a", supported = setOf("other"))
        val second = fake(key = "b", supported = setOf("navigate"), result = "ok-nav")
        val tools = AgentFeatureTools(setOf(first, second))

        val result = tools.execute(AgentToolCall("1", "navigate", "{}"), JSONObject())

        assertEquals("ok-nav", result)
        assertTrue(first.executed.isEmpty())
        assertEquals(listOf("navigate"), second.executed)
    }

    @Test
    fun `execute falls through when a pack returns null`() = runTest {
        val first = fake(key = "a", supported = setOf("navigate"), result = null)
        val second = fake(key = "b", supported = setOf("navigate"), result = "ok-second")
        val tools = AgentFeatureTools(setOf(first, second))

        val result = tools.execute(AgentToolCall("1", "navigate", "{}"), JSONObject())

        assertEquals("ok-second", result)
    }

    @Test
    fun `supports is true regardless of the automation policy`() {
        val tools = AgentFeatureTools(
            setOf(fake(key = "choice", supported = setOf("present_options"), offered = false)),
        )

        assertTrue(tools.supports("present_options"))
        assertFalse(tools.supports("unknown_tool"))
    }

    @Test
    fun `advertised reflects the automation filter`() {
        val tools = AgentFeatureTools(
            setOf(fake(key = "choice", schemaNames = listOf("present_options"), offered = false)),
        )

        assertFalse(tools.advertised("present_options", includeAutomationTools = false))
        assertTrue(tools.advertised("present_options", includeAutomationTools = true))
    }

    @Test
    fun `real choice pack honours the automation filter end to end`() {
        val clock = ChoiceClock { 0L }
        val sessions = ChoiceSessionManager(
            FakeOverlay(),
            clock,
            ChoiceSelectionBridge(clock),
        )
        val tools = AgentFeatureTools(setOf(ChoiceToolContributor(sessions)))

        assertFalse(tools.advertised("present_options", includeAutomationTools = false))
        assertTrue(tools.advertised("present_options", includeAutomationTools = true))
    }

    @Test
    fun `empty registry advertises nothing and executes nothing`() = runTest {
        val tools = AgentFeatureTools(emptySet())

        assertTrue(tools.schemas().isEmpty())
        assertFalse(tools.supports("anything"))
        assertNull(tools.execute(AgentToolCall("1", "anything", "{}"), JSONObject()))
    }

    private fun schemaNames(schemas: List<JSONObject>): List<String> =
        schemas.map { it.getJSONObject("function").getString("name") }

    private fun fake(
        key: String,
        schemaNames: List<String> = emptyList(),
        supported: Set<String> = emptySet(),
        offered: Boolean = true,
        result: String? = "ok-$key",
    ): FakeContributor = FakeContributor(key, offered, schemaNames, supported, result)

    private class FakeContributor(
        override val key: String,
        override val offeredInAutomation: Boolean,
        private val schemaNames: List<String>,
        private val supported: Set<String>,
        private val result: String?,
    ) : AgentToolContributor {
        val executed = mutableListOf<String>()

        override fun schemas(): List<JSONObject> = schemaNames.map { name ->
            JSONObject().apply { put("function", JSONObject().put("name", name)) }
        }

        override fun supports(name: String): Boolean = name in supported

        override suspend fun execute(call: AgentToolCall, args: JSONObject): String? {
            executed += call.name
            return result
        }
    }

    private class FakeOverlay : ChoicePresenter {
        override fun isAvailable(): Boolean = true

        override fun show(session: ChoiceSession): Boolean = true

        override fun hide(choiceId: String) = Unit
    }
}
