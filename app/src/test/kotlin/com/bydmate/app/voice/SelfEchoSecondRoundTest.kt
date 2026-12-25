package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** Take-over second round, voice-calls M-B: the tail-echo boundary of [SelfEchoFilter]. */
class SelfEchoSecondRoundTest {

    private val detectorDelayMs = (GigaAmAsrEngine.VAD_MIN_SPEECH_SEC * 1_000).toLong()

    /** Whether [transcript], whose speech really started [afterEndMs] after the prompt, is dropped. */
    private fun isEcho(transcript: String, afterEndMs: Long): Boolean {
        var now = 1_000L
        val filter = SelfEchoFilter { now }
        filter.noteSpoken("Anna belt je. Neem je op?")
        now = PROMPT_END_MS
        filter.onPlaybackEnd()
        now = PROMPT_END_MS + 2_000L
        // The detector reports speech only after its delay: its age is that much younger.
        val reportedAgeMs = now - (PROMPT_END_MS + afterEndMs) - detectorDelayMs
        return filter.isEcho(transcript, acceptedAnswer = true, speechStartedAgeMs = reportedAgeMs)
    }

    @Test
    fun `M-B the prompt's last words are an echo up to 299 ms after it ended and not at 301`() {
        assertEquals(listOf(true, false), listOf(isEcho("je op", 299L), isEcho("je op", 301L)))
    }

    @Test
    fun `M-B words from the prompt's tail that are not its ending still answer at once`() {
        assertEquals(false, isEcho("neem je", 0L))
    }

    private companion object {
        const val PROMPT_END_MS = 3_000L
    }
}
