package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.AnswerVocabulary
import com.bydmate.app.voice.VoiceLanguage
import java.io.File
import java.text.Normalizer
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U6 (plan Section 4.7.3): every v3 phrase key exists in all 12 voice languages, and
 * [AnswerMatcher] recognizes the catalog vocabulary in all 12, normalized for case,
 * punctuation, diacritics and fillers, while rejecting near misses.
 */
class AnswerMatcherTest {

    private val catalog = PhraseCatalog()
    private val matcher = AnswerMatcher(catalog)

    private fun categories(vocabulary: AnswerVocabulary): List<Pair<AnswerIntent, List<String>>> = listOf(
        AnswerIntent.ANSWER to vocabulary.answer,
        AnswerIntent.DECLINE to vocabulary.decline,
        AnswerIntent.HANG_UP to vocabulary.hangUp,
        AnswerIntent.YES to vocabulary.yes,
        AnswerIntent.NO to vocabulary.no,
        AnswerIntent.BE_QUIET to vocabulary.beQuiet,
    )

    @Test
    fun `every v3 phrase key exists in all twelve languages`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            assertTrue("$language reminder blank", catalog.reminder(language, "X").isNotBlank())
            assertTrue("$language earlierReminder blank", catalog.earlierReminder(language, "X").isNotBlank())
            assertTrue("$language reminderSaved blank", catalog.reminderSaved(language).isNotBlank())
            assertTrue("$language replyPrompt blank", catalog.replyPrompt(language).isNotBlank())
            assertTrue("$language messageSent blank", catalog.messageSent(language).isNotBlank())
            assertTrue("$language calendarAdded blank", catalog.calendarAdded(language).isNotBlank())
            assertTrue("$language saved blank", catalog.saved(language).isNotBlank())
            assertTrue("$language calendarMoved blank", catalog.calendarMoved(language).isNotBlank())
            assertTrue("$language calendarCancelled blank", catalog.calendarCancelled(language).isNotBlank())
            assertTrue(
                "$language incomingCall blank",
                catalog.incomingCallAnnouncement(language, "Anna").isNotBlank(),
            )
            assertTrue("$language answerPrompt blank", catalog.answerPrompt(language).isNotBlank())
            assertTrue(
                "$language missedCall blank",
                catalog.missedCallAnnouncement(language, "Anna").isNotBlank(),
            )
            assertTrue("$language beQuietAck blank", catalog.beQuietAck(language).isNotBlank())
            assertTrue("$language briefingFallback blank", catalog.briefingFallback(language).isNotBlank())
            assertTrue("$language linkWord blank", catalog.linkWord(language).isNotBlank())
            assertTrue("$language codeWord blank", catalog.codeWord(language).isNotBlank())
            assertTrue(
                "$language code keywords empty",
                catalog.oneTimeCodeKeywords(language).isNotEmpty(),
            )
            val vocabulary = catalog.answerVocabulary(language)
            for ((intent, phrases) in categories(vocabulary)) {
                assertTrue("$language $intent vocabulary empty", phrases.isNotEmpty())
                assertTrue("$language $intent has a blank phrase", phrases.all { it.isNotBlank() })
            }
            assertTrue("$language fillers empty", vocabulary.fillers.isNotEmpty())
        }
    }

    @Test
    fun `matcher recognizes every catalog phrase in every language`() {
        for (language in VoiceLanguage.entries) {
            val vocabulary = catalog.answerVocabulary(language)
            for ((intent, phrases) in categories(vocabulary)) {
                for (phrase in phrases) {
                    assertEquals(
                        "$language '$phrase' should be $intent",
                        intent,
                        matcher.match(language, phrase),
                    )
                }
            }
        }
    }

    @Test
    fun `uppercase round trip holds in every language including Turkish`() {
        for (language in VoiceLanguage.entries) {
            val vocabulary = catalog.answerVocabulary(language)
            for ((intent, phrases) in categories(vocabulary)) {
                for (phrase in phrases) {
                    assertEquals(
                        "$language uppercase '$phrase'",
                        intent,
                        matcher.match(language, phrase.uppercase(Locale.ROOT)),
                    )
                    assertEquals(
                        "$language capitalized '$phrase'",
                        intent,
                        matcher.match(language, phrase.replaceFirstChar { it.uppercase(Locale.ROOT) }),
                    )
                }
            }
        }
    }

    @Test
    fun `punctuation diacritic and filler variants still match`() {
        for (language in VoiceLanguage.entries) {
            val vocabulary = catalog.answerVocabulary(language)
            val filler = vocabulary.fillers.firstOrNull { it.isNotBlank() }
            for ((intent, phrases) in categories(vocabulary)) {
                val phrase = phrases.first()
                assertEquals(intent, matcher.match(language, "  $phrase.  "))
                assertEquals(intent, matcher.match(language, "$phrase!"))
                assertEquals(intent, matcher.match(language, unaccented(phrase)))
                if (filler != null) {
                    assertEquals(intent, matcher.match(language, "$filler $phrase"))
                    assertEquals(intent, matcher.match(language, "$phrase $filler"))
                }
            }
        }
    }

    @Test
    fun `near misses blank and filler-only utterances return null`() {
        for (language in VoiceLanguage.entries) {
            val vocabulary = catalog.answerVocabulary(language)
            assertNull(matcher.match(language, ""))
            assertNull(matcher.match(language, "   "))
            assertNull(matcher.match(language, "zzzzqqqq"))
            val phrase = vocabulary.yes.first()
            assertNull(matcher.match(language, "$phrase $phrase"))
            assertNull(matcher.match(language, "${phrase}x"))
            assertNull(matcher.match(language, "x$phrase"))
            for (filler in vocabulary.fillers) {
                assertNull("$language filler-only '$filler'", matcher.match(language, filler))
            }
        }
    }

    @Test
    fun `affirmative and negative groupings are stable`() {
        assertTrue(AnswerIntent.ANSWER.isAffirmative)
        assertTrue(AnswerIntent.YES.isAffirmative)
        assertTrue(AnswerIntent.DECLINE.isNegative)
        assertTrue(AnswerIntent.NO.isNegative)
        assertNull(matcher.match(VoiceLanguage.EN, "maybe"))
        assertNotNull(matcher.match(VoiceLanguage.EN, "yes"))
    }

    @Test
    fun `turkish dotted and dotless I uppercase forms still match`() {
        val turkish = Locale.forLanguageTag("tr")
        val vocabulary = catalog.answerVocabulary(VoiceLanguage.TR)
        for ((intent, phrases) in categories(vocabulary)) {
            for (phrase in phrases) {
                assertEquals(intent, matcher.match(VoiceLanguage.TR, phrase.uppercase(turkish)))
                assertEquals(
                    intent,
                    matcher.match(VoiceLanguage.TR, unaccented(phrase.uppercase(turkish))),
                )
            }
        }
        // Explicit dotted-I/raw dotless-i spellings of a catalog phrase.
        val yes = vocabulary.yes.first()
        assertEquals(
            AnswerIntent.YES,
            matcher.match(VoiceLanguage.TR, yes.uppercase(turkish).replace('I', '\u0130')),
        )
        assertEquals(
            AnswerIntent.YES,
            matcher.match(VoiceLanguage.TR, yes.lowercase(turkish).replace('i', '\u0131')),
        )
    }

    @Test
    fun `new catalog file is in the no-Cyrillic allowlist`() {
        val guard = File("src/test/kotlin/com/bydmate/app/assistant/guards/AssistantNoCyrillicTest.kt")
            .takeIf { it.isFile }
            ?: File("app/src/test/kotlin/com/bydmate/app/assistant/guards/AssistantNoCyrillicTest.kt")
        assertTrue("AssistantNoCyrillicTest.kt not found", guard.isFile)
        val text = guard.readText()
        // Exact set-entry membership, not a bare substring mention anywhere in the file.
        val entries = text.lineSequence().map { it.trim() }.toSet()
        assertTrue(
            "localizationDataFiles must contain the catalog entry",
            entries.contains("\"voice/AssistantPhraseText.kt\","),
        )
    }

    private fun unaccented(text: String): String =
        Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace('\u0131', 'i')
}
