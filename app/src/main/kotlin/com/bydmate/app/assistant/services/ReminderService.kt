package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.ReminderCancelResult
import com.bydmate.app.assistant.ports.ReminderFailure
import com.bydmate.app.assistant.ports.ReminderHints
import com.bydmate.app.assistant.ports.ReminderPort
import com.bydmate.app.assistant.ports.ReminderSaveResult
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.automation.triggers.ApproachDetector
import com.bydmate.app.data.automation.triggers.LeaveDetector
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderCanceller
import com.bydmate.app.data.reminders.ReminderFixes
import com.bydmate.app.data.reminders.ReminderInitiativeKeys
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.ReminderTextFormat
import com.bydmate.app.data.reminders.isSeries
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.repeatEnum
import com.bydmate.app.phonelink.LinkOpKeys
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import javax.inject.Provider

/**
 * Operations on reminders for the `reminders` tool and the reminder proposal handler
 * (Sections 4.5.2, 4.5.5 and 4.5.6): saving both families, listing, canceling, and the Done/Later
 * card actions, plus the `r<n>` entity views the model sees.
 *
 * The runtime evaluation and delivery live in `ReminderEngine`; this service only changes what a
 * driver turn or a confirmed proposal asks for. Phone writes run outside the repository lock so
 * a slow phone never blocks the engine.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class ReminderService(
    private val repository: ReminderRepository,
    private val refs: ReminderRefs,
    private val gateway: ReminderCalendarGateway,
    private val settings: AssistantSettings,
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val engine: Provider<AssistantEngine>,
    private val clock: (() -> Long)? = null,
    private val isPhonePaired: () -> Boolean = { true },
) : ReminderPort {
    @Volatile
    private var queue: ReminderCanceller? = null

    /** Binds the cancel-by-key hook used when a queued reminder is cancelled, done or latered. */
    fun bindQueue(canceller: ReminderCanceller) {
        queue = canceller
    }

    /** One clock for reminder timestamps and snoozes (D-4): the explicit [clock], else the phone clock. */
    private fun serviceNow(): Long = clock?.invoke() ?: gateway.nowMs()

    /** Wall-clock time of the car for comparing against a fix's wall timestamp (REM-05). */
    private fun wallNow(): Long = clock?.invoke() ?: System.currentTimeMillis()

    /** The entity view of [row] in [entities], allocating or reusing its `r<n>` ref. */
    override fun view(entities: EntityStore, row: ReminderEntity, turnId: Long): Entity.Reminder {
        val zone = gateway.phoneZone()
        val now = serviceNow()
        val trigger = ReminderTextFormat.trigger(row, zone, now)
        val where = ReminderTextFormat.where(row)
        val ref = refs.refFor(entities, row.id) { entityRef ->
            Entity.Reminder(
                ref = entityRef,
                level = EntityLevel.SUMMARY,
                provenance = Provenance(tool = TOOL_NAME, backend = BACKEND, turnId = turnId),
                text = row.text,
                trigger = trigger,
                where = where,
                rowId = row.id,
            )
        }
        return entities.reminder(ref) ?: Entity.Reminder(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(tool = TOOL_NAME, backend = BACKEND, turnId = turnId),
            text = row.text,
            trigger = trigger,
            where = where,
            rowId = row.id,
        )
    }

    /** Active reminders in creation order; the `reminders{list}` rows. */
    override suspend fun active(): List<ReminderEntity> = repository.active()

    /** One row by id, or null when it was removed. */
    override suspend fun byId(id: Long): ReminderEntity? = repository.byId(id)

    /** The stored row id of [ref] in [entities], or null when this conversation never mapped it. */
    override fun rowIdFor(entities: EntityStore, ref: EntityRef): Long? = refs.rowIdFor(entities, ref)

    /** Drops the ref mapping of [rowId] in [entities] after the row was removed. */
    override fun forget(entities: EntityStore, rowId: Long) = refs.forget(entities, rowId)

    /** True when a row was already created for the idempotency key [opKey]. */
    override suspend fun existsForOpKey(opKey: String): Boolean =
        repository.locked { table -> table.byPendingOpKey(opKey) != null }

    /**
     * Stores a car or place reminder. Its initial armed flag follows the current GPS fix: an
     * arrival reminder is armed when the car is already more than R + 150 m away, a leave
     * reminder when the car starts inside the place radius, and the threshold reminders start
     * armed so crossing the threshold fires.
     */
    override suspend fun saveCarOrPlace(draft: ReminderEntity): ReminderEntity {
        val now = serviceNow()
        val kind = draft.kindEnum() ?: ReminderKind.CAR_START
        val armed = initialArmed(kind, draft, wallNow())
        val row = draft.copy(
            state = ReminderState.ACTIVE.wire,
            armed = armed,
            pendingDelivery = false,
            createdAt = now,
            updatedAt = now,
        )
        val id = repository.locked { table -> table.insert(row) }
        return row.copy(id = id)
    }

    private fun initialArmed(kind: ReminderKind, draft: ReminderEntity, now: Long): Boolean = when (kind) {
        ReminderKind.ARRIVE -> arriveArmed(draft, now)
        ReminderKind.LEAVE -> leaveArmed(draft, now)
        ReminderKind.BATTERY_BELOW, ReminderKind.ODOMETER -> true
        ReminderKind.CAR_START, ReminderKind.PARK, ReminderKind.TIME -> false
    }

    private fun arriveArmed(draft: ReminderEntity, now: Long): Boolean {
        val distance = placeDistanceMeters(draft, now) ?: return false
        val radius = draft.radiusM ?: settings.remindersArriveM()
        return ApproachDetector.initialArmed(distance, radius)
    }

    private fun leaveArmed(draft: ReminderEntity, now: Long): Boolean {
        val distance = placeDistanceMeters(draft, now) ?: return false
        val radius = LeaveDetector.effectiveRadiusM(draft.radiusM ?: settings.remindersLeaveM())
        return LeaveDetector.isInside(distance, radius)
    }

    /** Distance from the car to the reminder's place with a good GPS fix and both coordinates present. */
    private fun placeDistanceMeters(draft: ReminderEntity, now: Long): Double? {
        val placeLat = draft.lat ?: return null
        val placeLon = draft.lon ?: return null
        val location = feed.latestLocation() ?: signals.current().location ?: return null
        if (!ReminderFixes.isGoodFix(location, now)) return null
        return PlaceGeometry.distanceMeters(location.latitude, location.longitude, placeLat, placeLon)
    }

    /**
     * Saves a time reminder (Section 4.5.2). With [carOnly] it is stored immediately with
     * `pending_calendar = true` and pushed to the phone when the link reconnects; otherwise the
     * item is created in the phone calendar under the idempotency key [opKey] and the index row
     * carries the returned event id. While phone calendar use is off (D-1) the reminder lives in
     * the car only: nothing is read from or written to the phone, now or later.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override suspend fun saveTimeReminder(
        text: String,
        source: String,
        atMs: Long,
        repeat: ReminderRepeat,
        rrule: String?,
        opKey: String,
        carOnly: Boolean,
    ): ReminderSaveResult {
        val now = serviceNow()
        val calendarOn = settings.linkUseCalendar()
        val base = ReminderEntity(
            text = text,
            source = source,
            kind = ReminderKind.TIME.wire,
            atMs = atMs,
            rrule = rrule,
            daysMask = 0,
            repeat = repeat.wire,
            state = ReminderState.ACTIVE.wire,
            armed = false,
            pendingDelivery = false,
            createdAt = now,
            updatedAt = now,
            pendingCalendar = carOnly && calendarOn,
            pendingOpKey = opKey,
        )
        if (carOnly || !calendarOn) {
            val id = repository.locked { table -> table.insert(base) }
            return ReminderSaveResult.Saved(base.copy(id = id), pendingCalendar = base.pendingCalendar)
        }
        if (!gateway.isConnected()) {
            return ReminderSaveResult.Failed(ReminderFailure.PHONE_UNAVAILABLE, ReminderHints.PHONE_UNAVAILABLE)
        }
        val calendarId = when (val choice = gateway.resolveCalendarId()) {
            is CalendarChoice.Selected -> choice.calendarId
            CalendarChoice.NoCalendar ->
                return ReminderSaveResult.Failed(ReminderFailure.CALENDAR_UNAVAILABLE, ReminderHints.CALENDAR_MISSING)
            is CalendarChoice.Unavailable -> return failureForChoice(choice.status)
        }
        val draft = gateway.draft(text, atMs, rrule, calendarId)
        return when (val result = gateway.create(opKey, draft)) {
            is LinkResult.Ok -> {
                val row = base.copy(calendarEventId = result.value.eventId, pendingCalendar = false)
                val id = repository.locked { table -> table.insert(row) }
                ReminderSaveResult.Saved(row.copy(id = id), pendingCalendar = false)
            }
            is LinkResult.Err -> when (val status = result.failure.status) {
                LinkStatus.OUTCOME_UNKNOWN -> {
                    // The pending row with the same op_key is pushed (or replayed) on reconnect.
                    repository.locked { table -> table.insert(base.copy(pendingCalendar = true)) }
                    ReminderSaveResult.Failed(ReminderFailure.OUTCOME_UNKNOWN, ReminderHints.OUTCOME_UNKNOWN)
                }
                LinkStatus.PHONE_UNAVAILABLE ->
                    ReminderSaveResult.Failed(ReminderFailure.PHONE_UNAVAILABLE, ReminderHints.PHONE_UNAVAILABLE)
                LinkStatus.PERMISSION_MISSING ->
                    ReminderSaveResult.Failed(ReminderFailure.PERMISSION_MISSING, ReminderHints.PERMISSION_MISSING)
                LinkStatus.READ_ONLY_CALENDAR, LinkStatus.NOT_FOUND -> ReminderSaveResult.Failed(
                    ReminderFailure.CALENDAR_UNAVAILABLE,
                    ReminderHints.saveFailureHint(status),
                )
                else -> ReminderSaveResult.Failed(ReminderFailure.FAILED, ReminderHints.saveFailureHint(status))
            }
        }
    }

    private fun failureForChoice(status: LinkStatus): ReminderSaveResult.Failed = when (status) {
        LinkStatus.PHONE_UNAVAILABLE ->
            ReminderSaveResult.Failed(ReminderFailure.PHONE_UNAVAILABLE, ReminderHints.PHONE_UNAVAILABLE)
        LinkStatus.PERMISSION_MISSING ->
            ReminderSaveResult.Failed(ReminderFailure.PERMISSION_MISSING, ReminderHints.PERMISSION_MISSING)
        else -> ReminderSaveResult.Failed(ReminderFailure.FAILED, ReminderHints.saveFailureHint(status))
    }

    /**
     * Cancels [row]: a car or place row is deleted locally; a time reminder with a phone event
     * is first deleted from the phone calendar (the whole series) and then removed locally. A
     * phone event that is already gone (`not_found`) counts as cancelled. While no phone is
     * paired or phone calendar use is off (D-1), only the car row is removed and the phone keeps
     * its item.
     */
    override suspend fun cancel(row: ReminderEntity): ReminderCancelResult {
        val eventId = row.calendarEventId
        if (row.kindEnum() == ReminderKind.TIME && eventId != null && canWritePhone()) {
            deletePhoneSeries(eventId)?.let { return it }
        }
        val latest = repository.locked { table ->
            val current = table.byId(row.id)
            table.deleteById(row.id)
            current
        }
        val cancelled = latest ?: row
        queue?.cancel(
            ReminderInitiativeKeys.forRow(cancelled.id, cancelled.firedCount),
            ReminderInitiativeKeys.DROP_CANCELLED,
        )
        return ReminderCancelResult.Cancelled
    }

    private fun canWritePhone(): Boolean = settings.linkUseCalendar() && isPhonePaired()

    /** Deletes the phone series [eventId]; null when it is gone, else why the cancel must stop. */
    private suspend fun deletePhoneSeries(eventId: String): ReminderCancelResult.Failed? {
        val result = gateway.delete(LinkOpKeys.newOpKey(), eventId) as? LinkResult.Err ?: return null
        return when (result.failure.status) {
            LinkStatus.NOT_FOUND -> null
            LinkStatus.PHONE_UNAVAILABLE -> ReminderCancelResult.Failed(
                ReminderFailure.PHONE_UNAVAILABLE,
                ReminderHints.CANCEL_PHONE_UNAVAILABLE,
            )
            LinkStatus.OUTCOME_UNKNOWN -> ReminderCancelResult.Failed(
                ReminderFailure.OUTCOME_UNKNOWN,
                ReminderHints.CANCEL_OUTCOME_UNKNOWN,
            )
            LinkStatus.PERMISSION_MISSING -> ReminderCancelResult.Failed(
                ReminderFailure.PERMISSION_MISSING,
                ReminderHints.PERMISSION_MISSING,
            )
            else -> ReminderCancelResult.Failed(ReminderFailure.FAILED, ReminderHints.CANCEL_FAILED)
        }
    }

    /** Marks a reminder done at the service clock; the [now] overload records an explicit timestamp. */
    override suspend fun markDone(rowId: Long): ReminderEntity? = markDone(rowId, serviceNow())

    /**
     * Marks a reminder done. A repeating time reminder (daily..yearly) stays active and only
     * skips the current occurrence: the phone calendar series keeps running and must remain
     * cancellable from the car; `lastFiredAt` already points at the skipped occurrence, so the
     * next occurrence is evaluated on the row's RRULE. An `every_time` car or place reminder also
     * stays active: "done" answers this occurrence, only a cancel ends the reminder. Every other
     * reminder becomes `done`.
     * A queued (not yet spoken) delivery of the reminder is cancelled (REM-07).
     */
    suspend fun markDone(rowId: Long, now: Long): ReminderEntity? {
        val result = repository.locked { table ->
            val row = table.byId(rowId) ?: return@locked null
            val recurs = if (row.kindEnum() == ReminderKind.TIME) {
                row.isSeries()
            } else {
                row.repeatEnum() == ReminderRepeat.EVERY_TIME
            }
            val updated = row.copy(
                state = if (recurs) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
                pendingDelivery = false,
                snoozeUntilMs = null,
                updatedAt = now,
            )
            table.update(updated)
            Pair(row, updated)
        } ?: return null
        queue?.cancel(
            ReminderInitiativeKeys.forRow(result.first.id, result.first.firedCount),
            ReminderInitiativeKeys.DROP_DONE,
        )
        return result.second
    }

    /** Postpones a reminder at the service clock; the [now] overload records an explicit timestamp. */
    override suspend fun postpone(rowId: Long): ReminderEntity? = postpone(rowId, serviceNow())

    /**
     * Postpones a fired reminder. A time reminder is re-armed for a car-only snooze in 10 minutes
     * (`snooze_until_ms`). A `car_start` reminder becomes active again with `firedCount` reset so
     * a `once` one fires at the next start. Other car and place reminders go back to active,
     * unarmed, for their next occurrence; a `once` odometer reminder has no second occurrence
     * once the odometer passed its threshold, so it ends as `done` instead of staying active.
     * A queued (not yet spoken) delivery of the reminder is cancelled (REM-07).
     */
    suspend fun postpone(rowId: Long, now: Long): ReminderEntity? {
        val result = repository.locked { table ->
            val row = table.byId(rowId) ?: return@locked null
            val kind = row.kindEnum()
            val updated = when {
                kind == ReminderKind.TIME -> row.copy(
                    state = ReminderState.ACTIVE.wire,
                    pendingDelivery = false,
                    snoozeUntilMs = now + SNOOZE_MS,
                    updatedAt = now,
                )
                kind == ReminderKind.ODOMETER && row.repeatEnum() != ReminderRepeat.EVERY_TIME -> row.copy(
                    state = ReminderState.DONE.wire,
                    armed = false,
                    pendingDelivery = false,
                    updatedAt = now,
                )
                kind == ReminderKind.CAR_START -> row.copy(
                    state = ReminderState.ACTIVE.wire,
                    armed = false,
                    pendingDelivery = false,
                    firedCount = 0,
                    updatedAt = now,
                )
                else -> row.copy(
                    state = ReminderState.ACTIVE.wire,
                    armed = false,
                    pendingDelivery = false,
                    updatedAt = now,
                )
            }
            table.update(updated)
            Pair(row, updated)
        } ?: return null
        queue?.cancel(
            ReminderInitiativeKeys.forRow(result.first.id, result.first.firedCount),
            ReminderInitiativeKeys.DROP_POSTPONED,
        )
        return result.second
    }

    /** Queues the `reminder rN done by the driver` event for the next turn. */
    override fun recordDone(ref: EntityRef) {
        engine.get().recordEvent(ConversationEvents.reminderDone(ref))
    }

    /** Queues the `reminder rN postponed` event for the next turn. */
    override fun recordPostponed(ref: EntityRef) {
        engine.get().recordEvent(ConversationEvents.reminderPostponed(ref))
    }

    /** The repeat of [row]; convenience for callers that only need the enum. */
    fun repeatOf(row: ReminderEntity): ReminderRepeat = row.repeatEnum()

    companion object {
        /** Car-only snooze of a time reminder after "In 10 min" (Section 4.5.6). */
        const val SNOOZE_MS: Long = 10 * 60_000L

        private const val TOOL_NAME = "reminders"
        private const val BACKEND = ""
    }
}
