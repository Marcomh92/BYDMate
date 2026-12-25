package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.ports.LinkFailure
import com.bydmate.app.assistant.ports.LinkStatus
import java.time.LocalDate

/**
 * Hints and failure mappings shared by the calendar tools and the write handler (Section 4.3.4,
 * Appendix A). Every hint is model-facing English; a phone never returns arbitrary text into a
 * hint (LP.12).
 */
internal object CalendarLinkHints {

    const val CLOCK_MISMATCH_HINT =
        "The car's clock and the phone's clock differ by more than five minutes. " +
            "Ask the driver to check the clock; nothing was changed."

    const val WRITE_PHONE_UNAVAILABLE_HINT = "The phone isn't connected. Nothing was changed."

    const val WRITE_PERMISSION_HINT =
        "Allow Calendar in BYDMate Link on the phone; nothing was changed."

    const val WRITE_FAILED_HINT = "The change failed on the phone; nothing was changed."

    const val OUTCOME_UNKNOWN_HINT =
        "The phone didn't answer in time; the change may have been applied. " +
            "Tell the driver to check the phone; don't apply it again."

    const val EVENT_GONE_HINT = "The event no longer exists on the phone."

    const val HAS_ATTENDEES_HINT =
        "This event has other attendees; it can only be changed on the phone."

    const val NOT_ORGANIZER_HINT =
        "The driver isn't the organizer of this event; it can only be changed on the phone."

    const val READ_ONLY_CALENDAR_HINT =
        "This event is on a read-only calendar; it can only be changed on the phone."

    const val EVENT_NOT_IN_CONVERSATION_HINT =
        "No event with that ref is in this conversation. Call calendar first to list events."

    const val SERIES_DAY_MOVE_HINT =
        "A repeating series can't be moved to another day in one step. Tell the driver it isn't " +
            "possible, and offer to cancel the series and create a new event instead, as two " +
            "separate confirmations."

    const val INVALID_TIME_HINT =
        "The start or end time isn't valid. Ask the driver for the day, date and time."

    /** The refusal of a start on a day before [today]; names today's date so the year can be corrected. */
    fun pastDateHint(today: LocalDate): String =
        "That day is in the past; today is $today. Check the day and the year and call again, or ask the driver " +
            "for the date. Appointments can only be added on or moved to today or later."

    const val PROPOSAL_FAILED_HINT = "The proposal could not be created. Ask again."

    const val PROPOSAL_NOT_ALLOWED_HINT =
        "A calendar proposal can't be created in this turn. Ask the driver again in a normal request."

    const val PROPOSAL_NEEDS_CONFIRM_HINT =
        "A calendar change always needs the driver's confirmation."

    /** The read-path permission hint naming the missing permissions (Sec. 4.3.4). */
    fun permissionHint(failure: LinkFailure): String {
        val names = failure.missingPermissions.map { ContextSanitizer.name(it) }.filter { it.isNotEmpty() }
        val list = if (names.isEmpty()) "Calendar" else names.joinToString(", ")
        return "Allow $list in BYDMate Link on the phone."
    }

    /** A rate-limit hint with the wait from `retry_after_ms`, or null when not rate limited. */
    fun rateLimitedHint(failure: LinkFailure): String? {
        if (failure.detailReason != REASON_RATE_LIMITED) return null
        val waitSeconds = ((failure.retryAfterMs ?: 0L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
        return "The phone is limiting calendar requests; wait $waitSeconds seconds and try again."
    }

    /** The hint of a failure without a status of its own: the wait, the link's reason, or plain. */
    private fun otherFailureHint(failure: LinkFailure): String =
        rateLimitedHint(failure) ?: failure.hint ?: WRITE_FAILED_HINT

    /**
     * A planning failure from a link failure (Section 4.3.4): the status of the same name for
     * `not_allowed` reasons, `phone_unavailable`, `permission_missing`, `not_found` and
     * `clock_mismatch`; `failed` otherwise, with a rate-limit wait hint or the link's own hint
     * (an app constant, LP.12) when it has one.
     */
    fun writeRejection(failure: LinkFailure): PlanOutcome.Rejected = when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE ->
            PlanOutcome.Rejected(CalendarChangeStatus.PHONE_UNAVAILABLE, WRITE_PHONE_UNAVAILABLE_HINT)
        LinkStatus.PERMISSION_MISSING ->
            PlanOutcome.Rejected(CalendarChangeStatus.PERMISSION_MISSING, WRITE_PERMISSION_HINT)
        LinkStatus.CLOCK_MISMATCH ->
            PlanOutcome.Rejected(CalendarChangeStatus.CLOCK_MISMATCH, CLOCK_MISMATCH_HINT)
        LinkStatus.NOT_FOUND ->
            PlanOutcome.Rejected(CalendarChangeStatus.NOT_FOUND, EVENT_GONE_HINT)
        LinkStatus.HAS_ATTENDEES ->
            PlanOutcome.Rejected(CalendarChangeStatus.HAS_ATTENDEES, HAS_ATTENDEES_HINT)
        LinkStatus.NOT_ORGANIZER ->
            PlanOutcome.Rejected(CalendarChangeStatus.NOT_ORGANIZER, NOT_ORGANIZER_HINT)
        LinkStatus.READ_ONLY_CALENDAR ->
            PlanOutcome.Rejected(CalendarChangeStatus.READ_ONLY_CALENDAR, READ_ONLY_CALENDAR_HINT)
        LinkStatus.OUTCOME_UNKNOWN ->
            PlanOutcome.Rejected(CalendarChangeStatus.FAILED, OUTCOME_UNKNOWN_HINT)
        else -> PlanOutcome.Rejected(CalendarChangeStatus.FAILED, otherFailureHint(failure))
    }

    /**
     * A confirmed write's failure as a [ProposalExecutionResult] (Section 4.3.4): an unknown
     * outcome tells the agent to check the phone and never repeat; `already_done` means the
     * phone had already applied the write for this `op_key`; everything else failed.
     */
    fun writeFailureResult(failure: LinkFailure): ProposalExecutionResult = when (failure.status) {
        LinkStatus.OUTCOME_UNKNOWN -> ProposalExecutionResult.outcomeUnknown(OUTCOME_UNKNOWN_HINT)
        LinkStatus.ALREADY_DONE -> ProposalExecutionResult.alreadyDone(ALREADY_DONE_HINT)
        LinkStatus.PHONE_UNAVAILABLE -> ProposalExecutionResult.failed(WRITE_PHONE_UNAVAILABLE_HINT)
        LinkStatus.PERMISSION_MISSING -> ProposalExecutionResult.failed(WRITE_PERMISSION_HINT)
        LinkStatus.CLOCK_MISMATCH -> ProposalExecutionResult.failed(CLOCK_MISMATCH_HINT)
        LinkStatus.NOT_FOUND -> ProposalExecutionResult.failed(EVENT_GONE_HINT)
        LinkStatus.HAS_ATTENDEES -> ProposalExecutionResult.failed(HAS_ATTENDEES_HINT)
        LinkStatus.NOT_ORGANIZER -> ProposalExecutionResult.failed(NOT_ORGANIZER_HINT)
        LinkStatus.READ_ONLY_CALENDAR -> ProposalExecutionResult.failed(READ_ONLY_CALENDAR_HINT)
        else -> ProposalExecutionResult.failed(otherFailureHint(failure))
    }

    const val ALREADY_DONE_HINT =
        "The phone had already applied this change earlier; nothing was changed again."

    private const val REASON_RATE_LIMITED = "rate_limited"
    private const val MILLIS_PER_SECOND = 1000L
}
