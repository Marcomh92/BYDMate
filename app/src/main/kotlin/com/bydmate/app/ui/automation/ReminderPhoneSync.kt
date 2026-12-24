package com.bydmate.app.ui.automation

import android.util.Log
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkOpKeys
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventChanges
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneWriteScope
import java.time.DayOfWeek
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Outcome of writing an edit of a phone-linked time reminder to the phone calendar. */
internal sealed interface TimeEditSync {
    /** The local row to persist; `calendarEventId` already points at the phone event. */
    data class Synced(val row: ReminderEntity) : TimeEditSync

    /** Nothing was written; the edit dialog stays open with this failure. */
    data class Failed(val failure: EditSyncFailure) : TimeEditSync
}

/** Why a phone write for an edited reminder failed; mapped to a localized message by the view model. */
internal enum class EditSyncFailure {
    PHONE_UNAVAILABLE,
    PERMISSION_MISSING,
    CALENDAR_UNAVAILABLE,
    CLOCK_MISMATCH,
    OUTCOME_UNKNOWN,
    NOT_FOUND,
    FAILED,
}

/**
 * Phone-calendar side of the Reminders tab: refreshes the time-reminder index from the phone
 * and writes edits of linked time reminders (Section 4.5.2).
 *
 * `ReminderCalendarGateway` exposes create, read and delete; an edit that keeps the phone series
 * goes through the calendar source directly (`calendar.update`), because the gateway has no
 * update yet. The protocol cannot clear an RRULE, so a series turned into a one-time reminder is
 * recreated: the new item is created, the old series is deleted, and only then is the local row
 * committed. When the old-series delete fails the new item is deleted again (best effort) and
 * the row keeps the old event, so an orphan recurring series never outlives an edit; the reverse
 * edge is a rare failed rollback that leaves the one-time item on the phone (logged).
 *
 * `calendar.update` replaces the event's fields, so retrying an update that answered
 * `outcome_unknown` is safe. A create that answered `outcome_unknown` reuses its idempotency key
 * on the next save within this process ([replaceCreateKeys]); persisting that key across process
 * death would need a column on the reminder row (outside the UI unit).
 */
