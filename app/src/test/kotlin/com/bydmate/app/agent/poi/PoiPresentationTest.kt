package com.bydmate.app.agent.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Option-list contract of [PoiPresentation]: the label is the navigation query, duplicates
 * collapse with contiguous ids, and the detail never prints a number no measurement produced.
 */
class PoiPresentationTest {

    private val words = ruPoiDisplayWords()

    @Test
    fun `label joins name and address`() {
        val options = PoiPresentation.options(
            listOf(ranked("Лукойл", address = "Ленина 12")),
            DetourBasis.ESTIMATE,
            words,
        )

        assertEquals(listOf("Лукойл, Ленина 12"), options.map { it.label })
    }

    @Test
    fun `label without address is the bare name`() {
        val options = PoiPresentation.options(
            listOf(ranked("АЗС", address = null)),
            DetourBasis.ESTIMATE,
            words,
        )

        assertEquals(listOf("АЗС"), options.map { it.label })
    }

    @Test
    fun `duplicate labels collapse with contiguous ids`() {
        val first = ranked("Лукойл", address = "Ленина 12")
        val duplicate = first.copy(candidate = first.candidate.copy(id = "other", lat = 1.0, lon = 2.0))
        val other = ranked("Садко", address = "Мира 3")

        val options = PoiPresentation.options(
            listOf(first, duplicate, other),
            DetourBasis.ESTIMATE,
            words,
        )

        assertEquals(listOf("Лукойл, Ленина 12", "Садко, Мира 3"), options.map { it.label })
        assertEquals(listOf("p1", "p2"), options.map { it.id })
    }

    @Test
    fun `options applies the forty-char label clip`() {
        val options = PoiPresentation.options(
            listOf(ranked("A".repeat(30), address = "B".repeat(14))),
            DetourBasis.ESTIMATE,
            words,
        )

        assertEquals(40, options.single().label.length)
        assertTrue(options.single().label.endsWith("…"))
    }

    @Test
    fun `estimate detail is worded as an estimate`() {
        val options = PoiPresentation.options(
            listOf(ranked("Лукойл", meters = 100)),
            DetourBasis.ESTIMATE,
            words,
        )

        assertEquals("крюк 100 м (оценка)", options.single().detail)
    }

    @Test
    fun `traffic-aware detail shows whole minutes`() {
        val options = PoiPresentation.options(
            listOf(ranked("Лукойл", meters = 2_500, seconds = 90)),
            DetourBasis.TRAFFIC_AWARE,
            words,
        )

        assertEquals("крюк 1 мин", options.single().detail)
    }

    @Test
    fun `under a minute reads as less than a minute`() {
        val options = PoiPresentation.options(
            listOf(ranked("Лукойл", meters = 300, seconds = 30)),
            DetourBasis.TRAFFIC_AWARE,
            words,
        )

        assertEquals("крюк меньше минуты", options.single().detail)
    }

    @Test
    fun `traffic-aware without seconds falls back to the estimate wording`() {
        val options = PoiPresentation.options(
            listOf(ranked("Лукойл", meters = 300, seconds = null)),
            DetourBasis.TRAFFIC_AWARE,
            words,
        )

        assertEquals("крюк 300 м (оценка)", options.single().detail)
    }

    @Test
    fun `titles name every kind`() {
        val titles = PoiKind.entries.associateWith { PoiPresentation.titleOf(it, words) }

        assertEquals("Заправки по пути", titles.getValue(PoiKind.FUEL))
        assertEquals("Зарядки по пути", titles.getValue(PoiKind.CHARGING))
        assertEquals("Еда по пути", titles.getValue(PoiKind.FOOD))
        assertEquals("Кофе по пути", titles.getValue(PoiKind.COFFEE))
        assertEquals("Парковки по пути", titles.getValue(PoiKind.PARKING))
        assertEquals("Аптеки по пути", titles.getValue(PoiKind.PHARMACY))
        assertEquals("Туалеты по пути", titles.getValue(PoiKind.TOILET))
        assertEquals("Магазины по пути", titles.getValue(PoiKind.SUPERMARKET))
    }

    private fun ranked(
        name: String,
        address: String? = null,
        meters: Int = 100,
        seconds: Int? = null,
    ) = RankedPoi(
        candidate = PoiCandidate("id-$name", name, PoiKind.FUEL, 55.0, 37.0, address),
        detourMeters = meters,
        detourSeconds = seconds,
        progressFraction = 0.5,
        basis = DetourBasis.ESTIMATE,
    )
}

// Logic verified: label composition, duplicate-label collapse, 40-char clip, RU detour
// wording (estimate/traffic/under-minute/estimate-fallback) and every RU choice title.
// Bugs documented: none. Fakes updated: none (uses ruPoiDisplayWords() fixture).
// Review status: self-reviewed against PoiPresentation contract.
