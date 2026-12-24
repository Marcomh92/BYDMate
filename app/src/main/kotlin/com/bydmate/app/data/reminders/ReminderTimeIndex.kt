package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.entity.ReminderEntity

/**
 * In-memory snapshot of the active time reminders (Section 4.5.2, the time index).
 *
 * The evaluator runs every second; without a cache it reads the active time rows from Room on
 * every tick. [com.bydmate.app.data.reminders.ReminderRepository] invalidates this snapshot
 * when a lock block that can touch time rows completes (writes from the engine, service and
 * tool); read-only and car/place-only blocks keep it cached.
 */
internal class ReminderTimeIndex {
    private var snapshot: List<ReminderEntity>? = null

    /** The cached active time rows, or null when the snapshot must be reloaded. */
    @Synchronized
    fun cached(): List<ReminderEntity>? = snapshot

    /** Replaces the snapshot with [rows]. */
    @Synchronized
    fun update(rows: List<ReminderEntity>) {
        snapshot = rows
    }

    /** Marks the snapshot stale; the next evaluation reloads it. */
    @Synchronized
    fun invalidate() {
        snapshot = null
    }
}
