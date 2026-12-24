package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.phonelink.LinkStatus

/** Why saving, canceling or executing a reminder failed; the tool and handler map it to a status. */
enum class ReminderFailure {
    PHONE_UNAVAILABLE,
    PERMISSION_MISSING,
    CALENDAR_UNAVAILABLE,
    OUTCOME_UNKNOWN,
    FAILED,
}

/** Model-facing hints of the reminders capability (Appendix A result shapes). */
object ReminderHints {
    /** Exact Appendix A hint when the phone link is down at time-reminder creation. */
    const val PHONE_UNAVAILABLE: String =
        "The phone isn't connected. Offer a reminder in the car only; say it only works while the car is on."

    const val PERMISSION_MISSING: String =
        "The phone hasn't granted calendar access. Ask the driver to allow calendar permission in the phone link."

    const val CALENDAR_MISSING: String =
        "No writable phone calendar is set for reminders. Ask the driver to choose a calendar in the phone link setup."

    const val CALENDAR_MISSING_ON_PHONE: String =
        "The reminder calendar wasn't found on the phone. Ask the driver to choose a calendar in the phone link setup."

    const val CALENDAR_READ_ONLY: String =
        "The reminder calendar is read-only. Ask the driver to choose another calendar for new events in the phone link setup."

    const val CLOCK_MISMATCH: String =
        "The car's clock and the phone's clock differ by more than five minutes. Tell the driver the reminder can't be saved until they match."

    const val OUTCOME_UNKNOWN: String =
        "The phone didn't answer in time; the reminder may have been saved. Tell the driver to check the phone; don't try again right away."

    const val SAVE_FAILED: String = "The phone couldn't save the reminder. Tell the driver it wasn't saved."

    const val CANCEL_PHONE_UNAVAILABLE: String =
        "The phone isn't connected; the phone calendar reminder can't be removed right now. Tell the driver to try again while the phone is connected."

    const val CANCEL_OUTCOME_UNKNOWN: String =
        "The phone didn't answer in time; the reminder may still be on the phone. Tell the driver to check the phone; don't try again right away."

    const val CANCEL_FAILED: String =
        "The phone couldn't remove the reminder. Tell the driver it is still on the phone."

    /** Maps a non-specific link failure status to a hint for the save path. */
    fun saveFailureHint(status: LinkStatus): String = when (status) {
        LinkStatus.PHONE_UNAVAILABLE -> PHONE_UNAVAILABLE
        LinkStatus.PERMISSION_MISSING -> PERMISSION_MISSING
        LinkStatus.OUTCOME_UNKNOWN -> OUTCOME_UNKNOWN
        LinkStatus.CLOCK_MISMATCH -> CLOCK_MISMATCH
        LinkStatus.READ_ONLY_CALENDAR -> CALENDAR_READ_ONLY
        LinkStatus.NOT_FOUND -> CALENDAR_MISSING_ON_PHONE
        else -> SAVE_FAILED
    }
}

/** Outcome of saving a new reminder. */
sealed interface ReminderSaveResult {
    /** The row was stored; [pendingCalendar] is true while a time reminder waits for the phone. */
    data class Saved(val row: ReminderEntity, val pendingCalendar: Boolean) : ReminderSaveResult

    /** Nothing was saved (or, for an uncertain write, a pending row waits for the phone). */
    data class Failed(val failure: ReminderFailure, val hint: String) : ReminderSaveResult
}

/** Outcome of canceling a reminder. */
sealed interface ReminderCancelResult {
    /** The reminder is gone locally and, for a time reminder, from the phone calendar. */
    data object Cancelled : ReminderCancelResult

    /** The reminder could not be removed; [hint] tells the model what to say. */
    data class Failed(val failure: ReminderFailure, val hint: String) : ReminderCancelResult
}

/**
 * Reminder operations for the `reminders` tool, the reminder proposal handler and the briefing
 * (Sections 4.5.2, 4.5.5 and 4.5.6): saving both families, listing, canceling, and the Done/Later
 * card actions, plus the `r<n>` entity views the model sees. Implemented by `ReminderService`.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one port method per reminder operation; save fields are distinct
interface ReminderPort {
    /** The entity view of [row] in [entities], allocating or reusing its `r<n>` ref. */
    fun view(entities: EntityStore, row: ReminderEntity, turnId: Long): Entity.Reminder

    /** Active reminders in creation order; the `reminders{list}` rows. */
    suspend fun active(): List<ReminderEntity>

    /** One row by id, or null when it was removed. */
    suspend fun byId(id: Long): ReminderEntity?

    /** The stored row id of [ref] in [entities], or null when this conversation never mapped it. */
    fun rowIdFor(entities: EntityStore, ref: EntityRef): Long?

    /** Drops the ref mapping of [rowId] in [entities] after the row was removed. */
    fun forget(entities: EntityStore, rowId: Long)

    /** True when a row was already created for the idempotency key [opKey]. */
    suspend fun existsForOpKey(opKey: String): Boolean

    /** Stores a car or place reminder with its initial armed flag and returns the stored row. */
    suspend fun saveCarOrPlace(draft: ReminderEntity): ReminderEntity

    /**
     * Saves a time reminder (Section 4.5.2). With [carOnly] it is stored immediately with
     * `pending_calendar = true` and pushed to the phone when the link reconnects; otherwise the
     * item is created in the phone calendar under the idempotency key [opKey] and the index row
     * carries the returned event id.
     */
    suspend fun saveTimeReminder(
        text: String,
        source: String,
        atMs: Long,
        repeat: ReminderRepeat,
        rrule: String?,
        opKey: String,
        carOnly: Boolean,
    ): ReminderSaveResult

    /**
     * Cancels [row]: a car or place row is deleted locally; a time reminder with a phone event
     * is first deleted from the phone calendar and then removed locally. A phone event that is
     * already gone (`not_found`) counts as cancelled.
     */
    suspend fun cancel(row: ReminderEntity): ReminderCancelResult

    /** Marks reminder [rowId] done and returns the updated row, or null when it is gone. */
    suspend fun markDone(rowId: Long): ReminderEntity?

    /** Postpones reminder [rowId] and returns the updated row, or null when it is gone. */
    suspend fun postpone(rowId: Long): ReminderEntity?

    /** Queues the `reminder rN done by the driver` event for the next turn. */
    fun recordDone(ref: EntityRef)

    /** Queues the `reminder rN postponed` event for the next turn. */
    fun recordPostponed(ref: EntityRef)
}
