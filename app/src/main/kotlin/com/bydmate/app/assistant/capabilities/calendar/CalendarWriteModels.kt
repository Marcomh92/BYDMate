package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.ports.PhoneEvent
import com.bydmate.app.assistant.ports.PhoneEventDraft
import com.bydmate.app.assistant.ports.PhoneEventUpdateRequest
import com.bydmate.app.assistant.ports.PhoneWriteScope

/**
 * The card and event-line data of a calendar proposal: the summary shown on the confirmation
 * card and in proposal events, the normalized card arguments
 * ([com.bydmate.app.assistant.cards.ProposalArguments]), the stable target key the gate pairs
 * proposals on, and the overlapping events the agent should mention.
 */
internal data class CalendarWriteMeta(
    val summary: String,
    val normalizedArguments: String,
    val proposalKey: String,
    val conflicts: Conflicts = Conflicts(),
)

/** The phone operation a confirmed calendar proposal runs, with its idempotency key. */
internal sealed interface CalendarOperation {
    /** [replaceDefault] stores the chosen calendar as the new default after success (CAL-20). */
    data class Create(
        val draft: PhoneEventDraft,
        val replaceDefault: Boolean = false,
    ) : CalendarOperation

    data class Update(val request: PhoneEventUpdateRequest) : CalendarOperation

    data class Delete(
        val eventId: String,
        val instanceBeginMs: Long,
        val scope: PhoneWriteScope,
    ) : CalendarOperation
}

/**
 * The stored event an update started from (CAL-11): on success the handler writes the event's
 * new phone id and start back to [store] at the same ref, so a follow-up move on that ref works.
 */
internal data class EntityWriteTarget(
    val store: EntityStore,
    val event: Entity.Event,
    val phone: PhoneEvent,
)

/** A staged calendar proposal, kept until its confirmation runs or the entry expires. */
internal data class PendingCalendarWrite(
    val meta: CalendarWriteMeta,
    val operation: CalendarOperation,
    val target: EntityWriteTarget? = null,
)

/** What planning a `calendar_change` call produced. */
internal sealed interface PlanOutcome {
    /** A proposal to stage: the pending write and the hint that tells the agent how to ask. */
    data class Ready(val write: PendingCalendarWrite, val hint: String) : PlanOutcome

    /** No default calendar is chosen: the agent asks which of [options] to use. */
    data class ChooseCalendar(val options: List<String>, val hint: String) : PlanOutcome

    /** The change is refused with a wire status and a hint (Appendix A failures). */
    data class Rejected(val status: CalendarChangeStatus, val hint: String) : PlanOutcome

    /** The arguments are unusable; the tool answers `invalid_args` with [hint]. */
    data class InvalidArgs(val hint: String) : PlanOutcome
}
