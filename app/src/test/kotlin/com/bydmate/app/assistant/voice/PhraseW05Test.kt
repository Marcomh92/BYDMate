package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.SelfEchoFilter
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-05 / CLL-07 closure gap (lane-B review F4): the self-echo rule "an accepted ringing
 * answer said after the prompt ended reaches the matcher even when its words occur in the
 * prompt; the prompt's own echo, whole or in part, does not answer" was only asserted for
 * Dutch and English. This drives the real [SelfEchoFilter], [PhraseCatalog] answer prompt
 * and [AnswerMatcher] ringing vocabulary in every one of the 12 voice languages.
 *
 * MSG-14 (one-time-code masking) and MSG-21 (Arabic question mark) are already covered by
 * `MessageTextCleanupCodeTest` and `PhraseCatalogWeatherAndReplyTest`, so they are not
 * duplicated here.
 */
class PhraseW05Test {

    private val catalog = PhraseCatalog()
    private val matcher = AnswerMatcher(catalog)

    @Test fun `CLL-07 prompt echo is dropped and the after-prompt answer passes in every language`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            val prompt = catalog.answerPrompt(language)
            val words = VoiceText.fold(prompt).split(' ').filter { it.isNotEmpty() }
            assertTrue("$language answer prompt must not be blank: '$prompt'", words.isNotEmpty())

            var now = 1_000L
            val filter = SelfEchoFilter { now }
            filter.noteSpoken(prompt)
            now = 3_000L
            filter.onPlaybackEnd()

            // Direction 1: the prompt's own echo, captured no later than the prompt's
            // end and flagged as an accepted answer, is still echo in every language —
            // including the single-word prompts ("Opnemen?", "Answer?") whose text is
            // itself a ringing-answer phrase, and multi-word prompts.
            assertTrue(
                "$language prompt echo must be dropped as echo: '$prompt'",
                filter.isEcho(prompt, captureAgeMs = 0L, acceptedAnswer = true),
            )

            // Direction 2: the driver's accepted ringing answer, captured strictly
            // after the prompt ended, is never swallowed by the prompt's words.
            val answer = catalog.ringingVocabulary(language).answer.first()
            now = 4_000L
            assertFalse(
                "$language accepted answer '$answer' after the prompt must not be echo",
                filter.isEcho(answer, captureAgeMs = 0L, acceptedAnswer = true),
            )
            assertEquals(
                "$language accepted answer must reach the ringing matcher",
                AnswerIntent.ANSWER,
                matcher.matchRinging(language, answer),
            )
        }
    }

    @Test fun `CLL-07 the same answer captured during the prompt stays echo when contained`() {
        // Dutch prompt reworded for W-05 still embeds the answer words in a longer
        // question; an echo-shaped capture during playback must not slip through just
        // because it is flagged as an accepted answer.
        var now = 1_000L
        val filter = SelfEchoFilter { now }
        filter.noteSpoken("Anna belt je. Neem je op?")
        now = 3_000L
        filter.onPlaybackEnd()

        // Captured at the prompt's end (2 s capture age at now=4 s): not strictly after
        // the end, so the exemption does not apply and the contained words are echo.
        now = 4_000L
        assertTrue(
            filter.isEcho("neem je op", captureAgeMs = 2_000L, acceptedAnswer = true),
        )
        // Said after the end it is the driver.
        assertFalse(filter.isEcho("neem op", captureAgeMs = 0L, acceptedAnswer = true))
    }
}
