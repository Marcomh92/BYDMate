package com.bydmate.app.agent.poi

import java.util.Locale
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Result-body contract of [PoiPresentation]: the model gets labels only (never a detour number),
 * the hint is worded per screen availability, long routes carry a sampling caveat, and labels
 * are carried in full — no character budget clips them.
 */
class PoiPresentationResultTest {

    private val words = ruPoiDisplayWords()

    private var defaultLocale: Locale? = null

    @Before
    fun saveLocale() {
        defaultLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        defaultLocale?.let { Locale.setDefault(it) }
    }

    @Test
    fun `spoken result carries labels and no detour numbers`() {
        val labels = listOf("Лукойл, Ленина двенадцать", "Садко, Мира три")
        val ranked = labels.map { name ->
            RankedPoi(
                PoiCandidate("id-$name", name, PoiKind.FUEL, 55.0, 37.0, null),
                detourMeters = 1234,
                detourSeconds = 567,
                progressFraction = 0.5,
                basis = DetourBasis.TRAFFIC_AWARE,
            )
        }

        val body = PoiPresentation.resultJson(PoiPresentation.options(ranked, DetourBasis.TRAFFIC_AWARE, words), DetourBasis.TRAFFIC_AWARE, shownOnScreen = false)
        val json = JSONObject(body)

        assertTrue(json.getBoolean("ok"))
        assertEquals("spoken_only", json.getString("status"))
        assertEquals("unavailable", json.getString("surface"))
        assertEquals(
            "Screen unavailable: list the options by number and ask which to choose.",
            json.getString("hint"),
        )
        assertEquals("google", json.getString("source"))
        assertEquals(labels, json.getJSONArray("options").let { array ->
            (0 until array.length()).map { array.getString(it) }
        })
        assertFalse(body.contains("1234"))
        assertFalse(body.contains("567"))
    }

    @Test
    fun `shown result awaits selection and maps the osm source`() {
        val ranked = listOf(
            RankedPoi(
                PoiCandidate("id-1", "Лукойл", PoiKind.FUEL, 55.0, 37.0, null),
                detourMeters = 100,
                progressFraction = 0.5,
                basis = DetourBasis.ESTIMATE,
            ),
        )

        val json = JSONObject(
            PoiPresentation.resultJson(PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words), DetourBasis.ESTIMATE, shownOnScreen = true),
        )

        assertTrue(json.getBoolean("ok"))
        assertEquals("awaiting_selection", json.getString("status"))
        assertEquals("shown", json.getString("surface"))
        assertEquals(
            "Ask which option to choose — the list is already on screen.",
            json.getString("hint"),
        )
        assertEquals("osm", json.getString("source"))
    }

    @Test
    fun `hint is worded per screen availability`() {
        val ranked = listOf(
            RankedPoi(
                PoiCandidate("id-1", "Лукойл", PoiKind.FUEL, 55.0, 37.0, null),
                detourMeters = 100,
                progressFraction = 0.5,
                basis = DetourBasis.ESTIMATE,
            ),
        )
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words)

        val spoken = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = false))
        val shown = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = true))

        assertTrue(spoken.getString("hint").contains("list the options by number"))
        assertTrue(shown.getString("hint").contains("already on screen"))
    }

    @Test
    fun `caveat is empty below two hundred kilometres and without anchors`() {
        assertEquals("", PoiPresentation.sampleCaveat(emptyList()))
        assertEquals("", PoiPresentation.sampleCaveat(listOf(RouteAnchor(55.0, 37.0))))
        assertEquals(
            "",
            PoiPresentation.sampleCaveat(listOf(RouteAnchor(55.0, 37.0), RouteAnchor(56.8, 37.0))),
        )
    }

    @Test
    fun `caveat appears only past two hundred kilometres`() {
        val latSpan = PoiPresentation.sampleCaveat(
            listOf(RouteAnchor(55.0, 37.0), RouteAnchor(57.0, 37.0)),
        )
        val lonSpan = PoiPresentation.sampleCaveat(
            listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.0, 39.5)),
        )

        assertTrue(latSpan.contains("sample"))
        assertTrue(lonSpan.contains("sample"))
    }

    @Test
    fun `five long labels are carried in full in both modes`() {
        val labels = listOf("Б", "В", "Г", "Д", "Е").map { "А".repeat(79) + it }
        val ranked = labels.mapIndexed { index, label ->
            RankedPoi(
                PoiCandidate("id-$index", label, PoiKind.FUEL, 55.0, 37.0, null),
                detourMeters = 100,
                progressFraction = 0.1 * index,
                basis = DetourBasis.ESTIMATE,
            )
        }
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words)

        assertEquals(labels, options.map { it.label })
        for (shownOnScreen in listOf(false, true)) {
            val json = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen))
            val carried = json.getJSONArray("options")
            assertEquals(labels, (0 until carried.length()).map { carried.getString(it) })
        }
    }

    @Test
    fun `a long label with an emoji is preserved in full`() {
        val name = "A".repeat(38) + "\uD83D\uDE00" + "B".repeat(20)
        val ranked = listOf(
            RankedPoi(
                PoiCandidate("id-1", name, PoiKind.FUEL, 55.0, 37.0, null),
                detourMeters = 100,
                progressFraction = 0.5,
                basis = DetourBasis.ESTIMATE,
            ),
        )
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words)

        assertEquals(name, options.single().label)
        val json = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = false))
        assertEquals(name, json.getJSONArray("options").getString(0))
    }

    @Test
    fun `formatKm switches units at one kilometre`() {
        Locale.setDefault(Locale.US)

        assertEquals("0 м", PoiPresentation.formatKm(0))
        assertEquals("999 м", PoiPresentation.formatKm(999))
        assertEquals("1.5 км", PoiPresentation.formatKm(1_500))
    }
}

// Logic verified: model result body (labels only, source mapping, hint wording, caveat,
// full long labels including surrogate-pair emoji, formatKm) with the RU display-words seam.
// Bugs documented: none. Fakes updated: none (uses ruPoiDisplayWords() fixture).
// Review status: self-reviewed against PoiPresentation contract.
