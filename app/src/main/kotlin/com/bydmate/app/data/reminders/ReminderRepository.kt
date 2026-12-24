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
    @Volatile
    private var carPlaceSnapshot: List<ReminderEntity>? = null

    /**
     * Runs [block] with exclusive access to the table; never call it recursively. A mutating
     * block invalidates the time-reminder snapshot ([invalidatesTime] false for blocks that only
     * touch car and place rows, so time evaluation keeps its cached rows).
     */
    suspend fun <T> locked(invalidatesTime: Boolean = true, block: suspend (ReminderDao) -> T): T =
        mutex.withLock {
            val result = block(dao)
            carPlaceSnapshot = null
            if (invalidatesTime) timeIndex.invalidate()
            result
        }

    /** Runs a read-only [block] under the lock without invalidating the in-memory snapshots. */
    suspend fun <T> read(block: suspend (ReminderDao) -> T): T = mutex.withLock { block(dao) }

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
     * Active car and place reminders from an in-memory snapshot, so the feed tick sees an empty
     * set without taking the table lock or reloading from Room.
     */
    suspend fun activeCarAndPlaceIndexed(): List<ReminderEntity> {
        carPlaceSnapshot?.let { return it }
        return mutex.withLock {
            carPlaceSnapshot ?: dao.activeCarAndPlace().also { carPlaceSnapshot = it }
        }
    }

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
}
