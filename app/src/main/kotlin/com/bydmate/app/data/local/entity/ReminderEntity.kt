package com.bydmate.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One stored reminder (Section 4.5.7), added to the database by migration 25 -> 26.
 *
 * The same table holds both families: a **time** reminder (kind `time`) is an index row over an
 * item in the phone calendar, with [calendarEventId] once the phone created it and
 * [pendingCalendar] while it waits for the phone; every other kind is a car or place reminder
 * that lives only in the car.
 *
 * @property text the reminder in the driver's words, also the calendar item title for a time reminder.
 * @property source the driver's utterance that created it.
 * @property kind one of the `ReminderKind` wire values: `time`, `arrive`, `leave`, `car_start`,
 *   `park`, `battery_below` or `odometer`.
 * @property placeId saved place id of a place trigger, or null for a slot, an address or a ref.
 * @property lat latitude of the place trigger centre; null when the place is unresolved.
 * @property lon longitude of the place trigger centre; null when the place is unresolved.
 * @property label human label of the place trigger ("home", "work", a saved place or address label).
 * @property radiusM trigger radius in metres for `arrive` and `leave` reminders (both the
 *   approach distance and the leave radius override); null uses `reminders_arrive_m` for
 *   `arrive` and `reminders_leave_m` for `leave`.
 * @property value battery percentage (`battery_below`) or kilometre reading (`odometer`).
 * @property atMs epoch milliseconds of a time trigger; the first occurrence of a repeating one.
 * @property rrule RRULE of a repeating time reminder; null for a single occurrence.
 * @property daysMask weekday mask of a car or place reminder (bit 0 Monday .. bit 6 Sunday); 0
 *   means every day.
 * @property repeat one of the `ReminderRepeat` wire values: `once`, `every_time` or a time repeat.
 * @property state one of the `ReminderState` wire values: `active`, `done` or `cancelled`.
 * @property armed trigger state of the shared detectors (approach, leave, thresholds, odometer).
 * @property pendingDelivery true from the moment a reminder fired until its initiative was
 *   delivered; a row still pending at the next start is delivered late ("Earlier reminder").
 * @property lastFiredAt epoch milliseconds of the last fire; anchors the hourly `every_time`
 *   cooldown and the next occurrence of a repeating time reminder.
 * @property firedCount number of times the reminder fired.
 * @property calendarEventId id of the phone calendar item of a time reminder; null while pending.
 * @property pendingCalendar true while a time reminder waits for the phone (`phone_unavailable`,
 *   store-and-forward): it is announced in the car and pushed when the link reconnects.
 * @property snoozeUntilMs epoch milliseconds of a car-only snooze ("In 10 min") of a time reminder.
 * @property pendingOpKey idempotency key of the calendar create, and of the row creation for a
 *   confirmed write; reuse it on every retry so a replayed write never duplicates the item.
 */
@Entity(
    tableName = "reminders",
    indices = [
        Index(value = ["state"]),
        Index(value = ["kind"]),
        Index(value = ["calendar_event_id"]),
    ]
)
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "text") val text: String,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "place_id") val placeId: Long? = null,
    @ColumnInfo(name = "lat") val lat: Double? = null,
    @ColumnInfo(name = "lon") val lon: Double? = null,
    @ColumnInfo(name = "label") val label: String? = null,
    @ColumnInfo(name = "radius_m") val radiusM: Int? = null,
    @ColumnInfo(name = "value") val value: Int? = null,
    @ColumnInfo(name = "at_ms") val atMs: Long? = null,
    @ColumnInfo(name = "rrule") val rrule: String? = null,
    @ColumnInfo(name = "days_mask") val daysMask: Int = 0,
    @ColumnInfo(name = "repeat") val repeat: String,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "armed") val armed: Boolean = false,
    @ColumnInfo(name = "pending_delivery") val pendingDelivery: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_fired_at") val lastFiredAt: Long? = null,
    @ColumnInfo(name = "fired_count") val firedCount: Int = 0,
    @ColumnInfo(name = "calendar_event_id") val calendarEventId: String? = null,
    @ColumnInfo(name = "pending_calendar") val pendingCalendar: Boolean = false,
    @ColumnInfo(name = "snooze_until_ms") val snoozeUntilMs: Long? = null,
    @ColumnInfo(name = "pending_op_key") val pendingOpKey: String? = null,
)
