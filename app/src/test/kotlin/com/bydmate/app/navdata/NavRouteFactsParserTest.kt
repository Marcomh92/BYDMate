package com.bydmate.app.navdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U3: the locale-aware route-summary parser. Every test pins one break vector: a duration
 * candidate that must win over a smaller one, a decimal-comma/NBSP shape, a bare clock that
 * must never be read as an arrival, or a clock range (opening hours) that must fail closed.
 */
class NavRouteFactsParserTest {

    // ---- durations ----

    @Test fun `minutes only parse to seconds`() {
        assertEquals(300, NavRouteFactsParser.parse("5 мин").remainingTimeSec)
        assertEquals(720, NavRouteFactsParser.parse("12 min").remainingTimeSec)
    }

    @Test fun `hour plus minutes parse combined not as the larger fragment`() {
        assertEquals(4800, NavRouteFactsParser.parse("1 ч 20 мин").remainingTimeSec)
        assertEquals(4800, NavRouteFactsParser.parse("1ч20мин").remainingTimeSec)
        assertEquals(3900, NavRouteFactsParser.parse("1h 5min").remainingTimeSec)
    }

    @Test fun `largest duration candidate wins instead of summing fragments`() {
        val facts = NavRouteFactsParser.parse("5 мин · 1 ч 20 мин")
        assertEquals(4800, facts.remainingTimeSec)
    }

    @Test fun `decimal comma hours and NBSP separators parse`() {
        assertEquals(5400, NavRouteFactsParser.parse("1,5 ч").remainingTimeSec)
        assertEquals(4800, NavRouteFactsParser.parse("1 ч 20 мин").remainingTimeSec)
    }

    @Test fun `hours only parse without minutes`() {
        assertEquals(7200, NavRouteFactsParser.parse("2 hours").remainingTimeSec)
        assertEquals(3600, NavRouteFactsParser.parse("1 час").remainingTimeSec)
    }

    // ---- distances ----

    @Test fun `meters and decimal-comma kilometers parse`() {
        assertEquals(200, NavRouteFactsParser.parse("200 м").remainingDistanceMeters)
        assertEquals(5400, NavRouteFactsParser.parse("5,4 км").remainingDistanceMeters)
        assertEquals(5400, NavRouteFactsParser.parse("5.4 km").remainingDistanceMeters)
    }

    @Test fun `thousands separator and NBSP distance parse`() {
        assertEquals(1200, NavRouteFactsParser.parse("1 200 м").remainingDistanceMeters)
        assertEquals(1200, NavRouteFactsParser.parse("1 200 м").remainingDistanceMeters)
    }

    @Test fun `largest distance candidate wins over a next-turn distance`() {
        val facts = NavRouteFactsParser.parse("200 м · 5,4 км")
        assertEquals(5400, facts.remainingDistanceMeters)
    }

    @Test fun `miles convert to meters rounded`() {
        assertEquals(5472, NavRouteFactsParser.parse("3.4 mi").remainingDistanceMeters)
    }

    // ---- arrival clocks ----

    @Test fun `labelled arrival parses in RU and EN`() {
        assertEquals("19:42", NavRouteFactsParser.parse("Прибытие 19:42").arrivalTime)
        assertEquals("19:42", NavRouteFactsParser.parse("Arrival 19:42").arrivalTime)
        assertEquals("19:42", NavRouteFactsParser.parse("ETA 19:42").arrivalTime)
    }

    @Test fun `12h arrival converts to 24h including midnight and noon`() {
        assertEquals("19:05", NavRouteFactsParser.parse("ETA 7:05 PM").arrivalTime)
        assertEquals("00:00", NavRouteFactsParser.parse("Arrival 12:00 AM").arrivalTime)
        assertEquals("12:00", NavRouteFactsParser.parse("Arrival 12:00 PM").arrivalTime)
    }

    @Test fun `a bare clock in a place name never becomes a shaped summary`() {
        // The loose extractor sees a clock, but the shaped parser refuses it: no duration,
        // no distance, no arrival label — "Fiesta 20:00" is a venue, not an ETA.
        assertNull(NavRouteFactsParser.parseSummary("Fiesta 20:00"))
        assertNull(NavRouteFactsParser.parseSummary("20:00"))
        assertFalse(NavRouteFactsParser.isSummaryMarker("Fiesta 20:00"))
    }

    @Test fun `a clock range is stripped and never read as arrival`() {
        assertEquals("", NavRouteFactsParser.parse("Открыто 9:00–18:00").arrivalTime)
        assertNull(NavRouteFactsParser.parseSummary("Открыто 9:00–18:00"))
        assertFalse(NavRouteFactsParser.hasSummarySignal("9:00–18:00"))
    }

    // ---- shaped summary gate ----