internal class ReminderPhoneSync(
    private val gateway: ReminderCalendarGateway,
    private val calendars: LinkCalendarSource,
    private val settings: AssistantSettings,
    private val repository: ReminderRepository,
) {
    /** Create keys of a replace whose phone answer was `outcome_unknown`, kept for the retry. */
    private val replaceCreateKeys = ConcurrentHashMap<Long, String>()

    /**
     * Refreshes every indexed time reminder from the phone, mirroring the engine's verify pass:
     * an edited phone item updates the row, a cancelled or deleted one deletes the row. The phone
     * call runs without the table lock; the row is re-read inside [ReminderRepository.locked] and
     * only the refreshed fields are copied, so a reminder that fired, was marked done or was
     * postponed by the engine while the phone answered keeps its state.
     */
    suspend fun refreshTimeReminders() {
        if (!gateway.isConnected()) return
        for (row in repository.withCalendarEvent()) {
            val eventId = row.calendarEventId ?: continue
            when (val result = gateway.event(eventId)) {
                is LinkResult.Ok -> applyEvent(row, result.value)
                is LinkResult.Err -> when (result.failure.status) {
                    LinkStatus.NOT_FOUND -> deleteByCalendarEventId(eventId)
                    LinkStatus.PHONE_UNAVAILABLE, LinkStatus.PERMISSION_MISSING -> return
                    else -> Unit
                }
            }
        }
    }

    /**
     * Saves an edited time reminder [plan] over [original]. A row without a phone event yet stays
     * pending until the engine pushes it; a linked row is written to the phone first.
     */
    suspend fun saveTimeEdit(original: ReminderEntity, plan: ReminderEditPlan, nowMs: Long): TimeEditSync {
        val eventId = original.calendarEventId
        if (eventId == null) {
            // Keep the pending push's idempotency key when the row already has one, so a replayed
            // push never creates a second phone event after an uncertain answer.
            val opKey = original.pendingOpKey ?: LinkOpKeys.newOpKey()
            val row = plan.applyTo(original, nowMs, freshOpKey = opKey)
            repository.locked { table -> table.update(row) }
            return TimeEditSync.Synced(row)
        }
        if (!timeFieldsChanged(original, plan)) {
            val row = plan.applyTo(original, nowMs)
            repository.locked { table -> table.update(row) }
            return TimeEditSync.Synced(row)
        }
        return if (original.rrule != null && plan.rrule == null) {
            replaceEvent(original, plan, eventId, nowMs)
        } else {
            updateEvent(original, plan, eventId, nowMs)
        }
    }

    private suspend fun applyEvent(row: ReminderEntity, event: PhoneEvent) {
        if (event.status == PhoneEventStatus.CANCELLED) {
            deleteByCalendarEventId(event.eventId)
            return
        }
        repository.locked { table ->
            val current = table.byId(row.id) ?: return@locked
            val refreshed = refreshedTimeRow(current, event, gateway.nowMs()) ?: return@locked
            table.update(
                current.copy(
                    text = refreshed.text,
                    atMs = refreshed.atMs,
                    rrule = refreshed.rrule,
                    repeat = refreshed.repeat,
                    daysMask = refreshed.daysMask,
                    updatedAt = refreshed.updatedAt,
                ),
            )
        }
    }

    private suspend fun deleteByCalendarEventId(eventId: String) {
        repository.locked { table -> table.byCalendarEventId(eventId)?.let { table.deleteById(it.id) } }
    }

    private suspend fun replaceEvent(
        original: ReminderEntity,
        plan: ReminderEditPlan,
        oldEventId: String,
        nowMs: Long,
    ): TimeEditSync {
        val calendarId = when (val choice = gateway.resolveCalendarId()) {
            is CalendarChoice.Selected -> choice.calendarId
            is CalendarChoice.NoCalendar -> return TimeEditSync.Failed(EditSyncFailure.CALENDAR_UNAVAILABLE)
            is CalendarChoice.Unavailable -> return TimeEditSync.Failed(mapStatus(choice.status))
        }
        val atMs = plan.atMs ?: return TimeEditSync.Failed(EditSyncFailure.FAILED)
        val draft = gateway.draft(plan.text, atMs, null, calendarId)
        val opKey = replaceCreateKeys[original.id]
            ?: LinkOpKeys.newOpKey().also { replaceCreateKeys[original.id] = it }
        val newEventId = when (val created = gateway.create(opKey, draft)) {
            is LinkResult.Ok -> created.value.eventId
            is LinkResult.Err -> {
                // Keep the key only when the phone may have created the item; a definitive
                // failure lets the next attempt start with a fresh idempotency key.
                if (created.failure.status != LinkStatus.OUTCOME_UNKNOWN) replaceCreateKeys.remove(original.id)
                return TimeEditSync.Failed(mapStatus(created.failure.status))
            }
        }
        val deletedOld = gateway.delete(LinkOpKeys.newOpKey(), oldEventId)
        if (deletedOld is LinkResult.Err && deletedOld.failure.status != LinkStatus.NOT_FOUND) {
            rollbackCreated(newEventId)
            replaceCreateKeys.remove(original.id)
            return TimeEditSync.Failed(mapStatus(deletedOld.failure.status))
        }
        replaceCreateKeys.remove(original.id)
        val row = plan.applyTo(original, nowMs, freshEventId = newEventId)
        repository.locked { table -> table.update(row) }
        return TimeEditSync.Synced(row)
    }

    /** Removes the just-created replacement when the old series could not be deleted. */
    private suspend fun rollbackCreated(eventId: String) {
        val rollback = gateway.delete(LinkOpKeys.newOpKey(), eventId)
        if (rollback is LinkResult.Err && rollback.failure.status != LinkStatus.NOT_FOUND) {
            Log.w(TAG, "replacement reminder stayed on the phone: ${rollback.failure.status.wire}")
        }
    }

    private suspend fun updateEvent(
        original: ReminderEntity,
        plan: ReminderEditPlan,
        eventId: String,
        nowMs: Long,
    ): TimeEditSync {
        val atMs = plan.atMs ?: return TimeEditSync.Failed(EditSyncFailure.FAILED)
        val minutes = settings.calendarReminderMinutes().coerceAtLeast(0)
        val endMs = atMs + TimeUnit.MINUTES.toMillis(minutes.toLong())
        val changes = PhoneEventChanges(
            title = plan.text,
            beginMs = atMs,
            endMs = endMs,
            tz = gateway.phoneZone().id,
            // The protocol has no way to clear an RRULE; a removed RRULE is handled by replaceEvent.
            rrule = plan.rrule?.takeIf { it != original.rrule },
        )
        val request = PhoneEventUpdateRequest(
            eventId = eventId,
            scope = PhoneWriteScope.ALL,
            instanceBeginMs = original.atMs ?: atMs,
            changes = changes,
        )
        return when (val updated = calendars.update(LinkOpKeys.newOpKey(), request)) {
            is LinkResult.Ok -> {
                val newEventId = updated.value.eventId.ifBlank { eventId }
                val row = plan.applyTo(original, nowMs, freshEventId = newEventId)
                repository.locked { table -> table.update(row) }
                TimeEditSync.Synced(row)
            }
            is LinkResult.Err -> TimeEditSync.Failed(mapStatus(updated.failure.status))
        }
    }

    private fun timeFieldsChanged(original: ReminderEntity, plan: ReminderEditPlan): Boolean =
        original.text != plan.text || original.atMs != plan.atMs || original.rrule != plan.rrule ||
            original.daysMask != plan.daysMask

    private fun mapStatus(status: LinkStatus): EditSyncFailure = when (status) {
        LinkStatus.PHONE_UNAVAILABLE -> EditSyncFailure.PHONE_UNAVAILABLE
        LinkStatus.PERMISSION_MISSING -> EditSyncFailure.PERMISSION_MISSING
        LinkStatus.CLOCK_MISMATCH -> EditSyncFailure.CLOCK_MISMATCH
        LinkStatus.OUTCOME_UNKNOWN -> EditSyncFailure.OUTCOME_UNKNOWN
        LinkStatus.NOT_FOUND -> EditSyncFailure.NOT_FOUND
        LinkStatus.READ_ONLY_CALENDAR, LinkStatus.NOT_ORGANIZER, LinkStatus.HAS_ATTENDEES -> EditSyncFailure.CALENDAR_UNAVAILABLE
        else -> EditSyncFailure.FAILED
    }

    private companion object {
        const val TAG = "ReminderPhoneSync"
    }
}

