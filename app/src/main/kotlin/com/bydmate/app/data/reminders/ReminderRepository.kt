package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.dao.ReminderDao
import com.bydmate.app.data.local.entity.ReminderEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialized access to the `reminders` table (Section 4.5.7).
 *
 * The engine, the tool and the proposal handler run on different coroutines; row state
 * transitions are read-modify-write, so callers that change a row run the read and the update
 * inside [locked]. Network work (the phone calendar) must stay outside [locked] so a slow phone
 * never blocks the evaluation pass.
 */
@Singleton
@Suppress("TooManyFunctions")
class ReminderRepository @Inject constructor(private val dao: ReminderDao) {
    private val mutex = Mutex()
    private val timeIndex = ReminderTimeIndex()

    /** The DAO handed to locked blocks; every write to the table has to go through it. */
    private val table = CarPlaceCachingDao(dao)

    /**
     * Runs [block] with exclusive access to the table; never call it recursively. A write through
     * the DAO passed to [block] drops the car and place snapshot. [invalidatesTime] drops the
     * time-reminder snapshot too; pass false for blocks that only touch car and place rows, so
     * time evaluation keeps its cached rows.
     */
    suspend fun <T> locked(invalidatesTime: Boolean = true, block: suspend (ReminderDao) -> T): T =
        mutex.withLock {
            val result = block(table)
            if (invalidatesTime) timeIndex.invalidate()
            result
        }

    /** Runs a read-only [block] under the lock without invalidating the time-reminder snapshot. */
    suspend fun <T> read(block: suspend (ReminderDao) -> T): T = mutex.withLock { block(table) }

    /**
     * Active time reminders from the in-memory [ReminderTimeIndex]; reloads them under the lock
     * only when a table access happened since the last load.
     */
    suspend fun activeTimeIndexed(): List<ReminderEntity> {
        timeIndex.cached()?.let { return it }
        return mutex.withLock {
            timeIndex.cached() ?: dao.activeTime().also { timeIndex.update(it) }
        }
    }

    /**
     * Active car and place reminders from an in-memory snapshot, so feed ticks do no database
     * work between writes to the table. A loaded snapshot is returned without the table lock.
     */
    suspend fun activeCarAndPlaceIndexed(): List<ReminderEntity> =
        table.snapshot ?: mutex.withLock { table.activeCarAndPlace() }

    suspend fun byId(id: Long): ReminderEntity? = dao.byId(id)

    suspend fun all(): List<ReminderEntity> = dao.all()

    /** Active reminders in creation order: the `reminders{list}` rows. */
    suspend fun active(): List<ReminderEntity> = dao.active()

    suspend fun activeTime(): List<ReminderEntity> = dao.activeTime()

    suspend fun activeCarAndPlace(): List<ReminderEntity> = dao.activeCarAndPlace()

    /** Rows that fired but are not delivered yet; delivered late at the next start. */
    suspend fun pendingDelivery(): List<ReminderEntity> = dao.pendingDelivery()

    /** Time reminders waiting for the phone (store-and-forward). */
    suspend fun pendingCalendar(): List<ReminderEntity> = dao.pendingCalendar()

    /** Time reminders that carry a phone calendar event id; verified at the next link connection. */
    suspend fun withCalendarEvent(): List<ReminderEntity> = dao.withCalendarEvent()

    suspend fun byPendingOpKey(opKey: String): ReminderEntity? = dao.byPendingOpKey(opKey)

    suspend fun byCalendarEventId(eventId: String): ReminderEntity? = dao.byCalendarEventId(eventId)

    /** Purges done and cancelled rows last updated before [cutoffMs]; returns the deleted count. */
    suspend fun purgeFinishedBefore(cutoffMs: Long): Int =
        locked { table -> table.deleteFinishedBefore(cutoffMs) }

    /**
     * Remembers [activeCarAndPlace] until the next write made through this instance. Callers hold
     * [mutex], so a load cannot overlap a write and keep rows from before it.
     */
    private class CarPlaceCachingDao(private val dao: ReminderDao) : ReminderDao by dao {
        @Volatile
        var snapshot: List<ReminderEntity>? = null
            private set

        override suspend fun activeCarAndPlace(): List<ReminderEntity> =
            snapshot ?: dao.activeCarAndPlace().also { snapshot = it }

        override suspend fun insert(row: ReminderEntity): Long = write { dao.insert(row) }

        override suspend fun update(row: ReminderEntity) = write { dao.update(row) }

        override suspend fun delete(row: ReminderEntity) = write { dao.delete(row) }

        override suspend fun deleteById(id: Long) = write { dao.deleteById(id) }

        override suspend fun deleteFinishedBefore(cutoffMs: Long): Int =
            write { dao.deleteFinishedBefore(cutoffMs) }

        // finally: a cancelled Room call may still have committed.
        private inline fun <T> write(change: () -> T): T =
            try {
                change()
            } finally {
                snapshot = null
            }
    }
}
