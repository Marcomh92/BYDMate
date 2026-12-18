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
 * with optional `city`, `selection`, and `show_choices`, and nothing else.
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
    fun `query is required and city selection and show_choices are optional`() {
        val properties = parameters().getJSONObject("properties")

        assertTrue(properties.has("query"))
        assertTrue(properties.has("city"))
        assertTrue(properties.has("selection"))
        assertTrue(properties.has("show_choices"))
        assertFalse("no model-visible phone argument", properties.has("phone"))

        val required = parameters().getJSONArray("required")
        assertEquals(1, required.length())
        assertEquals("query", required.getString(0))
    }

    @Test
    fun `parameters object carries exactly query city selection and show_choices`() {
        val properties = parameters().getJSONObject("properties")

        assertEquals(4, properties.length())
        assertEquals("string", properties.getJSONObject("query").getString("type"))
        assertEquals("string", properties.getJSONObject("city").getString("type"))
        assertEquals("string", properties.getJSONObject("selection").getString("type"))
        assertEquals("boolean", properties.getJSONObject("show_choices").getString("type"))
    }

    @Test
    fun `description guides concrete-place use, never general web search`() {
        val description = function().getString("description")

        assertTrue(description.isNotBlank())
        assertTrue(description.contains("one specific named place"))
        assertTrue(description.contains("find places nearby/in an area"))
        assertTrue(description.contains("general web search"))
    }

    // The description also covers the Place card, the model-first multiple_matches flow,
    // and selection/show_choices; it never routes the model to a removed tool.
    @Test
    fun `description covers phone and card and the model-first selection flow`() {
        val description = function().getString("description")

        assertTrue(description.contains("phone"))
        assertTrue(description.contains("Place card with route/Call"))
        assertTrue(description.contains("surface=deferred or queued"))
        assertTrue(description.contains("status=multiple_matches"))
        assertTrue(description.contains("selection set to its number or label"))
        assertTrue(description.contains("show_choices=true"))
        assertTrue(description.contains("Backend is selected in Settings"))
        assertFalse(description.contains("brave_place_search"))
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
