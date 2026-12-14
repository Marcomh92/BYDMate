package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the clause-level resume ledger: 0 words skipped, at most one clause repeated (A5). */
class RecoveryLedgerTest {

    // Cumulative half-open offsets like the real segmenter emits: each clause ends where
    // the next begins. The ledger itself only reads id/text, but the shape keeps the
    // fixtures honest about what a segmenter hands it.
    private fun clauses(vararg texts: String): List<SpeechClause> {
        var offset = 0
        return texts.mapIndexed { i, text ->
            SpeechClause(id = i, text = text, charStart = offset, charEnd = offset + text.length, sentenceIndex = 0)
                .also { offset += text.length }
        }
    }

    @Test
    fun `an empty ledger resumes past the end with no remaining text`() {
        val ledger = RecoveryLedger(emptyList(), sampleRate = 48_000)
        val point = ledger.resumePoint(playedFrames = 0)
        assertEquals(ResumePoint(0, 0), point)
        assertEquals("", ledger.remainingText(point))
    }

    @Test
    fun `a fresh reply resumes at the first clause with the whole text remaining`() {
        val ledger = RecoveryLedger(
            clauses("Eerste zin voor de test.", "Tweede zin voor de test."),
            sampleRate = 24_000,
        )
        val point = ledger.resumePoint(playedFrames = 0)
        assertEquals(ResumePoint(0, 0), point)
        assertEquals(
            "Eerste zin voor de test. Tweede zin voor de test.",
            ledger.remainingText(point),
        )
    }

    @Test
    fun `a fully heard reply resumes past the end with no remaining text`() {
        val ledger = RecoveryLedger(
            clauses("Eerste zin voor de test.", "Tweede zin voor de test."),
            sampleRate = 24_000,
        )
        // One second of 24 kHz audio per clause, cumulative from the utterance start.
        ledger.onClauseComplete(0, endFrame = 24_000)
        ledger.onClauseComplete(1, endFrame = 48_000)
        val point = ledger.resumePoint(playedFrames = 48_000)
        assertEquals(ResumePoint(2, 0), point)
        assertEquals("", ledger.remainingText(point))
    }

    @Test
    fun `a partial first clause repeats the clause and skips nothing`() {
        val ledger = RecoveryLedger(
            clauses("Eerste zin voor de test.", "Tweede zin voor de test."),
            sampleRate = 24_000,
        )
        ledger.onClauseComplete(0, endFrame = 24_000)
        // Half a second of the first clause sounded: the whole clause repeats, the rest follows.
        val point = ledger.resumePoint(playedFrames = 12_000)
        assertEquals(ResumePoint(0, 0), point)
        assertEquals(
            "Eerste zin voor de test. Tweede zin voor de test.",
            ledger.remainingText(point),
        )
    }

    @Test
    fun `a finished first clause resumes at the second without replaying it`() {
        val ledger = RecoveryLedger(
            clauses("Eerste zin voor de test.", "Tweede zin voor de test."),
            sampleRate = 24_000,
        )
        ledger.onClauseComplete(0, endFrame = 24_000)
        ledger.onClauseComplete(1, endFrame = 48_000, wordTimings = null)
        val point = ledger.resumePoint(playedFrames = 24_000)
        assertEquals(ResumePoint(1, 0), point)
        assertEquals("Tweede zin voor de test.", ledger.remainingText(point))
    }

    @Test
    fun `word timings narrow a mid-reply resume to the first unheard word`() {
        val ledger = RecoveryLedger(
            clauses("Eerste zin voor de test.", "Tweede zin voor de test."),
            sampleRate = 24_000,
        )
        val timings = listOf(
            WordTiming(charIndex = 0, startMs = 0, endMs = 400),
            WordTiming(charIndex = 7, startMs = 400, endMs = 800),
            WordTiming(charIndex = 11, startMs = 800, endMs = 1_200),
        )
        ledger.onClauseComplete(0, endFrame = 24_000, wordTimings = timings)
        ledger.onClauseComplete(1, endFrame = 48_000, wordTimings = timings)
        // 1.5 s sounded (36_000 frames at 24 kHz): the first clause was fully heard and half
        // of the second (500 ms into it) — "zin" was only partly heard, so the resume
        // repeats it from its start (char 7) instead of skipping its unheard tail.
        val point = ledger.resumePoint(playedFrames = 36_000)
        assertEquals(ResumePoint(1, 7), point)
        assertEquals("zin voor de test.", ledger.remainingText(point))
    }

    @Test
    fun `a completion arriving out of order still resumes at the first unheard clause`() {
        val texts = arrayOf("Eerste zin voor de test.", "Tweede zin voor de test.")
        val ledger = RecoveryLedger(clauses(*texts), sampleRate = 24_000)
        // Only the second clause reported complete: the first is still unheard, so the
        // resume repeats it and nothing is skipped.
        ledger.onClauseComplete(1, endFrame = 48_000)
        val point = ledger.resumePoint(playedFrames = 0)
        assertEquals(ResumePoint(0, 0), point)
        assertEquals(texts.joinToString(" "), ledger.remainingText(point))
    }

    @Test
    fun `a resume at frame zero starts at the clause head`() {
        val clause = "Eerste zin voor de test."
        val ledger = RecoveryLedger(listOf(clauses(clause).single()), sampleRate = 48_000)
        ledger.onClauseComplete(
            0,
            endFrame = 48_000,
            wordTimings = listOf(WordTiming(charIndex = 0, startMs = 0, endMs = 400)),
        )
        val point = ledger.resumePoint(playedFrames = 0)
        assertEquals(ResumePoint(0, 0), point)
        assertEquals(clause, ledger.remainingText(point))
    }

    @Test
    fun `completions for unknown clause ids are ignored`() {
        val ledger = RecoveryLedger(clauses("Eerste zin voor de test."), sampleRate = 24_000)
        ledger.onClauseComplete(99, endFrame = 24_000)
        assertEquals(ResumePoint(0, 0), ledger.resumePoint(playedFrames = 0))
    }

    @Test
    fun `a non-positive sample rate is rejected`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            RecoveryLedger(clauses("tekst"), sampleRate = 0)
        }
        assertTrue(error.message!!.contains("sample rate"))
    }

    @Test
    fun `a negative sample rate is rejected`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            RecoveryLedger(clauses("tekst"), sampleRate = -44_100)
        }
        assertTrue(error.message!!.contains("sample rate"))
    }

    @Test
    fun `remaining text never drops a clause after several completions`() {
        val texts = listOf(
            "Eerste zin voor de test.",
            "Tweede zin voor de test.",
            "Derde zin voor de test.",
        )
        val ledger = RecoveryLedger(clauses(*texts.toTypedArray()), sampleRate = 24_000)
        ledger.onClauseComplete(0, endFrame = 24_000)
        ledger.onClauseComplete(1, endFrame = 48_000)
        val point = ledger.resumePoint(playedFrames = 30_000)
        assertEquals(ResumePoint(1, 0), point)
        assertEquals(
            "Tweede zin voor de test. Derde zin voor de test.",
            ledger.remainingText(point),
        )
    }
}
