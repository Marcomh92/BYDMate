package com.bydmate.app.agent.poi

import com.bydmate.app.agent.choice.ChoiceOption
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Opening-hours contract of [PoiPresentation]: hours ride the overlay detail first, align with
 * options in `hoursOf`/`resultJson`, never leak into labels, and the honest `brave` source.
 * Hours are carried in full, with no length clipping.
 */
class PoiPresentationHoursTest {

    private val words = ruPoiDisplayWords()
    private val enWords = enPoiDisplayWords()

    private fun ranked(
        name: String,
        hours: String? = "09:00–21:00",
        address: String? = null,
        seconds: Int? = null,
        meters: Int = 567,
    ) = RankedPoi(
        PoiCandidate("id-$name", name, PoiKind.FOOD, 55.05, 37.05, address, hours),
        // Under one kilometre by default so the detail wording is locale-independent ("567 м").
        detourMeters = meters,
        detourSeconds = seconds,
        progressFraction = 0.5,
        basis = if (seconds != null) DetourBasis.TRAFFIC_AWARE else DetourBasis.ESTIMATE,
    )

    @Test fun `detail leads with today hours before the detour`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе")), DetourBasis.ESTIMATE, words)
        assertEquals("сегодня 09:00–21:00 · крюк 567 м (оценка)", options.single().detail)
        assertEquals("Кафе", options.single().label)
    }

    @Test fun `traffic-aware detail keeps hours first with a measured detour`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", seconds = 300)), DetourBasis.TRAFFIC_AWARE, words)
        assertEquals("сегодня 09:00–21:00 · крюк 5 мин", options.single().detail)
    }

    @Test fun `missing hours leave the plain detour detail`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = null)), DetourBasis.ESTIMATE, words)
        assertEquals("крюк 567 м (оценка)", options.single().detail)
    }

    @Test fun `blank hours are treated as missing`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = "  ")), DetourBasis.ESTIMATE, words)
        assertEquals("крюк 567 м (оценка)", options.single().detail)
        assertEquals(listOf(null), PoiPresentation.hoursOf(listOf(ranked("Кафе", hours = "  "))))
    }

    @Test fun `hours never enter the navigation label`() {
        val options = PoiPresentation.options(
            listOf(ranked("Кафе", address = "ул. Ленина 1")),
            DetourBasis.ESTIMATE,
            words,
        )
        assertEquals("Кафе, ул. Ленина 1", options.single().label)
        assertFalse(options.single().label.contains("09:00"))
    }

    @Test fun `long hours are preserved in full in detail and hoursOf`() {
        val long = "09:00–21:00".repeat(10)
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = long)), DetourBasis.ESTIMATE, words)
        assertEquals("сегодня $long · крюк 567 м (оценка)", options.single().detail)
        assertEquals(long, PoiPresentation.hoursOf(listOf(ranked("Кафе", hours = long))).single())
    }

    @Test fun `hoursOf aligns with options after label dedup`() {
        val candidates = listOf(
            ranked("Дубль"),
            ranked("Дубль", hours = "10:00–20:00"),
            ranked("Другой", hours = null),
        )
        val options = PoiPresentation.options(candidates, DetourBasis.ESTIMATE, words)
        val hours = PoiPresentation.hoursOf(candidates)
        assertEquals(options.size, hours.size)
        assertEquals("09:00–21:00", hours[0])
        assertNull(hours[1])
    }

    @Test fun `resultJson carries the brave source and the aligned hours array`() {
        val ranked = listOf(ranked("Кафе"), ranked("Садко", hours = null))
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words)
        val json = JSONObject(
            PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = true, source = "brave", hours = PoiPresentation.hoursOf(ranked)),
        )
        assertEquals("brave", json.getString("source"))
        val hours = json.getJSONArray("hours")
        assertEquals("09:00–21:00", hours.getString(0))
        assertTrue(hours.isNull(1))
    }

    @Test fun `resultJson omits the hours array when no option has hours`() {
        val options = PoiPresentation.options(listOf(ranked("Кафе", hours = null)), DetourBasis.ESTIMATE, words)
        val json = JSONObject(PoiPresentation.resultJson(options, DetourBasis.ESTIMATE, shownOnScreen = false, source = "brave"))
        assertEquals("brave", json.getString("source"))
        assertFalse(json.has("hours"))
    }

    @Test fun `hours travel in the aligned array alongside the full labels`() {
        // 80-char labels: strictly above the removed 40-char label cap, asserted against literals.
        val labels = listOf("Б", "В", "Г", "Д", "Е").map { "А".repeat(79) + it }
        val ranked = labels.map { label -> ranked(label, hours = "09:00–12:00, 13:00–21:00") }
        val options = PoiPresentation.options(ranked, DetourBasis.ESTIMATE, words)
        val body = PoiPresentation.resultJson(
            options, DetourBasis.ESTIMATE, shownOnScreen = false,
            source = "brave", hours = PoiPresentation.hoursOf(ranked),
        )
        // Hours travel only in the aligned array: the navigation labels carry none.
        assertTrue(options.none { it.label.contains("09:00") })
        assertEquals(labels, options.map { it.label })
        val json = JSONObject(body)
        val carriedLabels = json.getJSONArray("options")
        assertEquals(labels, (0 until carriedLabels.length()).map { carriedLabels.getString(it) })
        val hours = json.getJSONArray("hours")
        assertEquals(5, hours.length())
        assertEquals("09:00–12:00, 13:00–21:00", hours.getString(0))
    }

    @Test fun `candidate openingHours default to null`() {
        assertNull(PoiCandidate("id", "Кафе", PoiKind.FOOD, 55.0, 37.0).openingHours)
    }

    @Test fun `options carry stable pick ids`() {
        val options: List<ChoiceOption> = PoiPresentation.options(
            listOf(ranked("А"), ranked("Б")), DetourBasis.ESTIMATE, words,
        )
        assertEquals(listOf("p1", "p2"), options.map { it.id })
    }

    @Test fun `closed hours keep the detour in russian`() {
        val options = PoiPresentation.options(
            listOf(ranked("Кафе", hours = "закрыто")),
            DetourBasis.ESTIMATE,
            words,
        )
        assertEquals("сегодня закрыто · крюк 567 м (оценка)", options.single().detail)
    }

    @Test fun `round-the-clock hours keep the detour in russian`() {
        val options = PoiPresentation.options(
            listOf(ranked("Кафе", hours = "круглосуточно")),
            DetourBasis.ESTIMATE,
            words,
        )
        assertEquals("сегодня круглосуточно · крюк 567 м (оценка)", options.single().detail)
    }

    @Test fun `mixed ranges and closed status keep the detour in russian`() {
        val options = PoiPresentation.options(
            listOf(ranked("Кафе", hours = "09:00–12:00, закрыто")),
            DetourBasis.ESTIMATE,
            words,
        )
        assertEquals("сегодня 09:00–12:00, закрыто · крюк 567 м (оценка)", options.single().detail)
    }

    @Test fun `kilometre detour keeps the today prefix in russian`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val options = PoiPresentation.options(
                listOf(ranked("Кафе", meters = 1_500)),
                DetourBasis.ESTIMATE,
                words,
            )
            assertEquals("сегодня 09:00–21:00 · крюк 1.5 км (оценка)", options.single().detail)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun `english detail combines today prefix with the detour`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", hours = "закрыто")),
            DetourBasis.ESTIMATE,
            enWords,
        )
        assertEquals("today closed · detour 567 m (estimate)", options.single().detail)
    }

    @Test fun `english detail without hours is the detour alone`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", hours = null)),
            DetourBasis.ESTIMATE,
            enWords,
        )
        assertEquals("detour 567 m (estimate)", options.single().detail)
    }

    @Test fun `english traffic detail keeps hours first with a measured detour`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", seconds = 300)),
            DetourBasis.TRAFFIC_AWARE,
            enWords,
        )
        assertEquals("today 09:00–21:00 · detour 5 min", options.single().detail)
    }

    @Test fun `english detail localizes mixed hours`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", hours = "09:00–12:00, закрыто")),
            DetourBasis.ESTIMATE,
            enWords,
        )
        assertEquals("today 09:00–12:00, closed · detour 567 m (estimate)", options.single().detail)
    }

    @Test fun `english detail localizes round-the-clock status`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", hours = "круглосуточно")),
            DetourBasis.ESTIMATE,
            enWords,
        )
        assertEquals("today open 24/7 · detour 567 m (estimate)", options.single().detail)
    }

    @Test fun `english kilometre detour uses the localized unit`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val options = PoiPresentation.options(
                listOf(ranked("Cafe", hours = null, meters = 1_500)),
                DetourBasis.ESTIMATE,
                enWords,
            )
            assertEquals("detour 1.5 km (estimate)", options.single().detail)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun `english under-minute detour uses the localized wording`() {
        val options = PoiPresentation.options(
            listOf(ranked("Cafe", seconds = 30)),
            DetourBasis.TRAFFIC_AWARE,
            enWords,
        )
        assertEquals("today 09:00–21:00 · detour less than a minute", options.single().detail)
    }

    @Test fun `english detail carries no russian words`() {
        val russian = listOf(
            "сегодня", "крюк", "закрыто", "круглосуточно", "меньше минуты", "оценка",
            "км", "мин", "м",
        )
        val options = PoiPresentation.options(
            listOf(
                ranked("Cafe", hours = "закрыто"),
                ranked("Diner", hours = null, seconds = 30),
                ranked("Bar", hours = "круглосуточно"),
            ),
            DetourBasis.TRAFFIC_AWARE,
            enWords,
        )
        options.forEach { option ->
            russian.forEach { word ->
                assertFalse("detail was: ${option.detail}", option.detail.orEmpty().contains(word))
            }
        }
    }
}

// Logic verified: today-prefix/detour composition in RU (ranges, closed, always-open,
// mixed, long hours preserved in full, dedup-aligned) and EN (closed/always/mixed/ranges,
// traffic/estimate), RU byte-identical pins, no-Russian leak in EN, model hours alignment.
// Bugs documented: none. Fakes updated: none (uses ru/enPoiDisplayWords() fixtures).
// Review status: self-reviewed against PoiPresentation contract.
