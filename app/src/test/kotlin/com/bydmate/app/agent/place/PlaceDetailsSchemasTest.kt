package com.bydmate.app.agent.place

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Schema contract of [placeDetailsSchema]: the single-place lookup takes a required `query`
 * with an optional `city`, and nothing else.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceDetailsSchemasTest {

    private fun function() = placeDetailsSchema().getJSONObject("function")

    private fun parameters() = function().getJSONObject("parameters")

    @Test
    fun `schema is a place_details function`() {
        assertEquals("place_details", function().getString("name"))
        assertEquals("function", placeDetailsSchema().getString("type"))
    }

    @Test
    fun `query is required and city is optional`() {
        val properties = parameters().getJSONObject("properties")

        assertTrue(properties.has("query"))
        assertTrue(properties.has("city"))

        val required = parameters().getJSONArray("required")
        assertEquals(1, required.length())
        assertEquals("query", required.getString(0))
    }

    @Test
    fun `parameters object carries exactly query and city`() {
        val properties = parameters().getJSONObject("properties")

        assertEquals(2, properties.length())
        assertEquals("string", properties.getJSONObject("query").getString("type"))
        assertEquals("string", properties.getJSONObject("city").getString("type"))
    }

    @Test
    fun `description guides concrete-place use, never general web search`() {
        val description = function().getString("description")

        assertTrue(description.isNotBlank())
        assertTrue(description.contains("specific place"))
        assertTrue(description.contains("Do not use for general web search"))
    }

    // U5: the description also covers phone/call use and the Place card, and excludes
    // area/near-me and on-route searches (those route to brave_place_search / find_on_route).
    @Test
    fun `description covers phone and card and excludes area and on-route searches`() {
        val description = function().getString("description")

        assertTrue(description.contains("phone"))
        assertTrue(description.contains("to call it"))
        assertTrue(description.contains("Place card with route and Call actions"))
        assertTrue(description.contains("several matches ask to pick one"))
        assertTrue(
            description.contains(
                "Do not use for general web search, area/near-me searches or places along the route.",
            ),
        )
        assertFalse(
            "schema instructions stay English-only",
            Regex("[\\u0400-\\u04FF]").containsMatchIn(description),
        )
    }

    @Test
    fun `parameters is a closed object schema`() {
        assertEquals("object", parameters().getString("type"))
    }
}
