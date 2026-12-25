package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.GoogleMapsDestinationReader.Result
import com.bydmate.app.navdata.GoogleMapsTrees.node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GoogleMapsDestinationReaderTest {

    private fun read(root: AccessibilityNodeInfo, allowWalk: Boolean = true) =
        GoogleMapsDestinationReader.read(root, allowWalk)

    @Test fun `single preview reads the endpoint box not the start box`() {
        assertEquals(Result.Preview("Dam 1", 1), read(GoogleMapsTrees.previewSingle()))
    }

    @Test fun `multi-stop header reads the final destination and counts it among the stops`() {
        val final = "SMS Tiffin Service, 1012 EG Amsterdam, Netherlands"
        assertEquals(Result.Preview(final, 3), read(GoogleMapsTrees.previewMultiStop(final)))
    }

    @Test fun `place page reads name and address whatever language prefixes the button`() {
        for (prefix in listOf("Directions to ", "Route naar ")) {
            assertEquals(
                prefix,
                Result.Place("Rijksmuseum, Museumstraat 1"),
                read(GoogleMapsTrees.placePage(prefix).root),
            )
        }
    }

    @Test fun `a list of search results names no destination`() {
        fun result(name: String) = listOf(
            node("TextView", id = "title", text = name, desc = name),
            node("CompoundButton", desc = "Directions to $name, 1 Potterstraat", click = true),
        )
        val searchBox = node("EditText", id = "search_omnibox_text_box", desc = "supermarkt", click = true)

        assertEquals("two results", Result.None, read(node(children = result("Albert Heijn") + result("Boons Markt"))))
        assertEquals("one result under the search box", Result.None, read(node(children = listOf(searchBox) + result("Albert Heijn"))))
        assertEquals("a place page without ids", Result.Place("Albert Heijn, 1 Potterstraat"), read(node(children = result("Albert Heijn"))))
    }

    @Test fun `guidance and unrelated screens name no destination`() {
        val home = node(
            children = listOf(
                node("EditText", text = "Search here", click = true),
                node("TextView", text = "Restaurants", desc = "Restaurants"),
                node("Button", desc = "Directions", click = true),
            ),
        )
        assertEquals(Result.None, read(GoogleMapsTrees.guidanceScreen()))
        assertEquals(Result.None, read(home))
    }

    @Test fun `stock resource ids are found inside the microg window`() {
        val root = GoogleMapsTrees.previewSingle(pkg = NavPackages.GOOGLE_MAPS_MICROG)
        // Without the walk only the id lookup can answer.
        assertEquals(Result.Preview("Dam 1", 1), read(root, allowWalk = false))
    }

    @Test fun `screen text becomes one clean line capped in length`() {
        assertEquals("Dam 1 Amsterdam", GoogleMapsDestinationReader.sanitize(" Dam\n1\u202E\u2028\tAmsterdam\u200B "))
        assertEquals("a".repeat(160), GoogleMapsDestinationReader.sanitize("a".repeat(400)))
        assertEquals(Result.None, read(GoogleMapsTrees.previewSingle("\u200B\n")))
    }

    @Test fun `walk stops at the node budget`() {
        fun screen(fillers: Int) = node(
            children = List(fillers) { node("View") } + GoogleMapsTrees.previewWithoutIds(),
        )
        assertEquals(Result.Preview("Dam 1", 1), read(screen(10)))
        assertEquals(Result.None, read(screen(600)))
    }

    @Test fun `walk stops at the depth limit`() {
        fun screen(depth: Int) = (1..depth).fold(GoogleMapsTrees.previewWithoutIds()) { child, _ ->
            node(children = listOf(child))
        }
        assertEquals(Result.Preview("Dam 1", 1), read(screen(5)))
        assertEquals(Result.None, read(screen(40)))
    }

    @Test fun `only the start item of the last read place page starts guidance`() {
        // A label outside the known Start labels leaves only the row structure to go by.
        val page = GoogleMapsTrees.placePage(start = "Indul\u00e1s")
        val place = "Rijksmuseum, Museumstraat 1"
        val reader = GoogleMapsDestinationReader

        assertTrue(reader.isStartControl(page.start, place))
        assertTrue("preview Start button", reader.isStartControl(node("Button", id = "start_button"), null))
        assertFalse("Directions only opens the preview", reader.isStartControl(page.directions, place))
        assertFalse("Call", reader.isStartControl(page.call, place))
        assertFalse("another place was read", reader.isStartControl(page.start, "Dam 1"))
        assertFalse("no place page was read", reader.isStartControl(page.start, null))
    }
}