    @Test fun `combined summary line yields all three fields`() {
        val facts = NavRouteFactsParser.parseSummary("12 мин · 5,4 км · Прибытие 19:42")
        assertEquals(720, facts?.remainingTimeSec)
        assertEquals(5400, facts?.remainingDistanceMeters)
        assertEquals("19:42", facts?.arrivalTime)
        assertTrue(NavRouteFactsParser.isSummaryMarker("12 мин · 5,4 км · Прибытие 19:42"))
    }

    @Test fun `duration alone is not a shaped summary`() {
        assertNull(NavRouteFactsParser.parseSummary("12 мин"))
    }

    @Test fun `distance alone is not a shaped summary`() {
        assertNull(NavRouteFactsParser.parseSummary("5,4 км"))
    }

    @Test fun `labelled arrival alone is a shaped summary`() {
        val facts = NavRouteFactsParser.parseSummary("Прибытие 19:42")
        assertEquals("19:42", facts?.arrivalTime)
        assertEquals(0, facts?.remainingTimeSec)
    }

    @Test fun `duration plus arrival clock without label is a shaped summary`() {
        val facts = NavRouteFactsParser.parseSummary("12 мин · 19:42")
        assertEquals(720, facts?.remainingTimeSec)
        assertEquals("19:42", facts?.arrivalTime)
    }

    // ---- signals and degenerate input ----

    @Test fun `summary signal distinguishes fragments from prose`() {
        assertTrue(NavRouteFactsParser.hasSummarySignal("12 мин"))
        // A bare distance is a next-turn fragment, not a summary signal (duration or clock only).
        assertFalse(NavRouteFactsParser.hasSummarySignal("5,4 км · ещё немного"))
        assertFalse(NavRouteFactsParser.hasSummarySignal("Поверните налево"))
        assertFalse(NavRouteFactsParser.hasSummarySignal(""))
        assertFalse(NavRouteFactsParser.hasSummarySignal("   "))
    }

    @Test fun `blank and garbage input yields empty facts without throwing`() {
        assertFalse(NavRouteFactsParser.parse("").hasData)
        assertFalse(NavRouteFactsParser.parse("!!! ···").hasData)
        assertFalse(NavRouteFactsParser.parse(emptyList()).hasData)
        assertNull(NavRouteFactsParser.parseSummary(emptyList()))
        assertNull(NavRouteFactsParser.parseSummary("совершенно посторонний текст"))
    }

    @Test fun `absurd durations clamp at Int MAX instead of overflowing`() {
        val facts = NavRouteFactsParser.parse("9999999999 ч")
        assertEquals(Int.MAX_VALUE, facts.remainingTimeSec)
    }

    @Test fun `narrow no-break spaces separate numbers and units`() {
        val nnbs = 0x202F.toChar()
        assertEquals(4800, NavRouteFactsParser.parse("1${nnbs}ч${nnbs}20${nnbs}мин").remainingTimeSec)
        assertEquals(1200, NavRouteFactsParser.parse("1${nnbs}200 м").remainingDistanceMeters)
    }

    @Test fun `labelled arrival with preposition parses in RU and EN`() {
        assertEquals("12:34", NavRouteFactsParser.parseSummary("Прибытие в 12:34")?.arrivalTime)
        assertEquals("12:34", NavRouteFactsParser.parseSummary("Arrival at 12:34")?.arrivalTime)
        assertTrue(NavRouteFactsParser.isSummaryMarker("Прибытие в 12:34"))
    }

    @Test fun `merge never lowers a known field and keeps the first destination`() {
        val base = NavRouteFactsParser.Facts(destination = "Дом", remainingTimeSec = 600, remainingDistanceMeters = 1000)
        val merged = base.merge(NavRouteFactsParser.Facts(destination = "Другой", remainingTimeSec = 60, remainingDistanceMeters = 5000, arrivalTime = "19:42"))
        assertEquals("Дом", merged.destination)
        assertEquals(600, merged.remainingTimeSec)
        assertEquals(5000, merged.remainingDistanceMeters)
        assertEquals("19:42", merged.arrivalTime)
    }

    // D4.3: Dutch units and the aankomst label ride the same shaped-summary gate.
    @Test fun `dutch combined summary yields all three fields`() {
        val facts = NavRouteFactsParser.parseSummary("1 uur 20 minuten · 5,4 km · aankomst 19:42")
        assertEquals(4800, facts?.remainingTimeSec)
        assertEquals(5400, facts?.remainingDistanceMeters)
        assertEquals("19:42", facts?.arrivalTime)
        assertTrue(NavRouteFactsParser.isSummaryMarker("1 uur 20 minuten · 5,4 km · aankomst 19:42"))
    }

    @Test fun `dutch labelled arrival alone is a shaped summary`() {
        val facts = NavRouteFactsParser.parseSummary("aankomst 19:42")
        assertEquals("19:42", facts?.arrivalTime)
    }

    @Test fun `parse never invents a destination`() {
        val facts = NavRouteFactsParser.parse("12 мин · 5,4 км · Прибытие 19:42")
        assertEquals("", facts.destination)
    }
}
