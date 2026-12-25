package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-05 new-phrase accessors (plan section 7, W-05): every new `PhraseCatalog` key exists in
 * all 12 voice languages with no placeholder left unfilled and no English fallback, the
 * fractional break reminder uses the language decimal separator (NL `1,5 uur`), and the
 * ringing vocabulary keeps its negative words out (CLL-08 / SET-15). The write outcomes are
 * sentences for the driver, not model hints (D7), and the destination weather sentence does
 * not agree with a singular condition (D6).
 *
 * The weather tables and the MSG-21 reply-prompt question check live with their sibling
 * suite `assistant/stage/PhraseCatalogWeatherAndReplyTest.kt`; this file covers only the
 * accessors that suite does not (D-6 outcomes, nothing-to-read, offline-voice-missing,
 * closed-today, ringing negatives). The English pins below keep the no-fallback comparisons
 * from passing vacuously.
 */
class PhraseKeysW05Test {

    private val catalog = PhraseCatalog()

    private fun allKeys(language: VoiceLanguage): List<String> = listOf(
        catalog.writePending(language),
        catalog.writeFailed(language),
        catalog.outcomeUnknown(language),
        catalog.nothingToReadAloud(language),
        catalog.offlineVoiceMissing(language),
        catalog.closedToday(language, "Het station"),
    )

    @Test
    fun `every new phrase key is non-blank and placeholder-free in all twelve languages`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            for (key in allKeys(language)) {
                assertTrue("$language key must not be blank", key.isNotBlank())
                assertFalse("$language key still has a placeholder: $key", key.contains("{"))
            }
        }
    }

    @Test
    fun `no non-english language falls back to the english new phrase`() {
        for (language in VoiceLanguage.entries) {
            if (language == VoiceLanguage.EN) continue
            val english = allKeys(VoiceLanguage.EN)
            val localized = allKeys(language)
            for ((en, local) in english.zip(localized)) {
                assertFalse("$language falls back to English '$en'", local == en)
            }
        }
    }

    @Test
    fun `english new phrases are pinned so the fallback comparisons cannot pass vacuously`() {
        assertEquals("Still working on it. I'll let you know.", catalog.writePending(VoiceLanguage.EN))
        assertEquals(
            "There's nothing to read aloud; it's on your phone.",
            catalog.nothingToReadAloud(VoiceLanguage.EN),
        )
        assertEquals(
            "The offline voice isn't downloaded yet. Download it in settings.",
            catalog.offlineVoiceMissing(VoiceLanguage.EN),
        )
    }

    // D7: these are spoken to the driver, so no instruction for the model and no talk of a
    // change (a failed call answer changes nothing by design).
    @Test
    fun `D7 pending and failed phrases carry no model instruction`() {
        val dutch = catalog.writePending(VoiceLanguage.NL) + " " + catalog.writeFailed(VoiceLanguage.NL)
        val english = catalog.writePending(VoiceLanguage.EN) + " " + catalog.writeFailed(VoiceLanguage.EN)
        for (hint in listOf("herhaal", "de app", "gewijzigd", "verstuurd")) {
            assertFalse("NL '$hint' is model-hint wording: $dutch", dutch.lowercase().contains(hint))
        }
        for (hint in listOf("repeat", "the app", "nothing was changed", "sent")) {
            assertFalse("EN '$hint' is model-hint wording: $english", english.lowercase().contains(hint))
        }
    }

    @Test
    fun `D6 a plural weather condition gets no singular verb`() {
        val singularVerbs = mapOf(
            VoiceLanguage.NL to "wordt",
            VoiceLanguage.DE to "wird",
            VoiceLanguage.RU to "ожидается",
            VoiceLanguage.UK to "очікується",
            VoiceLanguage.ES to "se espera",
        )
        for ((language, verb) in singularVerbs) {
            val sentence = catalog.destinationWeather(language, "Utrecht", "zware regenbuien")

            assertTrue("$language keeps place and condition: $sentence", sentence.contains("Utrecht"))
            assertTrue("$language keeps place and condition: $sentence", sentence.contains("zware regenbuien"))
            assertFalse("$language: singular '$verb' breaks a plural: $sentence", sentence.lowercase().contains(verb))
        }
    }

    @Test
    fun `parameterised phrases carry their argument in every language`() {
        for (language in VoiceLanguage.entries) {
            assertTrue(
                "$language closedToday must carry the place",
                catalog.closedToday(language, "Zzplacezz").contains("Zzplacezz"),
            )
        }
    }

    @Test
    fun `dutch break reminder uses the decimal comma and english the decimal point`() {
        val dutch = catalog.breakReminder(VoiceLanguage.NL, 1.5f)
        assertTrue("NL fractional hours must read '1,5 uur': $dutch", dutch.contains("1,5 uur"))
        assertFalse("NL must not use the English decimal point", dutch.contains("1.5"))

        val english = catalog.breakReminder(VoiceLanguage.EN, 1.5f)
        assertTrue("EN fractional hours must use a decimal point: $english", english.contains("1.5"))
        assertFalse("EN must not use a decimal comma", english.contains("1,5"))

        // Whole hours stay plain integers in both languages.
        assertTrue(catalog.breakReminder(VoiceLanguage.NL, 2).contains("2 uur"))
        assertTrue(catalog.breakReminder(VoiceLanguage.EN, 2).contains("2"))
    }

    @Test
    fun `dutch ringing vocabulary answers and declines only on its own words`() {
        val ringing = catalog.ringingVocabulary(VoiceLanguage.NL)
        // The exact Dutch ringing sets (CLL-08 / SET-15): generic affirmations are NOT answers.
        for (word in listOf("ja", "opnemen", "neem op", "neem maar op", "ja, neem op", "ja graag")) {
            assertTrue("NL ringing answer must contain '$word'", word in ringing.answer)
        }
        for (word in listOf("nee", "niet opnemen", "weiger", "niet nu", "ophangen")) {
            assertTrue("NL ringing decline must contain '$word'", word in ringing.decline)
        }
        for (word in listOf("oké", "oke", "ok", "prima", "klopt", "graag", "doe maar")) {
            assertFalse("generic '$word' must not answer a ringing call", word in ringing.answer)
            assertFalse("generic '$word' must not decline a ringing call", word in ringing.decline)
        }
        // The two sides never overlap in any language.
        for (language in VoiceLanguage.entries) {
            val vocab = catalog.ringingVocabulary(language)
            assertTrue("$language ringing answer set must not be empty", vocab.answer.isNotEmpty())
            assertTrue("$language ringing decline set must not be empty", vocab.decline.isNotEmpty())
            assertTrue(
                "$language ringing sets must be disjoint",
                vocab.answer.intersect(vocab.decline.toSet()).isEmpty(),
            )
        }
    }
}
