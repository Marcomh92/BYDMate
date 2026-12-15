package com.bydmate.app.agent.poi

import com.bydmate.app.agent.choice.ChoiceOption
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Opening-hours contract of [PoiPresentation]: hours ride the overlay detail first, align with
 * options in `hoursOf`/`resultJson`, never leak into labels, and the honest `brave` source.
 * The hours-less 400-char baseline stays pinned in [PoiPresentationResultTest].
 */
class PoiPresentationHoursTest {

    private fun ranked(
        name: String,
        hours: String? = "09:00–21:00",
        address: String? = null,
        seconds: Int? = null,
    ) = RankedPoi(
        PoiCandidate("id-$name", name, PoiKind.FOOD, 55.05, 37.05, address, hours),
        // Under one kilometre so the detail wording is locale-independent ("567 м").
        detourMeters = 567,
        detourSeconds = seconds,
        progressFraction = 0.5,
        basis = if (seconds != null) DetourBasis.TRAFFIC_AWARE else DetourBasis.ESTIMATE,
    )

    @Test fun `detail leads with today hours before the detour`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе")), DetourBasis.ESTIMATE)
        assertEquals("сегодня 09:00–21:00 · крюк 567 м (оценка)", options.single().detail)
        assertEquals("Кафе", options.single().label)
    }

    @Test fun `traffic-aware detail keeps hours first with a measured detour`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", seconds = 300)), DetourBasis.TRAFFIC_AWARE)
        assertEquals("сегодня 09:00–21:00 · крюк 5 мин", options.single().detail)
    }

    @Test fun `missing hours leave the plain detour detail`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = null)), DetourBasis.ESTIMATE)
        assertEquals("крюк 567 м (оценка)", options.single().detail)
    }

    @Test fun `blank hours are treated as missing`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = "  ")), DetourBasis.ESTIMATE)
        assertEquals("крюк 567 м (оценка)", options.single().detail)
        assertEquals(listOf(null), PoiPresentation.hoursOf(listOf(ranked("Кафе", hours = "  "))))
    }

    @Test fun `hours never enter the navigation label`() {
        val options = PoiPresentation.options(
            listOf(ranked("Кафе", address = "ул. Ленина 1")),
            DetourBasis.ESTIMATE,
        )
        assertEquals("Кафе, ул. Ленина 1", options.single().label)
        assertFalse(options.single().label.contains("09:00"))
    }

    @Test fun `hours are clipped to forty chars in detail and hoursOf`() {
        val long = "09:00–21:00".repeat(10)
        // clip() keeps max-1 chars plus the ellipsis, surrogate-safe.
        val clipped = long.take(39) + "…"
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = long)), DetourBasis.ESTIMATE)
        assertTrue(options.single().detail.orEmpty().contains(clipped))
        assertFalse(options.single().detail.orEmpty().contains(long))
        assertEquals(clipped, PoiPresentation.hoursOf(listOf(ranked("Кафе", hours = long))).single())
    }

    @Test fun `hoursOf aligns with options after label dedup`() {
        val candidates = listOf(
            ranked("Дубль"),
            ranked("Дубль", hours = "10:00–20:00"),
            ranked("Другой", hours = null),
        )
        val options = PoiPresentation.options(candidates, DetourBasis.ESTIMATE)
        val hours = PoiPresentation.hoursOf(candidates)
        assertEquals(options.size, hours.size)
        assertEquals("09:00–21:00", hours[0])
        assertNull(hours[1])
    }

    @Test fun `resultJson carries the brave source and the aligned hours array`() {
        val ranked = listOf(ranked("Кафе"), ranked("Садко", hours = null))
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE)
        val json = JSONObject(
            PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = true, source = "brave", hours = PoiPresentation.hoursOf(ranked)),
        )
        assertEquals("brave", json.getString("source"))
        val hours = json.getJSONArray("hours")
        assertEquals("09:00–21:00", hours.getString(0))
        assertTrue(hours.isNull(1))
    }

    @Test fun `resultJson omits the hours array when no option has hours`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = null)), DetourBasis.ESTIMATE)
        val json = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = false, source = "brave"))
        assertEquals("brave", json.getString("source"))
        assertFalse(json.has("hours"))
    }

    @Test fun `hours may extend the baseline result but stay under the tool append cap`() {
        val ranked = listOf("Б", "В", "Г", "Д", "Е").map { "А".repeat(39) + it }.map { label ->
            ranked(label, hours = "09:00–12:00, 13:00–21:00")
        }
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE)
        val body = PoiPresentation.resultJson(
            options, DetourBasis.ESTIMATE, shownOnScreen = false,
            source = "brave", hours = PoiPresentation.hoursOf(ranked),
        )
        assertTrue(body.length > 400)
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= 1_200)
        // Hours travel only in the aligned array: the 40-char navigation labels carry none.
        assertTrue(options.none { it.label.contains("09:00") })
        val hours = JSONObject(body).getJSONArray("hours")
        assertEquals(5, hours.length())
        assertEquals("09:00–12:00, 13:00–21:00", hours.getString(0))
    }

    @Test fun `candidate openingHours default to null`() {
        assertNull(PoiCandidate("id", "Кафе", PoiKind.FOOD, 55.0, 37.0).openingHours)
    }

    @Test fun `options carry stable pick ids`() {
        val options: List<ChoiceOption> = PoiPresentation.options(
            listOf(ranked("А"), ranked("Б")), DetourBasis.ESTIMATE,
        )
        assertEquals(listOf("p1", "p2"), options.map { it.id })
    }
}
