package com.bydmate.app.navdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4.3: Dutch route facts from the table-driven word sets. Hour units `uur`/`u` and minute units
 * `min`/`minuten` match only directly after a number, so the Dutch pronoun "u" in running text
 * never reads as an hour; the labelled arrival `aankomst` opens the shaped-summary gate.
 */
class NavRouteFactsDutchTest {

    @Test fun `the dutch combined summary parses duration distance and arrival`() {
        val facts = NavRouteFactsParser.parseSummary("12 min · 5,4 km · 19:42")
        assertEquals(720, facts?.remainingTimeSec)
        assertEquals(5400, facts?.remainingDistanceMeters)
        assertEquals("19:42", facts?.arrivalTime)
        assertTrue(NavRouteFactsParser.isSummaryMarker("12 min · 5,4 km · 19:42"))
    }

    @Test fun `one u five min parses as a combined duration`() {
        assertEquals(3900, NavRouteFactsParser.parse("1 u 5 min").remainingTimeSec)
    }

    @Test fun `one uur twenty minuten parses as a combined duration`() {
        assertEquals(4800, NavRouteFactsParser.parse("1 uur 20 minuten").remainingTimeSec)
    }

    @Test fun `the full dutch summary line parses every field`() {
        val facts = NavRouteFactsParser.parseSummary("1 uur 20 minuten · 5,4 km · aankomst 19:42")
        assertEquals(4800, facts?.remainingTimeSec)
        assertEquals(5400, facts?.remainingDistanceMeters)
        assertEquals("19:42", facts?.arrivalTime)
    }

    @Test fun `a decimal comma uur parses`() {
        assertEquals(5400, NavRouteFactsParser.parse("1,5 uur").remainingTimeSec)
    }

    @Test fun `NBSP separated dutch duration parses`() {
        assertEquals(4800, NavRouteFactsParser.parse("1\u00A0uur\u00A020\u00A0minuten").remainingTimeSec)
    }

    @Test fun `minuten reads the whole unit not the min prefix`() {
        assertEquals(1200, NavRouteFactsParser.parse("20 minuten").remainingTimeSec)
        assertEquals(300, NavRouteFactsParser.parse("5 min").remainingTimeSec)
    }

    @Test fun `the labelled aankomst arrival alone is a shaped summary`() {
        val facts = NavRouteFactsParser.parseSummary("aankomst 19:42")
        assertEquals("19:42", facts?.arrivalTime)
        assertTrue(NavRouteFactsParser.isSummaryMarker("aankomst 19:42"))
        assertEquals("19:42", NavRouteFactsParser.parseSummary("Aankomst: 19:42")?.arrivalTime)
    }

    @Test fun `u in running text never matches as an hour unit`() {
        // No number directly before `u`: the pronoun must not become a duration.
        assertFalse(NavRouteFactsParser.parse("u op de ringweg").hasData)
        assertNull(NavRouteFactsParser.parseSummary("u op de ringweg"))
        assertFalse(NavRouteFactsParser.hasSummarySignal("u op de ringweg"))
        assertFalse(NavRouteFactsParser.parse("ziet u het bord").hasData)
    }

    @Test fun `aankomsttijd alone is not a labelled-arrival summary yet`() {
        // Pins current fail-closed behavior: the labelled-arrival table lists only `aankomst`,
        // so `aankomsttijd 19:42` opens no shaped summary (the loose parse still reads the
        // bare clock). The D4.4 capture decides whether `aankomsttijd` needs adding.
        assertNull(NavRouteFactsParser.parseSummary("aankomsttijd 19:42"))
        assertEquals("19:42", NavRouteFactsParser.parse("aankomsttijd 19:42").arrivalTime)
    }

    @Test fun `a dutch duration is a summary signal but not a shaped summary alone`() {
        assertTrue(NavRouteFactsParser.hasSummarySignal("1 uur 20 minuten"))
        assertNull(NavRouteFactsParser.parseSummary("1 uur 20 minuten"))
    }
}
