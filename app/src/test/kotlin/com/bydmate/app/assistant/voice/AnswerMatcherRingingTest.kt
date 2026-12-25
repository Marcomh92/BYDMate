package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * W-05 / CLL-08 + SET-15 + SET-07 + CLL-18: the separate ringing-call vocabulary and the
 * idle-vs-prompt "be quiet" split, driven through the real [AnswerMatcher] and [PhraseCatalog].
 *
 * The ringing vocabulary must accept deliberate answer/decline phrases in every one of the 12
 * languages (Dutch and English pinned in full, word for word) and must reject bare
 * acknowledgements — a driver saying "oké" to a ringing phone neither answers nor declines it.
 * Outside a prompt, a single media word ("stil", "mute", "leise") must not map to
 * be-quiet-for-the-drive; only unambiguous phrases do, at any time.
 */
class AnswerMatcherRingingTest {

    private val catalog = PhraseCatalog()
    private val matcher = AnswerMatcher(catalog)

    // --- Catalog-driven coverage: every language, every listed phrase ---

    @Test fun `every catalog ringing phrase matches in all twelve languages`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            val ringing = catalog.ringingVocabulary(language)
            assertTrueNonEmpty(language, "ringing answer", ringing.answer)
            assertTrueNonEmpty(language, "ringing decline", ringing.decline)
            for (phrase in ringing.answer) {
                assertEquals(
                    "$language ringing answer '$phrase'",
                    AnswerIntent.ANSWER,
                    matcher.matchRinging(language, phrase),
                )
            }
            for (phrase in ringing.decline) {
                assertEquals(
                    "$language ringing decline '$phrase'",
                    AnswerIntent.DECLINE,
                    matcher.matchRinging(language, phrase),
                )
            }
            // Bare acknowledgements of the general yes list must not slip into the ringing seam
            // unless the ringing list itself deliberately contains them.
            val ringingPhrases = (ringing.answer + ringing.decline).map { it.lowercase() }.toSet()
            for (phrase in catalog.answerVocabulary(language).yes) {
                if (phrase.lowercase() !in ringingPhrases) {
                    assertNull(
                        "$language general-yes '$phrase' must not answer a ringing call",
                        matcher.matchRinging(language, phrase),
                    )
                }
            }
        }
    }

    private fun assertTrueNonEmpty(language: VoiceLanguage, label: String, phrases: List<String>) {
        org.junit.Assert.assertTrue("$language $label empty", phrases.isNotEmpty())
        org.junit.Assert.assertTrue("$language $label has blank", phrases.all { it.isNotBlank() })
    }

    // --- Dutch, in full (plan CLL-08) ---

    @Test fun `dutch ringing answer phrases answer the call`() {
        val answers = listOf(
            "ja", "opnemen", "neem op", "neem maar op", "ja, neem op", "neem hem op",
            "neem de telefoon op", "pak op", "ja graag", "beantwoorden", "ja ja",
        )
        for (phrase in answers) {
            assertEquals("NL '$phrase'", AnswerIntent.ANSWER, matcher.matchRinging(VoiceLanguage.NL, phrase))
        }
    }

    @Test fun `dutch ringing decline phrases decline the call`() {
        val declines = listOf(
            "nee", "niet opnemen", "nee, niet opnemen", "weiger", "weiger maar",
            "druk maar weg", "wegdrukken", "niet nu", "ophangen", "nee nee",
        )
        for (phrase in declines) {
            assertEquals("NL '$phrase'", AnswerIntent.DECLINE, matcher.matchRinging(VoiceLanguage.NL, phrase))
        }
    }

    @Test fun `dutch bare acknowledgements neither answer nor decline a ringing call`() {
        for (phrase in listOf("oké", "oke", "ok", "prima", "klopt", "graag", "doe maar")) {
            assertNull("NL '$phrase'", matcher.matchRinging(VoiceLanguage.NL, phrase))
        }
    }

    // --- Everyday short answers (messages-words L1) ---

    @Test fun `everyday dutch and english short answers answer or decline a ringing call`() {
        val cases = listOf(
            Triple(VoiceLanguage.NL, "ja hoor", AnswerIntent.ANSWER),
            Triple(VoiceLanguage.NL, "neem 'm op", AnswerIntent.ANSWER),
            Triple(VoiceLanguage.NL, "nee hoor", AnswerIntent.DECLINE),
            Triple(VoiceLanguage.NL, "druk weg", AnswerIntent.DECLINE),
            Triple(VoiceLanguage.EN, "yeah", AnswerIntent.ANSWER),
            Triple(VoiceLanguage.EN, "yep", AnswerIntent.ANSWER),
            Triple(VoiceLanguage.EN, "take it", AnswerIntent.ANSWER),
            Triple(VoiceLanguage.EN, "ignore", AnswerIntent.DECLINE),
        )
        for ((language, phrase, intent) in cases) {
            assertEquals("$language '$phrase'", intent, matcher.matchRinging(language, phrase))
        }
    }

    // --- messages-words L2: "stop talking" is a prompt-only word ---

    @Test fun `stop talking style phrases mean be quiet only during a prompt`() {
        val cases = listOf(
            VoiceLanguage.EN to "stop talking",
            VoiceLanguage.NL to "mond dicht",
            VoiceLanguage.NL to "hou je mond",
        )
        for ((language, phrase) in cases) {
            assertNull("idle $language '$phrase'", matcher.match(language, phrase))
            assertEquals(
                "prompt $language '$phrase'",
                AnswerIntent.BE_QUIET,
                matcher.match(language, phrase, duringPrompt = true),
            )
        }
    }

    // --- English, in full ---

    @Test fun `english ringing answer phrases answer the call`() {
        val answers = listOf(
            "yes", "answer", "pick up", "pick it up", "pick up the phone", "yes, answer",
            "answer it", "take the call", "yes please", "accept", "yes yes",
        )
        for (phrase in answers) {
            assertEquals("EN '$phrase'", AnswerIntent.ANSWER, matcher.matchRinging(VoiceLanguage.EN, phrase))
        }
    }

    @Test fun `english ringing decline phrases decline the call`() {
        val declines = listOf(
            "no", "don't answer", "do not answer", "no, don't answer", "decline", "decline it",
            "reject", "dismiss", "dismiss it", "don't pick up", "not now", "hang up", "no no",
        )
        for (phrase in declines) {
            assertEquals("EN '$phrase'", AnswerIntent.DECLINE, matcher.matchRinging(VoiceLanguage.EN, phrase))
        }
    }

    @Test fun `english bare acknowledgements neither answer nor decline a ringing call`() {
        for (phrase in listOf("okay", "ok", "sure", "right", "correct", "affirmative", "maybe")) {
            assertNull("EN '$phrase'", matcher.matchRinging(VoiceLanguage.EN, phrase))
        }
    }

    @Test fun `other languages bare acknowledgements do not ring-answer either`() {
        // RU "хорошо" and DE "genau" are general-yes words the old matcher wrongly accepted.
        assertNull(matcher.matchRinging(VoiceLanguage.RU, "хорошо"))
        assertNull(matcher.matchRinging(VoiceLanguage.RU, "ладно"))
        assertNull(matcher.matchRinging(VoiceLanguage.DE, "genau"))
        assertNull(matcher.matchRinging(VoiceLanguage.DE, "richtig"))
        assertNull(matcher.matchRinging(VoiceLanguage.DE, "okay"))
    }

    @Test fun `the general matcher still hears those words as yes - different seam different answer`() {
        assertEquals(AnswerIntent.YES, matcher.match(VoiceLanguage.NL, "klopt"))
        assertEquals(AnswerIntent.YES, matcher.match(VoiceLanguage.EN, "sure"))
        assertEquals(AnswerIntent.YES, matcher.match(VoiceLanguage.RU, "хорошо"))
    }

    // --- SET-07 / CLL-18: idle media words are not be-quiet-for-the-drive ---

    @Test fun `idle single media words do not map to be quiet`() {
        assertNull(matcher.match(VoiceLanguage.NL, "stil"))
        assertNull(matcher.match(VoiceLanguage.NL, "wees stil"))
        assertNull(matcher.match(VoiceLanguage.NL, "rustig"))
        assertNull(matcher.match(VoiceLanguage.DE, "leise"))
        assertNull(matcher.match(VoiceLanguage.DE, "ruhig"))
        assertNull(matcher.match(VoiceLanguage.DE, "still"))
        assertNull(matcher.match(VoiceLanguage.EN, "mute"))
        assertNull(matcher.match(VoiceLanguage.EN, "silence"))
        assertNull(matcher.match(VoiceLanguage.EN, "quiet"))
    }

    @Test fun `during a prompt the same short words do mean be quiet`() {
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.NL, "stil", duringPrompt = true),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.DE, "leise", duringPrompt = true),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.EN, "mute", duringPrompt = true),
        )
    }

    @Test fun `unambiguous be quiet phrases apply even when idle`() {
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.NL, "wees stil deze rit"),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.NL, "geen meldingen meer"),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.DE, "keine ansagen mehr"),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.EN, "be quiet this drive"),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.EN, "no more announcements"),
        )
        assertEquals(
            AnswerIntent.BE_QUIET,
            matcher.match(VoiceLanguage.RU, "помолчи эту поездку"),
        )
    }

    @Test fun `kazakh word for message is not a be quiet command`() {
        // "хабарлама" means "message" (plan SET-07); it must reach the agent as a normal turn.
        assertNull(matcher.match(VoiceLanguage.KK, "хабарлама"))
        assertNull(matcher.match(VoiceLanguage.KK, "хабарлама", duringPrompt = true))
    }
}
