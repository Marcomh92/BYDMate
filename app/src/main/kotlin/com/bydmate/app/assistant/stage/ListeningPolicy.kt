package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.VisibleCardKind

/** Listening plan after a turn's speech drained (Section 4.10). */
sealed interface ListeningPlan {
    /** Close the microphone now: follow-up listening is 0 s, or the session closes after speech. */
    data object Close : ListeningPlan

    /**
     * Close the session after [delayMs] without opening a listening window: a reply that was
     * only displayed stays readable until then.
     */
    data class CloseAfter(val delayMs: Long) : ListeningPlan

    /** Keep listening in [mode] for [windowMs] milliseconds (at most [AssistantBudgets.MAX_LISTEN_MS]). */
    data class Listen(val mode: ListeningMode, val windowMs: Long) : ListeningPlan
}

/**
 * Microphone rules after a v2 turn (Section 4.10):
 * - after a question: keep listening for [AssistantBudgets.QUESTION_LISTEN_MS]; while a list or
 *   confirmation card is visible: until the card closes, at most
 *   [AssistantBudgets.CARD_LISTEN_MS]; both are doubled with the longer wait after questions
 *   ([AssistantBudgets.answerWindowMs]);
 * - after a statement: the "Follow-up listening" setting (0 closes the microphone);
 * - after a started call or `end_conversation`: close once speech drains;
 * - a reply that was displayed but not spoken keeps the session open for a reading dwell, or
 *   for the follow-up window when that is longer;
 * - upper bound: [AssistantBudgets.MAX_LISTEN_MS], the existing mic auto-stop.
 */
class ListeningPolicy(
    private val questionWindowMs: Long = AssistantBudgets.QUESTION_LISTEN_MS,
    private val cardWindowMs: Long = AssistantBudgets.CARD_LISTEN_MS,
    private val maxWindowMs: Long = AssistantBudgets.MAX_LISTEN_MS,
) {
    /**
     * The plan for a turn with [hint] whose speech drained, given the visible card [visibleKind]
     * and the follow-up setting [followUpSeconds]. [displayedChars] is the length of the reply
     * text the driver can only read (no speech was produced); 0 for a spoken reply.
     * [longAnswerWait] is the `assistant_question_long_wait` setting.
     */
    fun plan(
        hint: ListeningHint,
        visibleKind: VisibleCardKind?,
        followUpSeconds: Int,
        displayedChars: Int = 0,
        longAnswerWait: Boolean = false,
    ): ListeningPlan {
        val readingMs = if (displayedChars > 0) readingDwellMs(displayedChars) else 0L
        if (hint == ListeningHint.CLOSE_AFTER_SPEECH) return closePlan(readingMs)
        if (visibleKind == VisibleCardKind.LIST || visibleKind == VisibleCardKind.CONFIRMATION) {
            val windowMs = AssistantBudgets.answerWindowMs(cardWindowMs, longAnswerWait)
            return ListeningPlan.Listen(ListeningMode.CARD, windowMs)
        }
        if (hint == ListeningHint.QUESTION) {
            val windowMs = AssistantBudgets.answerWindowMs(questionWindowMs, longAnswerWait)
            return ListeningPlan.Listen(ListeningMode.QUESTION, maxOf(windowMs, readingMs))
        }
        if (followUpSeconds <= 0) return closePlan(readingMs)
        val followUpMs = followUpSeconds * SECOND_MS
        return ListeningPlan.Listen(ListeningMode.FOLLOW_UP, maxOf(followUpMs, readingMs).coerceAtMost(maxWindowMs))
    }

    private fun closePlan(readingMs: Long): ListeningPlan =
        if (readingMs > 0L) ListeningPlan.CloseAfter(readingMs) else ListeningPlan.Close

    /** Time to read [displayedChars] characters: 2 s plus 50 ms each, clamped to 4..12 s. */
    private fun readingDwellMs(displayedChars: Int): Long =
        (READING_BASE_MS + displayedChars * READING_MS_PER_CHAR).coerceIn(READING_MIN_MS, READING_MAX_MS)

    private companion object {
        const val SECOND_MS = 1_000L
        const val READING_BASE_MS = 2_000L
        const val READING_MS_PER_CHAR = 50L
        const val READING_MIN_MS = 4_000L
        const val READING_MAX_MS = 12_000L
    }
}
