package com.bydmate.app.ui.automation

import android.util.Log
import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.refreshReminderFromEvent
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkOpKeys
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventChanges
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneWriteScope
import com.bydmate.app.phonelink.protocol.ContractNames
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** Outcome of writing an edit of a phone-linked time reminder to the phone calendar. */
internal sealed interface TimeEditSync {
    /**
     * The local row to persist; `calendarEventId` already points at the phone event.
     * [oldSeriesMayRemain] is true when a recreated series could not be confirmed removed.
     */
    data class Synced(val row: ReminderEntity, val oldSeriesMayRemain: Boolean = false) : TimeEditSync

    /** Nothing was written; the edit dialog stays open with this failure. */
    data class Failed(val failure: EditSyncFailure) : TimeEditSync
}

/** Why a phone write for an edited reminder failed, with the sentence the driver is shown. */
internal enum class EditSyncFailure(@StringRes val messageRes: Int) {
    PHONE_UNAVAILABLE(R.string.assistant_v3_reminders_ui_error_phone_unavailable),
    PERMISSION_MISSING(R.string.assistant_v3_reminders_ui_error_permission_missing),
    CALENDAR_UNAVAILABLE(R.string.assistant_v3_reminders_ui_error_calendar_unavailable),
    CLOCK_MISMATCH(R.string.assistant_v3_reminders_ui_error_clock_mismatch),
    OUTCOME_UNKNOWN(R.string.assistant_v3_reminders_ui_error_outcome_unknown),
    NOT_FOUND(R.string.assistant_v3_reminders_ui_error_not_found),
    CALENDAR_OFF(R.string.assistant_v3_reminders_ui_error_calendar_off),
    READ_ONLY_CALENDAR(R.string.assistant_v3_reminders_ui_error_read_only),
    NOT_ORGANIZER(R.string.assistant_v3_reminders_ui_error_not_organizer),
    HAS_ATTENDEES(R.string.assistant_v3_reminders_ui_error_has_attendees),
    SERIES_NOT_SYNCED(R.string.assistant_v3_reminders_ui_error_series_not_synced),
    SERIES_HAS_EXCEPTIONS(R.string.assistant_v3_reminders_ui_error_series_exceptions),
    SERIES_HAS_RDATE(R.string.assistant_v3_reminders_ui_error_series_rdate),
    CALENDAR_NOT_SYNCED(R.string.assistant_v3_reminders_ui_error_calendar_not_synced),
    RATE_LIMITED(R.string.assistant_v3_reminders_ui_error_rate_limited),
    FAILED(R.string.assistant_v3_reminders_ui_error_save_failed),
}

/** The phone's `detail.reason` values that have their own driver sentence. */
private val PHONE_REFUSALS: Map<String, EditSyncFailure> = mapOf(
    ContractNames.REASON_READ_ONLY_CALENDAR to EditSyncFailure.READ_ONLY_CALENDAR,
    ContractNames.REASON_NOT_ORGANIZER to EditSyncFailure.NOT_ORGANIZER,
    ContractNames.REASON_HAS_ATTENDEES to EditSyncFailure.HAS_ATTENDEES,
    ContractNames.REASON_SERIES_NOT_SYNCED to EditSyncFailure.SERIES_NOT_SYNCED,
    ContractNames.REASON_SERIES_HAS_EXCEPTIONS to EditSyncFailure.SERIES_HAS_EXCEPTIONS,
    ContractNames.REASON_SERIES_HAS_RDATE to EditSyncFailure.SERIES_HAS_RDATE,
    ContractNames.REASON_CALENDAR_NOT_SYNCED to EditSyncFailure.CALENDAR_NOT_SYNCED,
    ContractNames.REASON_RATE_LIMITED to EditSyncFailure.RATE_LIMITED,
)

/**
 * Phone-calendar side of the Reminders tab: refreshes the time-reminder index from the phone
 * and writes edits of linked time reminders (Section 4.5.2).
 *
 * `ReminderCalendarGateway` exposes create, read and delete; an edit that keeps the phone series
 * goes through the calendar source directly (`calendar.update`), because the gateway has no
 * update yet. The protocol cannot clear an RRULE, so a series turned into a one-time reminder is
 * recreated: the new item is created, the old series is deleted, and only then is the local row
 * committed. When the phone refuses the old-series delete, the new item is deleted again (best
 * effort) and the row keeps the old event; a failed rollback leaves the new item on the phone
 * (logged). When the answer to the delete is unknown the row takes the new event: the old series
 * may be gone already, and a duplicate on the phone is safer than a lost reminder.
 *
 * While phone calendar use is off (D-1) nothing is read from or written to the phone: a car-only
 * reminder is edited in the car, and changing a linked one is refused.
 *
 * `calendar.update` replaces the event's fields, so retrying an update that answered
 * `outcome_unknown` is safe. A create that answered `outcome_unknown` reuses its idempotency key
 * on the next save only for the same content ([ReminderReplaceKeys] stores the key with a
 * fingerprint of that content). A pending row keeps its `pending_op_key` only while its content
 * is unchanged; an edited row gets a fresh key so a key is never replayed for another reminder.
 */
