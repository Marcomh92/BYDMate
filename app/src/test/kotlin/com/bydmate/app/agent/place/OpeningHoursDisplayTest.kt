package com.bydmate.app.agent.place

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Presentation contract of [OpeningHoursDisplay] (BUG-012).
 *
 * The parser's raw tokens stay stable for the model JSON (`закрыто`, `круглосуточно`, en-dash
 * ranges); only the card and choice-row layers swap the two status words for the localized
 * labels passed in. Time ranges — including the parser's U+2013 en dash — and anything the
 * parser did not produce must pass through byte-identical.
 *
 * Adversary notes (T2: every status branch + separator/passthrough boundaries):
 * - a closed part inside a comma mixture must localize while neighboring ranges stay intact;
 *   localizing the whole line instead would corrupt the ranges.
 * - an ASCII hyphen range is not a parser token (the parser emits U+2013): it must pass
 *   through rather than be mistaken for a status word.
 * - provider free text must survive untouched — display never invents hours.
 * Consciously skipped: parser output shapes (owned by OpeningHoursParserTest, untouched).
 */
class OpeningHoursDisplayTest {

    @Test
    fun `closed token becomes the localized label`() {
        assertEquals("closed", OpeningHoursDisplay.localize("закрыто", "closed", "open 24/7"))
    }

    @Test
    fun `always token becomes the localized label`() {
        assertEquals("open 24/7", OpeningHoursDisplay.localize("круглосуточно", "closed", "open 24/7"))
    }

    @Test
    fun `time range passes through with the en dash intact`() {
        assertEquals(
            "09:00–18:00",
            OpeningHoursDisplay.localize("09:00–18:00", "closed", "open 24/7"),
        )
    }

    @Test
    fun `ascii hyphen range is not a status word and passes through`() {
        assertEquals(
            "09:00-18:00",
            OpeningHoursDisplay.localize("09:00-18:00", "closed", "open 24/7"),
        )
    }

    @Test
    fun `comma mixture localizes only the closed part`() {
        assertEquals(
            "09:00–12:00, closed",
            OpeningHoursDisplay.localize("09:00–12:00, закрыто", "closed", "open 24/7"),
        )
    }

    @Test
    fun `comma mixture of ranges passes through`() {
        assertEquals(
            "09:00–12:00, 13:00–18:00",
            OpeningHoursDisplay.localize("09:00–12:00, 13:00–18:00", "closed", "open 24/7"),
        )
    }

    @Test
    fun `line with both status tokens localizes each of them`() {
        assertEquals(
            "closed, open 24/7",
            OpeningHoursDisplay.localize("закрыто, круглосуточно", "closed", "open 24/7"),
        )
    }

    @Test
    fun `multi-range mixture with a trailing status localizes only the status`() {
        assertEquals(
            "09:00–12:00, 13:00–18:00, closed",
            OpeningHoursDisplay.localize(
                "09:00–12:00, 13:00–18:00, закрыто",
                "closed",
                "open 24/7",
            ),
        )
    }

    @Test
    fun `unknown provider text passes through untouched`() {
        assertEquals(
            "call ahead",
            OpeningHoursDisplay.localize("call ahead", "closed", "open 24/7"),
        )
    }

    @Test
    fun `empty hours stay empty`() {
        assertEquals("", OpeningHoursDisplay.localize("", "closed", "open 24/7"))
    }

    @Test
    fun `statusOf classifies the two tokens and defaults anything else to times`() {
        assertEquals(OpeningHoursStatus.CLOSED, OpeningHoursParser.statusOf("закрыто"))
        assertEquals(OpeningHoursStatus.ALWAYS, OpeningHoursParser.statusOf("круглосуточно"))
        assertEquals(OpeningHoursStatus.TIMES, OpeningHoursParser.statusOf("09:00–18:00"))
        assertEquals(OpeningHoursStatus.TIMES, OpeningHoursParser.statusOf("call ahead"))
    }
}

// Logic Verified: closed/always/range/en-dash/mixture/unknown/empty localization; statusOf
// classification incl. the TIMES default.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (pure unit, no doubles).
// Review Status: not yet reviewed.
