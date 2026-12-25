package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.bydmate.app.data.local.entity.ReminderEntity

/** Room access to the `reminders` table (Section 4.5.7); all calls are suspend and run off the main thread. */
@Dao
@Suppress("TooManyFunctions")
interface ReminderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: ReminderEntity): Long

    @Update
    suspend fun update(row: ReminderEntity)

    @Delete
    suspend fun delete(row: ReminderEntity)

    @Query("DELETE FROM reminders WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM reminders WHERE id = :id")
    suspend fun byId(id: Long): ReminderEntity?

    @Query("SELECT * FROM reminders ORDER BY created_at ASC, id ASC")
    suspend fun all(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE state = 'active' ORDER BY created_at ASC, id ASC")
    suspend fun active(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE state = 'active' AND kind = 'time' ORDER BY at_ms ASC, id ASC")
    suspend fun activeTime(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE state = 'active' AND kind != 'time' ORDER BY created_at ASC, id ASC")
    suspend fun activeCarAndPlace(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE state = 'done' AND pending_delivery = 0 ORDER BY updated_at DESC, id DESC")
    suspend fun done(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE pending_delivery = 1 ORDER BY updated_at ASC, id ASC")
    suspend fun pendingDelivery(): List<ReminderEntity>

    /**
     * Active time reminders waiting for the phone (`pending_calendar`, store-and-forward). Rows
     * that already fired and are waiting to be spoken, done rows and cancelled rows are not
     * pushed (REM-14).
     */
    @Query(
        "SELECT * FROM reminders WHERE pending_calendar = 1 AND state = 'active' " +
            "AND pending_delivery = 0 ORDER BY created_at ASC, id ASC",
    )
    suspend fun pendingCalendar(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE kind = 'time' AND calendar_event_id IS NOT NULL ORDER BY id ASC")
    suspend fun withCalendarEvent(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE pending_op_key = :opKey LIMIT 1")
    suspend fun byPendingOpKey(opKey: String): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE calendar_event_id = :eventId LIMIT 1")
    suspend fun byCalendarEventId(eventId: String): ReminderEntity?

    /**
     * Removes done and cancelled rows last updated before [cutoffMs]; returns the deleted count.
     * Rows still waiting to be announced (`pending_delivery = 1`) are never purged (REM-03).
     */
    @Query(
        "DELETE FROM reminders WHERE state IN ('done', 'cancelled') " +
            "AND pending_delivery = 0 AND updated_at < :cutoffMs",
    )
    suspend fun deleteFinishedBefore(cutoffMs: Long): Int
}
