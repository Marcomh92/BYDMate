package com.bydmate.app.assistant.core

import com.bydmate.app.agent.contacts.CompositeContactsProvider
import com.bydmate.app.assistant.llm.LlmBudgets

/**
 * Fixed engine and Stage budgets in one place (Sections 4.3, 4.10, 4.14; AV-15).
 *
 * User-adjustable values live in [AssistantSettings]; anything that is a product budget
 * rather than a preference lives here so the TurnRunner, the Stage and the tests read the
 * same number.
 */
object AssistantBudgets {
    /** Maximum streamed model rounds in one turn (Section 4.3). */
    const val MAX_ROUNDS = 8

    /** Soft deadline after turn start: the next round runs with `toolChoice = none` and the time-up note. */
    const val SOFT_DEADLINE_MS = 10_000L

    /** Hard deadline after turn start: the turn ends with a failure phrase and truthful history. */
    const val HARD_DEADLINE_MS = 20_000L

    /** Per-tool timeout cap, including detail-upgrade enrichment inside a tool (Section 4.3). */
    const val TOOL_TIMEOUT_MS = 10_000L

    /** A READ tool is retried once on a transient failure only when at least this much budget remains. */
    const val TOOL_RETRY_MIN_REMAINING_MS = 3_000L

    /** Detail-upgrade budget for `show_card` / `call` on a summary entity (Section 4.8). */
    const val DETAIL_UPGRADE_TIMEOUT_MS = 2_000L

    /**
     * Margin the lookup tools keep between their own timeout and the contacts deadline they hand
     * to the contacts port, so a still-loading phonebook yields `contacts_loading` before the
     * executor's framework timeout (D1.2).
     */
    const val CONTACT_DEADLINE_MARGIN_MS = 1_000L

    /**
     * Bound of the standard contacts provider layer in one composite contacts search (D1.2);
     * defined by the contacts layer ([CompositeContactsProvider.PRIMARY_TIMEOUT_MS]).
     */
    const val PRIMARY_TIMEOUT_MS = CompositeContactsProvider.PRIMARY_TIMEOUT_MS

    /** Delay after a Bluetooth ACL connect before the contacts prewarm runs (D1.5). */
    const val PBAP_PREWARM_DELAY_MS = 30_000L

    /**
     * Google Maps `native` multi-stop: how long after pressing Start guidance must appear in the
     * navdata hub before the launch is reported as the preview shown instead (D2.4).
     */
    const val NATIVE_START_CONFIRM_MS = 8_000L

    /**
     * How long after a `native` preview launch Start keeps being looked for and pressed once the
     * tool has reported the preview; inside [PREVIEW_CONFIRM_WINDOW_MS] (D2.4).
     */
    const val NATIVE_LATE_START_WINDOW_MS = 55_000L

    /**
     * Distance from an intermediate stop at which a `legs` route plan advances to its next leg:
     * guidance removed within it counts as arrival, farther away as the driver's cancellation (D2.3).
     */
    const val LEG_ARRIVAL_RADIUS_METERS: Double = 300.0

    /**
     * How long a restored route plan stays tracked awaiting guidance of its own navigator
     * family before it is cleared (D4.1).
     */
    const val RESTORED_ROUTE_CONFIRM_MS = 180_000L

    /**
     * How long an unconfirmed `native` preview plan stays tracked when no guidance appears
     * after the preview was shown (D2.4).
     */
    const val PREVIEW_CONFIRM_WINDOW_MS = 120_000L

    /** Wait cue: silence in a turn that triggers the app's single short wait phrase (Section 4.10). */
    const val WAIT_CUE_MS = 2_500L

    /** Stall fallback: show the anchored surface when the anchor's audio never starts (Section 4.10). */
    const val STALL_FALLBACK_MS = 4_000L

    /** Compaction triggers once the session history is longer than this many UTF-8 bytes (Section 4.14). */
    const val COMPACTION_MAX_HISTORY_BYTES = 40_000

    /** Compaction triggers once the session history has more messages than this (Section 4.14). */
    const val COMPACTION_MAX_MESSAGES = 50

    /** Extra visible time of list and confirmation cards over the "Card time" setting (Section 4.10). */
    const val LIST_CONFIRMATION_EXTRA_CARD_MS = 10_000L

    /** Listening after a question stays open until its card closes or this long without a card. */
    const val QUESTION_LISTEN_MS = 15_000L

    /** Listening after an incoming call's answer prompt (the ringing window, Section 4.7.3). */
    const val RING_ANSWER_LISTEN_MS = 20_000L

    /** Listening while a list or confirmation card is visible. */
    const val CARD_LISTEN_MS = 30_000L

