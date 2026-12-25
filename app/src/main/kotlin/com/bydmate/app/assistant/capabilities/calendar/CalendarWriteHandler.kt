package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.LinkCalendarCache
import com.bydmate.app.assistant.ports.LinkResult
import com.bydmate.app.assistant.ports.PhoneClearableField
import com.bydmate.app.assistant.ports.PhoneEvent
import com.bydmate.app.assistant.ports.PhoneEventChanges
import com.bydmate.app.assistant.ports.PhoneEventRef
import com.bydmate.app.assistant.ports.foldResult
import com.bydmate.app.assistant.ports.isReplayed
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs a confirmed calendar proposal (Section 4.4.5, Section 4.10 item 2): sends the staged
 * phone operation with the proposal's `opKey` and, on success, speaks the app confirmation
 * (`Added to your calendar`, `Moved`, `Changed`, `Cancelled`) through the Stage and refreshes
 * the cache.
 *
 * The first confirmed create on a phone without a default calendar makes the chosen calendar
 * the default (`calendar_write_id`); a create whose default calendar disappeared replaces it
 * with the chosen calendar after success (CAL-20). A successful update writes the event's new
 * phone id and start back into the conversation's entity store at the same ref, so a follow-up
 * change on that ref works (CAL-11). A replayed success becomes `already_done`; a failed write
 * maps per Section 4.3.4, with `outcome_unknown` telling the agent to check the phone.
 *
 * The retry key of a pending write lives in memory only, so a write in flight when the app stops
 * cannot be retried idempotently on the next start. The handler marks the write outstanding in
 * the settings around the phone call and, when a new handler finds that mark still set, speaks
 * "Check your calendar." once and clears it (CAL-20 part 2).
 */
class CalendarWriteHandler(
    private val port: CalendarPort,
    private val store: CalendarWriteStore,
    private val settings: AssistantSettings,
    private val cache: LinkCalendarCache,
    private val stage: Stage,
    private val phrases: PhraseCatalog = PhraseCatalog(),
) : ProposalHandler {

    override val kind: SensitiveActionKind = SensitiveActionKind.CALENDAR_WRITE

    /** Phone calls in flight; the outstanding mark stays set until the last one returns. */
    private val writesInFlight = AtomicInteger()

    init {
        announceRestartedWrite()
    }

    override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
        val opKey = proposal.opKey ?: return ProposalExecutionResult.failed(EXPIRED_HINT)
        val pending = store.get(opKey) ?: return ProposalExecutionResult.failed(EXPIRED_HINT)
        writesInFlight.incrementAndGet()
        settings.setCalendarWriteOutstanding(true)
        val outcome = try {
            send(opKey, pending.operation)
        } finally {
            if (writesInFlight.decrementAndGet() == 0) settings.setCalendarWriteOutstanding(false)
        }
        return outcome.foldResult(
            onOk = { value -> onDone(opKey, pending, value, outcome.isReplayed) },
            onErr = { failure -> CalendarLinkHints.writeFailureResult(failure) },
        )
    }

    private suspend fun send(opKey: String, operation: CalendarOperation): LinkResult<*> = when (operation) {
        is CalendarOperation.Create -> port.create(opKey, operation.draft)
        is CalendarOperation.Update -> port.update(opKey, operation.request)
        is CalendarOperation.Delete -> port.delete(
            opKey = opKey,
            eventId = operation.eventId,
            scope = operation.scope,
            instanceBeginMs = operation.instanceBeginMs,
        )
    }

    private fun onDone(
        opKey: String,
        pending: PendingCalendarWrite,
        value: Any?,
        replayed: Boolean,
    ): ProposalExecutionResult {
        val operation = pending.operation
        store.remove(opKey)
        if (operation is CalendarOperation.Create &&
            (settings.calendarWriteId() == null || operation.replaceDefault)
        ) {
            settings.setCalendarWriteId(operation.draft.calendarId)
        }
        applyEntityUpdate(pending, operation, value)
        cache.requestRefresh()
        if (replayed) return ProposalExecutionResult.alreadyDone(CalendarLinkHints.ALREADY_DONE_HINT)
        speak(pending)
        return ProposalExecutionResult.done()
    }

    /** Writes the event's new phone id and values into the entity store at its existing ref (CAL-11). */
    private fun applyEntityUpdate(pending: PendingCalendarWrite, operation: CalendarOperation, result: Any?) {
        if (operation !is CalendarOperation.Update) return
        val target = pending.target ?: return
        val changes = operation.request.changes
        val eventId = (result as? PhoneEventRef)?.eventId ?: target.event.eventId
        val retimed = withNewTimes(target.event, target.phone, changes)
        target.store.put(withNewPlace(retimed, changes).copy(eventId = eventId))
    }

    /**
     * [event] with the new title, times and repeat state: a new time drops the leave time, and
     * ending a series makes this occurrence non-repeating.
     */
    private fun withNewTimes(event: Entity.Event, phone: PhoneEvent, changes: PhoneEventChanges): Entity.Event {
        val beginMs = changes.beginMs ?: phone.beginMs
        val endMs = changes.endMs ?: phone.endMs
        val timeChanged = beginMs != phone.beginMs || endMs != phone.endMs
        val rule = changes.rrule
        return event.copy(
            instanceBeginMs = beginMs,
            startMs = beginMs,
            endMs = endMs,
            allDay = changes.allDay ?: phone.allDay,
            title = changes.title?.let { ContextSanitizer.title(it) } ?: event.title,
            leaveByMs = event.leaveByMs.takeUnless { timeChanged },
            travelMin = event.travelMin.takeUnless { timeChanged },
            recurring = if (rule == null) event.recurring else "UNTIL=" !in rule,
            calendarId = phone.calendarId,
        )
    }

    /** [event] with the changed location; the old coordinates and leave time don't apply to it. */
    private fun withNewPlace(event: Entity.Event, changes: PhoneEventChanges): Entity.Event {
        if (PhoneClearableField.LOCATION !in changes.clear && changes.location == null) return event
        val location = changes.location?.let { ContextSanitizer.location(it) }
        return event.copy(
            location = location,
            online = CalendarLeaveByResolver.isOnline(location, false),
            lat = null,
            lon = null,
            leaveByMs = null,
            travelMin = null,
        )
    }

    /** Speaks "Check your calendar." once when a previous app process stopped mid-write (CAL-20). */
    private fun announceRestartedWrite() {
        if (!settings.calendarWriteOutstanding()) return
        settings.setCalendarWriteOutstanding(false)
        stage.announceAppPhrase(phrases.checkCalendar(settings.voiceLanguage()))
    }

    /** Speaks the confirmation of a completed write; an update says "Moved" only for a new start. */
    private fun speak(pending: PendingCalendarWrite) {
        val language = settings.voiceLanguage()
        val text = when (val operation = pending.operation) {
            is CalendarOperation.Create -> phrases.calendarAdded(language)
            is CalendarOperation.Update -> {
                val newBeginMs = operation.request.changes.beginMs
                if (newBeginMs != null && newBeginMs != pending.target?.phone?.beginMs) {
                    phrases.calendarMoved(language)
                } else {
                    phrases.calendarChanged(language)
                }
            }
            is CalendarOperation.Delete -> phrases.calendarCancelled(language)
        }
        stage.announceAppPhrase(text)
    }

    companion object {
        private const val EXPIRED_HINT =
            "The proposal is no longer ready; ask the driver again to make a new one."
    }
}
