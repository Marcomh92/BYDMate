@file:Suppress("MatchingDeclarationName") // test fakes file: holds the DAO fake plus the row factory

package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.dao.ReminderDao
import com.bydmate.app.data.local.entity.ReminderEntity

/**
 * Local test doubles for the reminders suites (P10-T1): an in-memory [ReminderDao] that mirrors
 * the SQL ordering of the real DAO, and a reminder row factory with invented fixture data.
 *
 * Logic verified: none directly; the suites built on these fakes verify the detector rules,
 * the engine delivery lifecycle and the reminder service contracts.
 */
class FakeReminderDao : ReminderDao {

    private val rows = LinkedHashMap<Long, ReminderEntity>()
    private var nextId = 1L

    /** Number of `activeTime` loads; the time-index test asserts the cache avoids reloads. */
    var activeTimeLoads = 0

    /** Direct row seeding that bypasses id allocation bookkeeping of [insert]. */
    fun seed(row: ReminderEntity): ReminderEntity {
        val stored = if (row.id == 0L) row.copy(id = nextId++) else row
        if (stored.id >= nextId) nextId = stored.id + 1
        rows[stored.id] = stored
        return stored
    }

    fun stored(id: Long): ReminderEntity? = rows[id]

    fun count(): Int = rows.size

    override suspend fun insert(row: ReminderEntity): Long {
        val storedRow = seed(row)
        return storedRow.id
    }

    override suspend fun update(row: ReminderEntity) {
        rows[row.id] = row
    }

    override suspend fun delete(row: ReminderEntity) {
        rows.remove(row.id)
    }

    override suspend fun deleteById(id: Long) {
        rows.remove(id)
    }

    override suspend fun byId(id: Long): ReminderEntity? = rows[id]

    override suspend fun all(): List<ReminderEntity> =
        rows.values.sortedWith(compareBy({ it.createdAt }, { it.id }))

    override suspend fun active(): List<ReminderEntity> =
        all().filter { it.state == ReminderState.ACTIVE.wire }

    override suspend fun activeTime(): List<ReminderEntity> {
        activeTimeLoads += 1
        return rows.values
            .filter { it.state == ReminderState.ACTIVE.wire && it.kind == ReminderKind.TIME.wire }
            .sortedWith(compareBy({ it.atMs }, { it.id }))
    }

    override suspend fun activeCarAndPlace(): List<ReminderEntity> =
        all().filter { it.state == ReminderState.ACTIVE.wire && it.kind != ReminderKind.TIME.wire }

    override suspend fun done(): List<ReminderEntity> =
        rows.values
            .filter { it.state == ReminderState.DONE.wire && !it.pendingDelivery }
            .sortedWith(compareByDescending<ReminderEntity> { it.updatedAt }.thenByDescending { it.id })

    override suspend fun pendingDelivery(): List<ReminderEntity> =
        rows.values
            .filter { it.pendingDelivery }
            .sortedWith(compareBy({ it.updatedAt }, { it.id }))

    override suspend fun pendingCalendar(): List<ReminderEntity> =
        all().filter {
            it.pendingCalendar && it.state == ReminderState.ACTIVE.wire && !it.pendingDelivery
        }

    override suspend fun withCalendarEvent(): List<ReminderEntity> =
        rows.values
            .filter { it.kind == ReminderKind.TIME.wire && it.calendarEventId != null }
            .sortedBy { it.id }

    override suspend fun byPendingOpKey(opKey: String): ReminderEntity? =
        rows.values.firstOrNull { it.pendingOpKey == opKey }

    override suspend fun byCalendarEventId(eventId: String): ReminderEntity? =
        rows.values.firstOrNull { it.calendarEventId == eventId }

    override suspend fun deleteFinishedBefore(cutoffMs: Long): Int {
        val victims = rows.values.filter {
            (it.state == ReminderState.DONE.wire || it.state == ReminderState.CANCELLED.wire) &&
                !it.pendingDelivery && it.updatedAt < cutoffMs
        }
        victims.forEach { rows.remove(it.id) }
        return victims.size
    }
}

/** Builds a stored reminder row with invented fixture data; only the given fields differ. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun reminderRow(
    id: Long = 0,
    text: String = "Invented reminder text",
    source: String = "remind me about the invented thing",
    kind: ReminderKind = ReminderKind.CAR_START,
    placeId: Long? = null,
    lat: Double? = null,
    lon: Double? = null,
    label: String? = null,
    radiusM: Int? = null,
    value: Int? = null,
    atMs: Long? = null,
    rrule: String? = null,
    daysMask: Int = 0,
    repeat: ReminderRepeat = ReminderRepeat.ONCE,
    state: ReminderState = ReminderState.ACTIVE,
    armed: Boolean = false,
    pendingDelivery: Boolean = false,
    createdAt: Long = 1_700_000_000_000L,
    updatedAt: Long = createdAt,
    lastFiredAt: Long? = null,
    firedCount: Int = 0,
    calendarEventId: String? = null,
    pendingCalendar: Boolean = false,
    snoozeUntilMs: Long? = null,
    pendingOpKey: String? = null,
): ReminderEntity = ReminderEntity(
    id = id,
    text = text,
    source = source,
    kind = kind.wire,
    placeId = placeId,
    lat = lat,
    lon = lon,
    label = label,
    radiusM = radiusM,
    value = value,
    atMs = atMs,
    rrule = rrule,
    daysMask = daysMask,
    repeat = repeat.wire,
    state = state.wire,
    armed = armed,
    pendingDelivery = pendingDelivery,
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastFiredAt = lastFiredAt,
    firedCount = firedCount,
    calendarEventId = calendarEventId,
    pendingCalendar = pendingCalendar,
    snoozeUntilMs = snoozeUntilMs,
    pendingOpKey = pendingOpKey,
)
