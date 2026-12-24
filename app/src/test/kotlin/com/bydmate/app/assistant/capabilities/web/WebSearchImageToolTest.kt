package com.bydmate.app.assistant.capabilities.web

import com.bydmate.app.assistant.fakes.FakeWebSearchPort
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.guards.allProductionTools
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WebSearchItem
import com.bydmate.app.assistant.ports.WebSearchKind
import com.bydmate.app.assistant.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model-facing surface of the `web_search` image kind (D4): kind `"image"` reaches the
 * port as [WebSearchKind.IMAGE], items emit the snake_case `image_ref` key (never the
 * camelCase `imageRef`, never a raw URL), results stay `untrusted`, a missing Brave key
 * surfaces as an honest `unavailable`, and the tool set stays at 33 tools (P14-U2).
 */
class WebSearchImageToolTest {

    private fun json(result: ToolResult) = JSONObject(result.json)

    @Test
    fun `kind image reaches the port as IMAGE and items emit snake case image_ref`() = runTest {
        val port = FakeWebSearchPort(
            items = listOf(
                WebSearchItem(title = "Sleeping cat", source = "example.com", snippet = "", imageRef = "i1"),
            ),
        )
        val tool = WebSearchTool(port)

        val result = tool.execute(validatedArgs(tool, """{"query":"cats","kind":"image"}"""), ScopeFixture().context())

        assertEquals(WebSearchKind.IMAGE, port.requests.single().kind)
        assertEquals("results", result.status)
        val body = json(result)
        assertTrue("image results stay untrusted (AV-13)", body.getBoolean("untrusted"))
        assertTrue(tool.policy.untrustedOutput)
        val item = body.getJSONArray("results").getJSONObject(0)
        assertEquals("i1", item.getString("image_ref"))
        assertFalse("camelCase imageRef must never be emitted", item.has("imageRef"))
        assertFalse("no raw url may reach the model", result.json.contains("://"))
        assertFalse(result.json.contains("http"))
    }

    @Test
    fun `text items omit the image_ref key entirely`() = runTest {
        val port = FakeWebSearchPort()
        val tool = WebSearchTool(port)

        val result = tool.execute(validatedArgs(tool, """{"query":"roadworks"}"""), ScopeFixture().context())

        assertEquals(WebSearchKind.WEB, port.requests.single().kind)
        val item = json(result).getJSONArray("results").getJSONObject(0)
        assertFalse(item.has("image_ref"))
        assertFalse(item.has("imageRef"))
    }

    @Test
    fun `kind news still maps to NEWS`() = runTest {
        val port = FakeWebSearchPort()
        val tool = WebSearchTool(port)

        tool.execute(validatedArgs(tool, """{"query":"elections","kind":"news"}"""), ScopeFixture().context())

        assertEquals(WebSearchKind.NEWS, port.requests.single().kind)
    }

    @Test
    fun `unavailable image search is reported honestly with no fabricated results`() = runTest {
        val port = FakeWebSearchPort()
        port.failure = PortFailure.UNAVAILABLE
        val tool = WebSearchTool(port)

        val result = tool.execute(validatedArgs(tool, """{"query":"cats","kind":"image"}"""), ScopeFixture().context())

        assertEquals("unavailable", result.status)
        assertFalse(result.ok)
        assertTrue(
            "hint must say search is unavailable: ${result.hint}",
            result.hint.orEmpty().contains("unavailable"),
        )
        assertFalse(json(result).has("results"))
    }

    @Test
    fun `web_search schema offers the image kind and the tool set stays at 33`() {
        val tool = WebSearchTool(FakeWebSearchPort())
        val schema = JSONObject(tool.schema.json)
        val kind = schema.getJSONObject("properties").getJSONObject("kind")
        assertTrue(
            "kind enum must include image: ${kind.getJSONArray("enum")}",
            (0 until kind.getJSONArray("enum").length()).any { kind.getJSONArray("enum").getString(it) == "image" },
        )
        assertEquals("web_search adds no tool beyond the 33 production tools", 33, allProductionTools().size)
    }
}
