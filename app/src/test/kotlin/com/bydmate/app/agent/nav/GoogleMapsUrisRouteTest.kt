package com.bydmate.app.agent.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D2.1 invariant: no Google Maps route URL ever carries both `waypoints` and
 * `dir_action=navigate`. Guidance starts are single-destination; stops ride only the
 * directions preview (`startGuidance = false`), which is what the `native` strategy opens.
 * Robolectric because the builder encodes through android.net.Uri.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoogleMapsUrisRouteTest {

    @Test fun `guidance start with stops drops every stop and reports the count`() {
        val built = GoogleMapsUris.route("Home street", listOf("Stop one", "Stop two"), startGuidance = true)

        assertNotNull(built)
        assertFalse("guidance links never carry waypoints: ${built?.url}", built!!.url.contains("waypoints"))
        assertTrue(built.url.contains("dir_action=navigate"))
        assertEquals(emptyList<String>(), built.usedWaypoints)
        assertEquals(2, built.droppedWaypoints)
    }

    @Test fun `guidance start without stops keeps the auto-start form`() {
        val built = GoogleMapsUris.route("Home street")

        assertNotNull(built)
        assertEquals(
            "https://www.google.com/maps/dir/?api=1&destination=Home%20street&travelmode=driving" +
                "&dir_action=navigate",
            built!!.url,
        )
        assertEquals(0, built.droppedWaypoints)
    }

    @Test fun `preview carries waypoints and no dir_action`() {
        val built = GoogleMapsUris.route("Home street", listOf("Stop one", "Stop two"), startGuidance = false)

        assertNotNull(built)
        assertTrue(built!!.url.contains("waypoints="))
        assertFalse("previews never auto-start guidance: ${built.url}", built.url.contains("dir_action"))
        assertEquals(listOf("Stop one", "Stop two"), built.usedWaypoints)
        assertEquals(0, built.droppedWaypoints)
    }

    @Test fun `preview without stops carries neither parameter`() {
        val built = GoogleMapsUris.route("Home street", startGuidance = false)

        assertNotNull(built)
        assertFalse(built!!.url.contains("waypoints"))
        assertFalse(built.url.contains("dir_action"))
        assertEquals(0, built.droppedWaypoints)
    }

    @Test fun `dropped count includes stops beyond the preview cap`() {
        val stops = (1..12).map { "Stop $it" }

        val preview = GoogleMapsUris.route("Home street", stops, startGuidance = false)
        val guidance = GoogleMapsUris.route("Home street", stops, startGuidance = true)

        assertEquals(GoogleMapsUris.MAX_WAYPOINTS, preview?.usedWaypoints?.size)
        assertEquals(12 - GoogleMapsUris.MAX_WAYPOINTS, preview?.droppedWaypoints)
        assertEquals(emptyList<String>(), guidance?.usedWaypoints)
        assertEquals(12, guidance?.droppedWaypoints)
    }

    @Test fun `blank stops never count as dropped or used`() {
        val stops = listOf("", "   ", "Real stop")

        val preview = GoogleMapsUris.route("Home street", stops, startGuidance = false)
        val guidance = GoogleMapsUris.route("Home street", stops, startGuidance = true)

        assertEquals(listOf("Real stop"), preview?.usedWaypoints)
        assertEquals(0, preview?.droppedWaypoints)
        assertEquals(1, guidance?.droppedWaypoints)
    }

    @Test fun `invariant holds for every combination of stops and guidance flag`() {
        val stopSets = listOf(
            emptyList(),
            listOf("One"),
            (1..15).map { "Stop $it" },
            listOf(" ", "Two"),
        )
        for (stops in stopSets) {
            for (startGuidance in listOf(true, false)) {
                val built = GoogleMapsUris.route("Home street", stops, startGuidance = startGuidance)
                assertNotNull(built)
                val url = built!!.url
                assertFalse(
                    "waypoints with dir_action=navigate must never coexist: $url",
                    url.contains("waypoints=") && url.contains("dir_action=navigate"),
                )
            }
        }
    }

    @Test fun `destination alone over the length budget yields no URL`() {
        val huge = "x".repeat(GoogleMapsUris.MAX_URL_LENGTH + 1)

        assertNull(GoogleMapsUris.route(huge, listOf("Stop one"), startGuidance = false))
        assertNull(GoogleMapsUris.route(huge, listOf("Stop one"), startGuidance = true))
    }

    @Test fun `long preview stops are dropped from the end to fit the budget`() {
        val stops = (1..9).map { "Stop $it " + "a".repeat(400) }

        val built = GoogleMapsUris.route("Home street", stops, startGuidance = false)

        assertNotNull(built)
        assertTrue(built!!.url.length <= GoogleMapsUris.MAX_URL_LENGTH)
        assertTrue("some stops had to go, used=${built.usedWaypoints.size}", built.usedWaypoints.size in 1..8)
        assertEquals(9 - built.usedWaypoints.size, built.droppedWaypoints)
        assertFalse(built.url.contains("dir_action"))
    }
}
