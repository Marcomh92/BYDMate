package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.VisibleCardKind

/** Listening plan after a turn's speech drained (Section 4.10). */
sealed interface ListeningPlan {
    /** Close the microphone now: follow-up listening is 0 s, or the session closes after speech. */
    data object Close : ListeningPlan

    /** Keep listening in [mode] for [windowMs] milliseconds (capped at the 30 s mic auto-stop). */
    data class Listen(val mode: ListeningMode, val windowMs: Long) : ListeningPlan
}

/**
 * Microphone rules after a v2 turn (Section 4.10):
 * - after a question, or while a list or confirmation card is visible: keep listening until the
 *   card closes, or [AssistantBudgets.QUESTION_LISTEN_MS] without a card;
 * - after a statement: the "Follow-up listening" setting (0 closes the microphone);
 * - after a started call or `end_conversation`: close once speech drains;
 * - upper bound: [AssistantBudgets.MAX_LISTEN_MS], the existing mic auto-stop.
 */
class ListeningPolicy(
    private val questionWindowMs: Long = AssistantBudgets.QUESTION_LISTEN_MS,
    private val maxWindowMs: Long = AssistantBudgets.MAX_LISTEN_MS,
) {
    /**
     * The plan for a turn with [hint] whose speech drained, given the visible card [visibleKind]
     * and the follow-up setting [followUpSeconds].
     */
    fun plan(hint: ListeningHint, visibleKind: VisibleCardKind?, followUpSeconds: Int): ListeningPlan {
        if (hint == ListeningHint.CLOSE_AFTER_SPEECH) return ListeningPlan.Close
        if (visibleKind == VisibleCardKind.LIST || visibleKind == VisibleCardKind.CONFIRMATION) {
            return ListeningPlan.Listen(ListeningMode.CARD, maxWindowMs)
        }
        if (hint == ListeningHint.QUESTION) return ListeningPlan.Listen(ListeningMode.QUESTION, questionWindowMs)
        if (followUpSeconds <= 0) return ListeningPlan.Close
        return ListeningPlan.Listen(ListeningMode.FOLLOW_UP, (followUpSeconds * SECOND_MS).coerceAtMost(maxWindowMs))
    }

    private companion object {
        const val SECOND_MS = 1_000L
    }
}
