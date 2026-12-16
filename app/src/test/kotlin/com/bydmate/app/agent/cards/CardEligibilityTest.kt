package com.bydmate.app.agent.cards

import com.bydmate.app.agent.BraveToolContributor
import com.bydmate.app.agent.agentToolSchemas
import io.mockk.mockk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The closed emitter allow-list: exactly the driving-relevant tools may emit
 * cards, and web-search shaped tools never may.
 */
class CardEligibilityTest {

    @Test
    fun `sources are exactly the weather and place emitters`() {
        assertEquals(
            mapOf(
                "get_weather" to CardEligibility.Kind.WEATHER,
                "place_details" to CardEligibility.Kind.PLACE,
            ),
            CardEligibility.SOURCES,
        )
    }

    @Test
    fun `allows the two card emitters`() {
        assertTrue(CardEligibility.allows("get_weather"))
        assertTrue(CardEligibility.allows("place_details"))
    }

    @Test
    fun `rejects unknown and empty tool names`() {
        assertFalse(CardEligibility.allows("navigation_start"))
        assertFalse(CardEligibility.allows("present_options"))
        assertFalse(CardEligibility.allows(""))
    }

    @Test
    fun `rejects every web-search tool`() {
        for (tool in CardEligibility.WEB_SEARCH_TOOLS) {
            assertFalse("web-search tool must never emit a card: $tool", CardEligibility.allows(tool))
            assertNull("web-search tool must have no card kind: $tool", CardEligibility.kindOf(tool))
        }
    }

    @Test
    fun `web-search set pins the six search shaped tools`() {
        assertEquals(
            setOf(
                "web_search",
                "brave_local_search",
                "brave_news_search",
                "brave_video_search",
                "brave_image_search",
                "brave_place_search",
            ),
            CardEligibility.WEB_SEARCH_TOOLS,
        )
    }

    @Test
    fun `sources and web-search tools never overlap`() {
        assertTrue(CardEligibility.SOURCES.keys.none { it in CardEligibility.WEB_SEARCH_TOOLS })
    }

    @Test
    fun `kindOf resolves each emitter to its card kind`() {
        assertEquals(CardEligibility.Kind.WEATHER, CardEligibility.kindOf("get_weather"))
        assertEquals(CardEligibility.Kind.PLACE, CardEligibility.kindOf("place_details"))
    }

    @Test
    fun `kindOf is null outside the allow-list`() {
        assertNull(CardEligibility.kindOf("navigation_start"))
        assertNull(CardEligibility.kindOf(""))
    }

    @Test
    fun `deny list covers every tool advertised by the search contributors`() {
        val braveNames = schemaNames(
            BraveToolContributor(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ).schemas(),
        ).toSet()
        val legacyNames = schemaNames(agentToolSchemas(includeAutomationTools = true)) +
            schemaNames(agentToolSchemas(includeAutomationTools = false))

        assertTrue("web_search must stay advertised", legacyNames.contains("web_search"))
        val uncovered = (braveNames + "web_search") - CardEligibility.WEB_SEARCH_TOOLS
        assertTrue(
            "search tools missing from the never-eligible set: $uncovered",
            uncovered.isEmpty(),
        )
    }

    private fun schemaNames(schemas: List<JSONObject>): List<String> =
        schemas.map { it.getJSONObject("function").getString("name") }

    private fun schemaNames(schemas: JSONArray): List<String> =
        (0 until schemas.length()).map {
            schemas.getJSONObject(it).getJSONObject("function").getString("name")
        }
}
