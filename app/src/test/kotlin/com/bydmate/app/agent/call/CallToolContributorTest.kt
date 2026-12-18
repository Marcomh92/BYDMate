package com.bydmate.app.agent.call

import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.contacts.ContactCallFlow
import com.bydmate.app.agent.place.PlaceCallFlow
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the call contributor contract after U3: exactly `call_contact` + `call_place` (no
 * `place_call`), English schema text, `offeredInAutomation=false`, verbatim delegation to the
 * injected flows, and honest `unavailable` when a flow was never injected. Dialing behavior
 * itself lives in [ContactCallFlowTest] / place flow tests.
 */
class CallToolContributorTest {

    private lateinit var contributor: CallToolContributor

    @Before
    fun setup() {
        contributor = CallToolContributor()
    }

    private fun schemaOf(name: String): JSONObject =
        contributor.schemas().first {
            it.getJSONObject("function").getString("name") == name
        }.getJSONObject("function")

    @Test fun `schemas agree with supports and execute, and place_call is gone`() = runTest {
        val names = contributor.schemas().map { it.getJSONObject("function").getString("name") }

        assertEquals(
            listOf(CallToolContributor.TOOL_CALL_CONTACT, CallToolContributor.TOOL_CALL_PLACE),
            names,
        )
        assertFalse("retired name must not be advertised", names.contains("place_call"))
        assertTrue(contributor.supports(CallToolContributor.TOOL_CALL_CONTACT))
        assertTrue(contributor.supports(CallToolContributor.TOOL_CALL_PLACE))
        assertFalse(contributor.supports("place_call"))
        assertFalse(contributor.supports("no_such_tool"))
        assertNull(contributor.execute(AgentToolCall("1", "no_such_tool", "{}"), JSONObject()))
        assertNull(contributor.execute(AgentToolCall("1", "place_call", "{}"), JSONObject()))
        assertFalse(contributor.offeredInAutomation)
    }

    @Test fun `call_contact schema declares contact required plus optional phone_index and number`() {
        val fn = schemaOf(CallToolContributor.TOOL_CALL_CONTACT)
        val parameters = fn.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val required = parameters.getJSONArray("required")

        assertTrue(properties.has("contact"))
        assertTrue(properties.has("phone_index"))
        assertTrue(properties.has("number"))
        assertEquals(
            listOf("contact"),
            (0 until required.length()).map { required.getString(it) },
        )
        assertEquals("string", properties.getJSONObject("contact").getString("type"))
        val index = properties.getJSONObject("phone_index")
        assertEquals("integer", index.getString("type"))
        assertEquals(1, index.getInt("minimum"))
        // The spoken "second number" mapping is spelled out for the model.
        assertEquals(
            "1-based position in the contact's complete stored number list (2 = second); " +
                "use to choose or confirm among several stored numbers",
            index.getString("description"),
        )
        assertEquals("string", properties.getJSONObject("number").getString("type"))
        assertFalse("call_contact must never accept a raw phone argument", properties.has("phone"))
        // Tool descriptions stay English (no Cyrillic instructions leak into schemas).
        val allText = fn.getString("description") + properties.getJSONObject("contact").getString("description") +
            index.getString("description") + properties.getJSONObject("number").getString("description")
        assertFalse("Cyrillic in call_contact schema: $allText", Regex("[\\u0400-\\u04FF]").containsMatchIn(allText))
    }

    @Test fun `call_place schema requires query, allows optional city and carries no phone parameter`() {
        val parameters = schemaOf(CallToolContributor.TOOL_CALL_PLACE)
            .getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val required = parameters.getJSONArray("required")

        assertTrue(properties.has("query"))
        assertTrue(properties.has("city"))
        assertFalse("call_place must never accept a model-supplied phone", properties.has("phone"))
        assertFalse("call_place must never accept a model-supplied number", properties.has("number"))
        assertFalse(properties.has("contact"))
        assertEquals(
            listOf("query"),
            (0 until required.length()).map { required.getString(it) },
        )
        assertEquals("string", properties.getJSONObject("query").getString("type"))
        assertEquals("string", properties.getJSONObject("city").getString("type"))
        // U1/U2: call_place carries the same model-first selection surface as place_details.
        assertEquals(
            setOf("query", "city", "selection", "show_choices"),
            (0 until properties.length()).map { properties.names().getString(it) }.toSet(),
        )
        assertEquals("string", properties.getJSONObject("selection").getString("type"))
        assertEquals("boolean", properties.getJSONObject("show_choices").getString("type"))
        val allText = properties.getJSONObject("selection").getString("description") +
            properties.getJSONObject("show_choices").getString("description")
        assertFalse(
            "Cyrillic in call_place selection schema: $allText",
            Regex("[\\u0400-\\u04FF]").containsMatchIn(allText),
        )
    }