@Suppress("TooManyFunctions") // one sync: refresh, save, replace/update and row mapping helpers
internal class ReminderPhoneSync(
    private val gateway: ReminderCalendarGateway,
    private val calendars: LinkCalendarSource,
    private val settings: AssistantSettings,
    private val repository: ReminderRepository,
    private val replaceKeys: ReminderReplaceKeys,
) {

    /**
     * Refreshes every indexed time reminder from the phone, mirroring the engine's verify pass:
     * an edited phone item updates the row, a cancelled or deleted one deletes the row. The phone
     * call runs without the table lock; the row is re-read inside [ReminderRepository.locked] and
     * only the refreshed fields are copied, so a reminder that fired, was marked done or was
     * postponed by the engine while the phone answered keeps its state.
     */
    suspend fun refreshTimeReminders() {
        if (!settings.linkUseCalendar() || !gateway.isConnected()) return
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
        val calendarOn = settings.linkUseCalendar()
        if (eventId == null) {
            // Keep the pending push's idempotency key only while the content it was created for
            // is unchanged, so a replayed push never creates a second phone event after an
            // uncertain answer and a changed reminder never reuses the old content's key.
            val unchanged = original.text == plan.text && original.atMs == plan.atMs && original.rrule == plan.rrule
            val opKey = original.pendingOpKey?.takeIf { unchanged } ?: LinkOpKeys.newOpKey()
            val edited = plan.applyTo(original, nowMs, freshOpKey = opKey)
            // A reminder made in the car only must not get queued for the phone while use is off.
            val row = if (calendarOn) edited else edited.copy(pendingCalendar = original.pendingCalendar)
            repository.locked { table -> table.update(row) }
            return TimeEditSync.Synced(row)
        }
        if (!timeFieldsChanged(original, plan)) {
            val row = plan.applyTo(original, nowMs)
            repository.locked { table -> table.update(row) }
            return TimeEditSync.Synced(row)
        }
        if (!calendarOn) return TimeEditSync.Failed(EditSyncFailure.CALENDAR_OFF)
        // LP.9 ends a repeat only by deleting the series, and a series can only move within its
        // start date: both recreate the phone item (new series first, old series after).
        val recreatesSeries = original.rrule != null && (plan.rrule == null || seriesDateMoved(original, plan))
        return if (recreatesSeries) {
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
        val zone = gateway.phoneZone()
        repository.locked { table ->
            val current = table.byId(row.id) ?: return@locked
            val refreshed = refreshedTimeRow(current, event, gateway.nowMs(), zone) ?: return@locked
            table.update(refreshed)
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
        val draft = gateway.draft(plan.text, atMs, plan.rrule, calendarId)
        val opKey = replaceKeys.keyFor(original.id, replacementContent(plan))
        val newEventId = when (val created = gateway.create(opKey, draft)) {
            is LinkResult.Ok -> created.value.eventId
            is LinkResult.Err -> {
                // Keep the key only when the phone may have created the item; a definitive
                // failure lets the next attempt start with a fresh idempotency key.
                if (created.failure.status != LinkStatus.OUTCOME_UNKNOWN) replaceKeys.clear(original.id)
                return TimeEditSync.Failed(mapFailure(created.failure))
            }
        }
        val deletedOld = gateway.delete(LinkOpKeys.newOpKey(), oldEventId)
        val deleteFailure = (deletedOld as? LinkResult.Err)?.failure?.takeIf { it.status != LinkStatus.NOT_FOUND }
        if (deleteFailure != null && deleteFailure.status != LinkStatus.OUTCOME_UNKNOWN) {
            rollbackCreated(newEventId)
            replaceKeys.clear(original.id)
            return TimeEditSync.Failed(mapFailure(deleteFailure))
        }
        replaceKeys.clear(original.id)
        val row = plan.applyTo(original, nowMs, freshEventId = newEventId)
        repository.locked { table -> table.update(row) }
        return TimeEditSync.Synced(row, oldSeriesMayRemain = deleteFailure != null)
    }

    /** The content a replace-create key belongs to: the exact title, start and rule created. */
    private fun replacementContent(plan: ReminderEditPlan): String =
        "${plan.text}\u0000${plan.atMs}\u0000${plan.rrule.orEmpty()}"

    /** True when [plan] moves the series [original] to another local date in the phone zone. */
    private fun seriesDateMoved(original: ReminderEntity, plan: ReminderEditPlan): Boolean {
        val oldAt = original.atMs ?: return true
        val newAt = plan.atMs ?: return true
        val zone = gateway.phoneZone()
        val oldDate = Instant.ofEpochMilli(oldAt).atZone(zone).toLocalDate()
        val newDate = Instant.ofEpochMilli(newAt).atZone(zone).toLocalDate()
        return oldDate != newDate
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
        // LP.9 allows `tz` only on an event that doesn't repeat, so a series keeps the phone's
        // zone and a moved-series date is recreated by replaceEvent instead.
        val singleEvent = original.rrule == null && plan.rrule == null
        val series = original.rrule != null
        // The stored start of a series may be an occurrence the phone no longer has, so name the
        // one it reports now and move that one's time of day.
        val occurrenceMs = if (series) phoneOccurrence(eventId) else null
        val beginMs = occurrenceMs?.let { onDateOf(it, atMs) } ?: atMs
        val sendsTimes = !series || original.atMs != atMs
        val minutes = settings.calendarReminderMinutes().coerceAtLeast(0)
        val endMs = beginMs + TimeUnit.MINUTES.toMillis(minutes.toLong())
        val changes = PhoneEventChanges(
            title = plan.text,
            beginMs = beginMs.takeIf { sendsTimes },
            endMs = endMs.takeIf { sendsTimes },
            tz = if (singleEvent) gateway.phoneZone().id else null,
            // The protocol has no way to clear an RRULE (handled by replaceEvent), and an
            // unchanged rule is not sent so a text-only edit keeps the phone's rule intact.
            rrule = plan.rrule?.takeIf { it != original.rrule },
        )
        val request = PhoneEventUpdateRequest(
            eventId = eventId,
            scope = PhoneWriteScope.ALL,
            instanceBeginMs = occurrenceMs ?: original.atMs ?: atMs,
            changes = changes,
        )
        return when (val updated = calendars.update(LinkOpKeys.newOpKey(), request)) {
            is LinkResult.Ok -> {
                val newEventId = updated.value.eventId.ifBlank { eventId }
                val row = plan.applyTo(original, nowMs, freshEventId = newEventId)
                repository.locked { table -> table.update(row) }
                TimeEditSync.Synced(row)
            }
            is LinkResult.Err -> TimeEditSync.Failed(mapFailure(updated.failure))
        }
    }

    /** The next (else last) occurrence the phone has of [eventId], or null when it can't say. */
    private suspend fun phoneOccurrence(eventId: String): Long? =
        (gateway.event(eventId) as? LinkResult.Ok)?.value?.beginMs

    /** The local date of [dateMs] at the local time of [timeMs], in the phone's zone. */
    private fun onDateOf(dateMs: Long, timeMs: Long): Long {
        val zone = gateway.phoneZone()
        val date = Instant.ofEpochMilli(dateMs).atZone(zone).toLocalDate()
        val time = Instant.ofEpochMilli(timeMs).atZone(zone).toLocalTime()
        return ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()
    }

    private fun timeFieldsChanged(original: ReminderEntity, plan: ReminderEditPlan): Boolean =
        original.text != plan.text || original.atMs != plan.atMs || original.rrule != plan.rrule ||
            original.daysMask != plan.daysMask

    private fun mapFailure(failure: LinkFailure): EditSyncFailure =
        failure.detailReason?.let { PHONE_REFUSALS[it] } ?: mapStatus(failure.status)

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
 * The index row after a phone calendar refresh in [zone], or null when the event was cancelled
 * and its row must be deleted. See [refreshReminderFromEvent] for the field mapping.
 */
internal fun refreshedTimeRow(
    row: ReminderEntity,
    event: PhoneEvent,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): ReminderEntity? {
    if (event.status == PhoneEventStatus.CANCELLED) return null
    return refreshReminderFromEvent(row, event, zone, nowMs)
}
