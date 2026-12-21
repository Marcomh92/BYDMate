package com.bydmate.app.navdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4.3: the Dutch arrival phrases code [NavManeuverCodes.GAODE_ARRIVE] as the last, fail-closed
 * competitor step. Bounded matching only: a phrase inside a longer word reads nothing, and an
 * unmatched foreign text stays 0 instead of guessing.
 */
class NavManeuverDutchTest {

    private fun gaode(text: String?) = NavManeuverCodes.fromA11yDescription(text)

    @Test fun `every dutch arrival phrase codes arrive`() {
        for (phrase in listOf(
            "aankomst",
            "aankomsttijd",
            "aangekomen",
            "bestemming",
            "bestemming bereikt",
            "u bent aangekomen",
            "arrive",
        )) {
            assertEquals(phrase, NavManeuverCodes.GAODE_ARRIVE, gaode(phrase))
        }
    }

    @Test fun `a dutch arrival with its clock codes arrive`() {
        assertEquals(NavManeuverCodes.GAODE_ARRIVE, gaode("aankomst 19:42"))
        assertEquals(NavManeuverCodes.GAODE_ARRIVE, gaode("Aankomst"))
    }

    @Test fun `a dutch arrival stem inside a longer word codes nothing`() {
        assertEquals(0, gaode("aankomsttijden"))
        assertEquals(0, gaode("bestemmingen"))
        assertEquals(0, gaode("xaankomst"))
    }

    @Test fun `an unread german maneuver stays zero`() {
        // Fail-closed pin: the NL arrival step must not turn an unknown language into a guess.
        assertEquals(0, gaode("Rechts abbiegen"))
    }

    @Test fun `an earlier reading still wins over the dutch arrival step`() {
        assertEquals(NavManeuverCodes.GAODE_LEFT, gaode("Turn left"))
        assertEquals(NavManeuverCodes.GAODE_RIGHT, gaode("Turn right"))
        // Priority pin: inputs BOTH the English step and the NL arrival step can read must
        // keep the English maneuver — moving NL_ARRIVE before fromEnglish would flip these.
        assertEquals(NavManeuverCodes.GAODE_LEFT, gaode("Turn left · aankomst 19:42"))
        assertEquals(NavManeuverCodes.GAODE_RIGHT, gaode("Turn right bestemming"))
    }

    @Test fun `the matched phrase for a dutch arrival names the arrival word`() {
        val matched = NavManeuverCodes.matchedPhrase("aankomst 19:42")
        assertTrue("matched phrase must name aankomst, was: $matched", matched != null && matched.contains("aankomst"))
        assertNull(NavManeuverCodes.matchedPhrase("Rechts abbiegen"))
    }

    @Test fun `dutch pattern words join the vocabulary without losing english words`() {
        assertTrue(NavManeuverCodes.isVocabularyWord("aankomst"))
        assertTrue(NavManeuverCodes.isVocabularyWord("uur"))
        assertTrue(NavManeuverCodes.isVocabularyWord("minuten"))
        assertTrue(NavManeuverCodes.isVocabularyWord("left"))
    }
}