    // Without Hilt injection the contributor stays honest instead of crashing.
    @Test fun `both calls without an injected flow answer unavailable`() = runTest {
        val contact = JSONObject(
            contributor.execute(
                AgentToolCall("1", CallToolContributor.TOOL_CALL_CONTACT, "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )
        assertFalse(contact.getBoolean("ok"))
        assertEquals("unavailable", contact.getString("status"))

        val place = JSONObject(
            contributor.execute(
                AgentToolCall("1", CallToolContributor.TOOL_CALL_PLACE, "{}"),
                JSONObject().put("query", "Аптека"),
            )!!,
        )
        assertFalse(place.getBoolean("ok"))
        assertEquals("unavailable", place.getString("status"))
    }

    @Test fun `call_contact delegates the args object to the injected flow and returns its result`() = runTest {
        val flow = mockk<ContactCallFlow>()
        val captured = slot<JSONObject>()
        val flowResult = JSONObject().put("ok", true).put("status", "confirmation_requested").toString()
        coEvery { flow.execute(capture(captured)) } returns flowResult
        contributor.injectContactCallFlow(flow)
        val args = JSONObject().put("contact", "Маша").put("phone_index", 2)

        val result = contributor.execute(AgentToolCall("1", CallToolContributor.TOOL_CALL_CONTACT, "{}"), args)

        assertEquals(flowResult, result)
        assertTrue("the flow must receive the same args object", captured.captured === args)
        assertEquals(2, captured.captured.getInt("phone_index"))
    }

    @Test fun `call_place delegates the args object to the injected flow and returns its result`() = runTest {
        val flow = mockk<PlaceCallFlow>()
        val captured = slot<JSONObject>()
        val flowResult = JSONObject().put("ok", true).put("status", "confirmation_requested").toString()
        coEvery { flow.execute(capture(captured)) } returns flowResult
        contributor.injectPlaceCallFlow(flow)
        val args = JSONObject().put("query", "Аптека").put("city", "Москва")

        val result = contributor.execute(AgentToolCall("1", CallToolContributor.TOOL_CALL_PLACE, "{}"), args)

        assertEquals(flowResult, result)
        assertTrue("the flow must receive the same args object", captured.captured === args)
        assertEquals("Аптека", captured.captured.getString("query"))
    }

    // A call needs the driver in front of it: automation turns get neither schema nor run.
    @Test fun `automation turns neither advertise nor execute call_contact or call_place`() = runTest {
        val tools = AgentFeatureTools(setOf(contributor))

        assertFalse(tools.advertised(CallToolContributor.TOOL_CALL_CONTACT, includeAutomationTools = false))
        assertFalse(tools.advertised(CallToolContributor.TOOL_CALL_PLACE, includeAutomationTools = false))
        assertNull(
            tools.execute(
                AgentToolCall("1", CallToolContributor.TOOL_CALL_CONTACT, "{}"),
                JSONObject().put("contact", "Маша"),
                allowAutomationTools = false,
            ),
        )
        assertNull(
            tools.execute(
                AgentToolCall("1", CallToolContributor.TOOL_CALL_PLACE, "{}"),
                JSONObject().put("query", "Аптека"),
                allowAutomationTools = false,
            ),
        )
        assertTrue(tools.advertised(CallToolContributor.TOOL_CALL_CONTACT, includeAutomationTools = true))
        assertTrue(tools.advertised(CallToolContributor.TOOL_CALL_PLACE, includeAutomationTools = true))
    }
}
