package com.bydmate.app.ui.automation

import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.isSeries
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.stateEnum

// The Reminders-tab sections (Section 4.5.9), split from one `repository.all()` read.
// Each helper mirrors its DAO query so the tab and the engine see the same rows.

/**
 * Fired reminders whose delivery has not finished yet (held speech, or a fire cut short by the
 * car going off): the "waiting to be announced" section. Mirrors the DAO `pendingDelivery` order.
 */
internal fun waitingRows(rows: List<ReminderEntity>): List<ReminderEntity> =
    rows.filter { it.pendingDelivery }
        .sortedWith(compareBy<ReminderEntity> { it.updatedAt }.thenBy { it.id })

/**
 * Active time reminders, soonest first: the upcoming section. A repeating one stays here while an
 * occurrence waits to be announced, so it can still be edited.
 */
internal fun upcomingTimeRows(rows: List<ReminderEntity>): List<ReminderEntity> =
    rows.filter { it.kindEnum() == ReminderKind.TIME && it.stateEnum() == ReminderState.ACTIVE }
        .filter { !it.pendingDelivery || it.isSeries() }
        .sortedWith(compareBy<ReminderEntity> { it.atMs ?: Long.MAX_VALUE }.thenBy { it.id })

/** Active car and place reminders in creation order: the car and place section. */
internal fun carAndPlaceRows(rows: List<ReminderEntity>): List<ReminderEntity> =
    rows.filter { row ->
        val kind = row.kindEnum()
        kind != null && kind != ReminderKind.TIME && row.stateEnum() == ReminderState.ACTIVE && !row.pendingDelivery
    }.sortedWith(compareBy<ReminderEntity> { it.createdAt }.thenBy { it.id })

/** Done reminders updated in the last seven days, newest first; the engine purges the rest. */
internal fun doneRows(rows: List<ReminderEntity>, nowMs: Long): List<ReminderEntity> {
    val sinceMs = nowMs - REMINDER_DONE_RETENTION_MS
    return rows.filter { row ->
        row.stateEnum() == ReminderState.DONE && !row.pendingDelivery && row.updatedAt >= sinceMs
    }.sortedWith(compareByDescending<ReminderEntity> { it.updatedAt }.thenByDescending { it.id })
}