/**
 * The index row after a phone calendar refresh, or null when the event was cancelled and its row
 * must be deleted. Mirrors `ReminderEngine`'s verify mapping: text, start, RRULE, repeat and the
 * weekly day mask follow the phone item.
 */
internal fun refreshedTimeRow(row: ReminderEntity, event: PhoneEvent, nowMs: Long): ReminderEntity? {
    if (event.status == PhoneEventStatus.CANCELLED) return null
    val rrule = event.rrule?.trim()?.takeIf { it.isNotEmpty() }
    val repeat = repeatFromRule(rrule)
    val daysMask = if (repeat == ReminderRepeat.WEEKLY) {
        val rule = RecurrenceEvaluator.parse(rrule)
        if (rule == null) 0 else RecurrenceEvaluator.weekdayMask(rule.byDay)
    } else {
        0
    }
    return row.copy(
        text = event.title.trim().ifEmpty { row.text },
        atMs = event.beginMs,
        rrule = rrule,
        repeat = repeat.wire,
        daysMask = daysMask,
        updatedAt = nowMs,
    )
}

private fun repeatFromRule(rrule: String?): ReminderRepeat {
    val rule = RecurrenceEvaluator.parse(rrule) ?: return ReminderRepeat.ONCE
    return when (rule.frequency) {
        RecurrenceEvaluator.Frequency.DAILY -> ReminderRepeat.DAILY
        RecurrenceEvaluator.Frequency.WEEKLY -> if (isMondayToFriday(rule.byDay)) ReminderRepeat.WEEKDAYS else ReminderRepeat.WEEKLY
        RecurrenceEvaluator.Frequency.MONTHLY -> ReminderRepeat.MONTHLY
        RecurrenceEvaluator.Frequency.YEARLY -> ReminderRepeat.YEARLY
    }
}

private fun isMondayToFriday(days: Set<DayOfWeek>): Boolean =
    days == setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