    /** Factor on the question windows while `assistant_question_long_wait` is on. */
    private const val LONG_ANSWER_WAIT_FACTOR = 2

    /** Upper bound of one listening window: the longest question window, a card's with the long wait. */
    const val MAX_LISTEN_MS = CARD_LISTEN_MS * LONG_ANSWER_WAIT_FACTOR

    /**
     * How long an answer to an assistant question is waited for: [baseMs], one of
     * [QUESTION_LISTEN_MS], [RING_ANSWER_LISTEN_MS] or [CARD_LISTEN_MS], doubled when [longWait]
     * (`assistant_question_long_wait`) is on.
     */
    fun answerWindowMs(baseMs: Long, longWait: Boolean): Long =
        if (longWait) baseMs * LONG_ANSWER_WAIT_FACTOR else baseMs

    /** Initiative delivery: hold rules are re-checked at this interval (Section 4.8.3). */
    const val INITIATIVE_TICK_MS = 500L

    /** Composed SYSTEM round: without a reply by now the template is used (Section 4.8.5). */
    const val COMPOSED_SYSTEM_TIMEOUT_MS = 5_000L

    /** Hold after a voice session ends before an initiative may speak (Section 4.8.3). */
    const val INITIATIVE_VOICE_HOLD_MS = 2_000L

    /** Hold after a call ends before an initiative may speak (Section 4.8.3). */
    const val INITIATIVE_CALL_HOLD_MS = 3_000L

    /** Universal cap of the navigation-guidance hold for every initiative (D-2, Section 4.8.3). */
    const val INITIATIVE_NAV_HOLD_CAP_MS = 20_000L

    /** Tail after a navigation prompt ended during which speech still waits (D-2). */
    const val INITIATIVE_NAV_PROMPT_TAIL_MS = 1_000L

    /**
     * Cap of the visible list or confirmation-card hold (Section 4.8.3); never shorter than the
     * longest question window.
     */
    const val INITIATIVE_CARD_HOLD_CAP_MS = MAX_LISTEN_MS

    /** Maneuver distance below which P2 initiatives wait (Section 4.8.3). */
    const val INITIATIVE_MANEUVER_HOLD_METERS = 200

    /** Running-late repeats only once the delay grew by at least this much (Section 4.8.4). */
    const val INITIATIVE_LATE_REPEAT_GROWTH_MS = 10 * 60_000L

    /** Cooldown before a failed initiative delivery is retried, so a broken turn does not loop every tick. */
    const val INITIATIVE_DELIVERY_RETRY_MS = 5_000L

    /** Call announcement: the dialer opens at most this long after the announcement starts. */
    const val CALL_DIAL_DEADLINE_MS = 3_000L

    /** A navigator that has not come to the foreground by now adds the "did not come to the foreground" event. */
    const val NAVIGATOR_FOREGROUND_TIMEOUT_MS = 6_000L

    /** Reply style Brief while moving: the spoken reply stops after this many sentences (backstop). */
    const val BRIEF_MOVING_MAX_SENTENCES = 3

    /** Reply style Brief while moving: the spoken reply stops after this many words (backstop). */
    const val BRIEF_MOVING_MAX_WORDS = 60

    /** LLM first-byte budget; mirrors [LlmBudgets.firstByteTimeoutMs]. */
    const val LLM_FIRST_BYTE_TIMEOUT_MS = 8_000L

    /** LLM idle-between-chunks budget; mirrors [LlmBudgets.idleTimeoutMs]. */
    const val LLM_IDLE_TIMEOUT_MS = 10_000L

    /** LLM total budget of one attempt; mirrors [LlmBudgets.totalTimeoutMs]. */
    const val LLM_TOTAL_TIMEOUT_MS = 20_000L

    /** Retry the primary once while less than this elapsed and no delta reached the caller. */
    const val LLM_RETRY_WINDOW_MS = 6_000L

    /** Use the configured fallback connection while less than this elapsed since the round started. */
    const val LLM_FALLBACK_WINDOW_MS = 12_000L

    /** The transport budgets built from these constants. */
    fun llmBudgets(): LlmBudgets = LlmBudgets(
        firstByteTimeoutMs = LLM_FIRST_BYTE_TIMEOUT_MS,
        idleTimeoutMs = LLM_IDLE_TIMEOUT_MS,
        totalTimeoutMs = LLM_TOTAL_TIMEOUT_MS,
        retryWindowMs = LLM_RETRY_WINDOW_MS,
        fallbackWindowMs = LLM_FALLBACK_WINDOW_MS,
    )
}
