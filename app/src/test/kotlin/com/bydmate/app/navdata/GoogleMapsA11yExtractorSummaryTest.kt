package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * U3: summary facts are read separately from maneuver coupling. The next-turn distance must
 * never be reported as the remaining trip distance, a standalone arrival phrase is summary
 * evidence (not a maneuver), and a browse screen with a duration on it produces nothing.
 */
@RunWith(RobolectricTestRunner::class)
class GoogleMapsA11yExtractorSummaryTest {

    private fun node(text: String? = null, vararg children: AccessibilityNodeInfo): AccessibilityNodeInfo {
        val node = mockk<AccessibilityNodeInfo>(relaxed = true)
        every { node.text } returns text
        every { node.contentDescription } returns null
        every { node.isVisibleToUser } returns true
        every { node.isScrollable } returns false
        every { node.childCount } returns children.size
        every { node.getChild(any()) } answers { children[firstArg()] }
        return node
    }

    @Test fun `guidance carries summary facts while maneuver distance stays the next turn`() {
        val root = node(
            null,
            node(null, node("Поверните направо"), node("200 м")),
            node("12 мин · 5,4 км · Прибытие 19:42"),
        )
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.Guidance)
        val data = (result as GoogleMapsA11yExtractor.Result.Guidance).data
        assertEquals(200, data.distanceMeters)
        assertEquals(720, data.routeFacts.remainingTimeSec)
        assertEquals(5400, data.routeFacts.remainingDistanceMeters)
        assertEquals("19:42", data.routeFacts.arrivalTime)
        assertEquals("google_a11y", data.routeFacts.source)
        assertEquals(720, data.etaSeconds)
        assertEquals(5400, data.totalDistMeters)
    }

    @Test fun `distance merged into the instruction text couples the maneuver with no summary`() {
        val root = node(null, node(null, node("Поверните направо, 200 м")))
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.Guidance)
        val data = (result as GoogleMapsA11yExtractor.Result.Guidance).data
        assertEquals(200, data.distanceMeters)
        assertFalse(data.routeFacts.hasData)
    }

    @Test fun `instruction without distance is a panel and a standalone arrival becomes facts`() {
        val root = node(
            null,
            node(null, node("Поверните налево")),
            node("Прибытие 19:42"),
        )
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.Panel)
        val panel = result as GoogleMapsA11yExtractor.Result.Panel
        assertEquals(NavManeuverCodes.GAODE_LEFT, panel.maneuverGaode)
        assertEquals("19:42", panel.routeFacts.arrivalTime)
    }

    @Test fun `browse screen duration alone yields no guidance and no facts`() {
        // No arrival phrase: "Прибытие …" is maneuver vocabulary and would read as a panel.
        val root = node(null, node("12 мин · 5,4 км"))
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.None)
    }

    @Test fun `dutch summary facts ride along with an instruction panel`() {
        // D4.3: the NL summary line parses through the same summaryFacts lane as RU/EN.
        val root = node(
            null,
            node(null, node("Поверните налево")),
            node("1 uur 20 minuten · 5,4 km · aankomst 19:42"),
        )
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.Panel)
        val panel = result as GoogleMapsA11yExtractor.Result.Panel
        assertEquals(NavManeuverCodes.GAODE_LEFT, panel.maneuverGaode)
        assertEquals(4800, panel.routeFacts.remainingTimeSec)
        assertEquals(5400, panel.routeFacts.remainingDistanceMeters)
        assertEquals("19:42", panel.routeFacts.arrivalTime)
    }

    @Test fun `a standalone dutch arrival is an arrive panel with facts`() {
        // D4.3 consequence: the NL arrival codes GAODE_ARRIVE like the RU arrival phrase, so a
        // summary-only screen reads as an arrival panel carrying its facts, not as None.
        val root = node(null, node("aankomst 19:42"))
        val result = GoogleMapsA11yExtractor.read(root)
        assertTrue(result is GoogleMapsA11yExtractor.Result.Panel)
        val panel = result as GoogleMapsA11yExtractor.Result.Panel
        assertEquals(NavManeuverCodes.GAODE_ARRIVE, panel.maneuverGaode)
        assertEquals("19:42", panel.routeFacts.arrivalTime)
    }

    @Test fun `the text observer receives every visited text keyed by node id`() {
        // D4.4: NavA11yFeed feeds these texts into the capture ring; the read result is unchanged.
        val root = node(
            null,
            node(null, node("Поверните налево")),
            node("aankomst 19:42"),
        )
        var observed: List<Pair<String, String>>? = null
        val result = GoogleMapsA11yExtractor.read(root) { texts -> observed = texts }

        assertTrue(result is GoogleMapsA11yExtractor.Result.Panel)
        val texts = observed ?: error("the observer must be invoked once after the walk")
        assertTrue(texts.all { it.first.startsWith("node_") })
        assertEquals(listOf("Поверните налево", "aankomst 19:42"), texts.map { it.second })
    }

    @Test fun `null root is none`() {
        assertTrue(GoogleMapsA11yExtractor.read(null) is GoogleMapsA11yExtractor.Result.None)
    }

}
