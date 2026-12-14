package com.bydmate.app.voice.online

/** Where playback has to resume: [clauseIndex] into the clause list, [charOffset] into its text. */
data class ResumePoint(val clauseIndex: Int, val charOffset: Int)

/**
 * Tracks which clause is currently audible while an utterance streams.
 *
 * Frame coordinate: every frame value passed to this ledger ([onClauseComplete]'s `endFrame` and
 * [resumePoint]'s `playedFrames`) is cumulative and zero-based from the START of this ledger's
 * utterance — the sum of all clause durations in playback order. A caller that plays each clause
 * as its own stream (see [com.bydmate.app.voice.StreamProgress], whose frames are relative to one
 * stream call) converts by adding the frames already settled before that clause.
 *
 * Playback is serial, so every clause whose end frame is at or below the played frame count has
 * been fully heard. The first clause that is not fully heard is the resume point; [charOffset]
 * narrows it to a word when the provider supplied word timings, else the whole clause is repeated.
 *
 * Invariant: [remainingText] never skips text — it concatenates the unplayed clauses in order.
 * Pure JVM, no Android types.
 */
class RecoveryLedger(private val clauses: List<SpeechClause>, private val sampleRate: Int) {
    init {
        require(sampleRate > 0) { "sample rate must be positive" }
    }

    private val endFrames = LongArray(clauses.size) { -1L }
    private val timings = arrayOfNulls<List<WordTiming>>(clauses.size)

    /**
     * Records that [clauseId] was fully synthesized, ending at cumulative [endFrame].
     * [wordTimings], when the backend supplied alignment, are the clause's [WordTiming] list
     * (character and time offsets relative to that clause) and let a partial resume narrow to a
     * word; pass null when the provider gives no timing.
     */
    fun onClauseComplete(clauseId: Int, endFrame: Long, wordTimings: List<WordTiming>? = null) {
        val index = clauses.indexOfFirst { it.id == clauseId }
        if (index < 0) return
        endFrames[index] = endFrame
        if (!wordTimings.isNullOrEmpty()) timings[index] = wordTimings
    }

    /**
     * First clause whose audio is not fully played. When every clause was heard, returns one past
     * the end. A partially played clause with word timings resumes at the first unheard word.
     * [playedFrames] uses the utterance-cumulative coordinate described in the class doc.
     */
    fun resumePoint(playedFrames: Long): ResumePoint {
        for (index in clauses.indices) {
            val end = endFrames[index]
            if (end < 0 || end > playedFrames) {
                val offset = wordOffset(index, playedFrames)
                return ResumePoint(index, offset)
            }
        }
        return ResumePoint(clauses.size, 0)
    }

    /** Text from [point] to the end of the utterance, joined with single spaces. */
    fun remainingText(point: ResumePoint): String {
        val start = point.clauseIndex.coerceIn(0, clauses.size)
        if (start >= clauses.size) return ""
        return buildString {
            for (index in start until clauses.size) {
                val text = clauses[index].text
                val piece = if (index == start) text.substring(point.charOffset.coerceIn(0, text.length)) else text
                if (piece.isBlank()) continue
                if (isNotEmpty()) append(' ')
                append(piece)
            }
        }
    }

    private fun wordOffset(index: Int, playedFrames: Long): Int {
        val words = timings[index] ?: return 0
        val clauseStart = if (index == 0) 0L else endFrames[index - 1].coerceAtLeast(0L)
        val elapsedFrames = (playedFrames - clauseStart).coerceAtLeast(0L)
        val playedMs = elapsedFrames * 1_000L / sampleRate
        val unheard = words.firstOrNull { it.endMs > playedMs } ?: return 0
        return unheard.charIndex.coerceIn(0, clauses[index].text.length)
    }
}
