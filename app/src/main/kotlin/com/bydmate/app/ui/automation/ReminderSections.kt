package com.bydmate.app.ui.automation

import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.stateEnum

// The three Reminders-tab sections (Section 4.5.9), split from one `repository.all()` read.
// Each helper mirrors its DAO query so the tab and the engine see the same rows.

/** Active time reminders, soonest first: the upcoming section. */
internal fun upcomingTimeRows(rows: List<ReminderEntity>): List<ReminderEntity> =
    rows.filter { it.kindEnum() == ReminderKind.TIME && it.stateEnum() == ReminderState.ACTIVE }
        .sortedWith(compareBy<ReminderEntity> { it.atMs ?: Long.MAX_VALUE }.thenBy { it.id })

/** Active car and place reminders in creation order: the car and place section. */
internal fun carAndPlaceRows(rows: List<ReminderEntity>): List<ReminderEntity> =
    rows.filter { row ->
        val kind = row.kindEnum()
        kind != null && kind != ReminderKind.TIME && row.stateEnum() == ReminderState.ACTIVE
    }.sortedWith(compareBy<ReminderEntity> { it.createdAt }.thenBy { it.id })

/** Done reminders updated in the last seven days, newest first; the engine purges the rest. */
internal fun doneRows(rows: List<ReminderEntity>, nowMs: Long): List<ReminderEntity> {
    val sinceMs = nowMs - REMINDER_DONE_RETENTION_MS
    return rows.filter { row ->
        row.stateEnum() == ReminderState.DONE && !row.pendingDelivery && row.updatedAt >= sinceMs
    }.sortedWith(compareByDescending<ReminderEntity> { it.updatedAt }.thenByDescending { it.id })
}
