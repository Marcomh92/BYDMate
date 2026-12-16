package com.bydmate.app.agent.place

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Adversarial contract of [OpeningHoursParser]: a parseable today yields today's line, anything
 * the parser cannot prove yields null ("unknown"), never an invented "closed".
 */
class OpeningHoursParserTest {

    private fun monday(): Calendar =
        Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, Calendar.MONDAY) }

    private fun sunday(): Calendar =
        Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY) }

    private fun wednesday(): Calendar =
        Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, Calendar.WEDNESDAY) }

    @Test
    fun `empty and blank inputs are unknown`() {
        assertNull(OpeningHoursParser.today("", monday()))
        assertNull(OpeningHoursParser.today("   ", monday()))
        assertNull(OpeningHoursParser.today("; ;", monday()))
    }

    @Test
    fun `garbage without a day is unknown`() {
        assertNull(OpeningHoursParser.today("open daily", monday()))
        assertNull(OpeningHoursParser.today("Mo-Fr", monday()))
    }

    @Test
    fun `24-7 tag is always open regardless of case`() {
        assertEquals("круглосуточно", OpeningHoursParser.today("24/7", monday()))
        assertEquals("круглосуточно", OpeningHoursParser.today("24/7", sunday()))
    }

    @Test
    fun `weekday range covering today returns the en-dash line`() {
        assertEquals("09:00–18:00", OpeningHoursParser.today("Mo-Fr 09:00-18:00", monday()))
        assertEquals("09:00–18:00", OpeningHoursParser.today("Mo-Fr 09:00-18:00", wednesday()))
    }

    @Test
    fun `hours without leading zero are zero-padded`() {
        assertEquals("09:00–18:00", OpeningHoursParser.today("Mo 9:00-18:00", monday()))
    }

    @Test
    fun `multiple ranges join with comma`() {
        assertEquals(
            "09:00–12:00, 13:00–18:00",
            OpeningHoursParser.today("Mo 09:00-12:00, 13:00-18:00", monday()),
        )
    }

    @Test
    fun `day list matches any listed day`() {
        assertEquals("10:00–14:00", OpeningHoursParser.today("Mo,We,Fr 10:00-14:00", wednesday()))
    }

    @Test
    fun `week-wrapping range covers the weekend`() {
        // Regression for BUG-011 (fixed 2026-12-15): wrapping ranges must cross Saturday into
        // Sunday; see known_issues/fixed/BUG-011-opening-hours-week-wrap-skips-sunday.md.
        // The third assertion is a plain non-matching-day check, unrelated to BUG-011.
        assertEquals("10:00–20:00", OpeningHoursParser.today("Fr-Mo 10:00-20:00", sunday()))
        assertEquals("10:00–20:00", OpeningHoursParser.today("Fr-Mo 10:00-20:00", monday()))
        assertEquals("закрыто", OpeningHoursParser.today("Sa-Su 10:00-20:00", wednesday()))
    }

    @Test
    fun `fully parsed schedule missing today is closed`() {
        assertEquals("закрыто", OpeningHoursParser.today("Mo-Fr 09:00-18:00", sunday()))
    }

    @Test
    fun `off and closed rules are closed, not unknown`() {
        assertEquals("закрыто", OpeningHoursParser.today("Mo-Su 09:00-18:00; Su off", sunday()))
        assertEquals("закрыто", OpeningHoursParser.today("Su closed", sunday()))
    }

    @Test
    fun `per-day 24-7 wins for that day`() {
        assertEquals("круглосуточно", OpeningHoursParser.today("Mo 24/7; Tu 09:00-18:00", monday()))
        assertEquals("09:00–18:00", OpeningHoursParser.today("Mo 24/7; Tu 09:00-18:00", tuesday()))
    }

    @Test
    fun `invalid time on today's rule is unknown, never closed`() {
        assertNull(OpeningHoursParser.today("Mo 25:00-26:00", monday()))
        assertNull(OpeningHoursParser.today("Mo 09:00-18:60", monday()))
        assertNull(OpeningHoursParser.today("Mo 24:30-25:00", monday()))
    }

    @Test
    fun `skipped rule that may cover today poisons a parsed schedule`() {
        // A dated exception the parser cannot decode: Monday's line might be wrong, so no line.
        assertNull(OpeningHoursParser.today("Mo-Fr 09:00-18:00; 2024 Dec 25 off", monday()))
    }

    @Test
    fun `skipped rule for another day does not poison today`() {
        assertEquals(
            "09:00–18:00",
            OpeningHoursParser.today("Mo-Fr 09:00-18:00; Sa-Su 25:00-26:00", monday()),
        )
    }

    @Test
    fun `later open rule reopens the day`() {
        assertEquals("10:00–14:00", OpeningHoursParser.today("Su off; Su 10:00-14:00", sunday()))
    }

    @Test
    fun `duplicate ranges collapse to one line`() {
        assertEquals(
            "09:00–12:00",
            OpeningHoursParser.today("Mo 09:00-12:00; Mo 09:00-12:00", monday()),
        )
    }

    @Test
    fun `public-holiday-only rules are unknown`() {
        assertNull(OpeningHoursParser.today("PH off", monday()))
        assertNull(OpeningHoursParser.today("PH 10:00-12:00", monday()))
    }

    @Test
    fun `public-holiday token never matches a weekday`() {
        assertEquals("09:00–18:00", OpeningHoursParser.today("Mo 09:00-18:00; PH off", monday()))
    }

    private fun tuesday(): Calendar =
        Calendar.getInstance().apply { set(Calendar.DAY_OF_WEEK, Calendar.TUESDAY) }
}
