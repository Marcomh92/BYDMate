package com.bydmate.app.data.reminders

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.automation.triggers.ApproachDetector
import com.bydmate.app.data.automation.triggers.CarStartDetector
import com.bydmate.app.data.automation.triggers.LeaveDetector
import com.bydmate.app.data.automation.triggers.ParkDetector
import com.bydmate.app.data.automation.triggers.ThresholdDetector
import com.bydmate.app.data.automation.triggers.TriggerSchedule
import com.bydmate.app.data.local.dao.ReminderDao
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.LinkOpKeys
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import java.time.DayOfWeek
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Evaluates and delivers reminders (Section 4.5): car and place triggers on every
 * [CarSignalsFeed] tick, time reminders every second, and the phone-calendar sync (verify and
 * store-and-forward) on link connection and periodically.
 *
 * Delivery goes through [InitiativeEngine] as P1 [InitiativeKind.REMINDER] initiatives carrying
 * the spoken phrase and the reminder card. A row stays `pendingDelivery` until its initiative
 * has left [InitiativeEngine.pendingSnapshot], so a delivery cut short (car off, process restart)
 * is announced late at the next car start, as `<Earlier reminder>`.
 *
 * Only one delivery evaluation runs at a time: the tick collector, the signal-event collector,
 * the second timer and the link collector share the repository lock, and the phone calls happen
 * outside it.
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class ReminderEngine(
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val repository: ReminderRepository,
    private val service: ReminderService,
    private val gateway: ReminderCalendarGateway,
    private val initiativeEngine: InitiativeEngine,
    private val conversationStore: ConversationStore,
    private val engine: Provider<AssistantEngine>,
    private val settings: AssistantSettings,
    private val cardFactory: EntityCardFactory,
    private val navStore: NavigationStateStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val phrases = PhraseCatalog()
    private val inFlightLock = Any()
    private val inFlight = LinkedHashMap<String, InFlight>()
    private val firstObservation = HashSet<Long>()
    private val approachHistory = ApproachDetector.History()
    private val parkDetector = ParkDetector(ParkDetector.BELT_UNBUCKLED_RULE_DEFAULT)
    private val syncMutex = Mutex()
    private val started = AtomicBoolean(false)
    private var linkConnected = false
    private var lastSyncAtMs = 0L
    private var lastPurgeAtMs = 0L
    private var pushFailureCount = 0
    private var pushBackoffUntilMs = 0L

    /** Starts the feed, signal, link and one-second collectors in [scope]; a second call is a no-op. */
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { feed.ticks.collect { onTick(it) } }
        scope.launch { signals.events.collect { onSignalEvent(it) } }
        scope.launch {
            gateway.linkState.collect { state ->
                val connected = state is LinkState.Connected
                val wasConnected = linkConnected
                linkConnected = connected
                if (connected && !wasConnected) {
                    lastSyncAtMs = 0L
                    pushFailureCount = 0
                    pushBackoffUntilMs = 0L
                    syncWithPhone()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                onSecond()
            }
        }
    }

    private suspend fun onTick(tick: CarSignalsTick) {
        val now = if (tick.receivedAtWallMs > 0L) tick.receivedAtWallMs else clock()
        val sig = signals.current()
        val location = tick.location ?: feed.latestLocation() ?: sig.location
        evaluateCarAndPlace(now, sig, tick, location)
    }

    private suspend fun evaluateCarAndPlace(
        now: Long,
        sig: CarSignals,
        tick: CarSignalsTick,
        location: CarLocation?,
    ) {
        // No car/place reminder means no lock and no snapshot invalidation on the 1 s feed ticks.
        if (repository.activeCarAndPlaceIndexed().isEmpty()) return
        repository.locked(invalidatesTime = false) { table ->
            val rows = table.activeCarAndPlace()
            val activeIds = rows.mapTo(HashSet()) { it.id }
            approachHistory.retain(activeIds)
            firstObservation.retainAll(activeIds)
            for (row in rows) {
                when (row.kindEnum()) {
                    ReminderKind.ARRIVE -> evaluateArrive(table, row, now, sig, tick, location)
                    ReminderKind.LEAVE -> evaluateLeave(table, row, now, location)
                    ReminderKind.BATTERY_BELOW -> evaluateBattery(table, row, now, sig, tick)
                    ReminderKind.ODOMETER -> evaluateOdometer(table, row, now, tick, sig)
                    else -> Unit
                }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private suspend fun evaluateArrive(
        table: ReminderDao,
        row: ReminderEntity,
        now: Long,
        sig: CarSignals,
        tick: CarSignalsTick,
        location: CarLocation?,
    ) {
        val placeLat = row.lat ?: return
        val placeLon = row.lon ?: return
        val radius = row.radiusM ?: settings.remindersArriveM()
        if (!TriggerSchedule.weekdayAllowed(row.daysMask, now, gateway.phoneZone())) return
        var armed = row.armed
        if (location != null) {
            val distance = PlaceGeometry.distanceMeters(location.latitude, location.longitude, placeLat, placeLon)
            val first = firstObservation.add(row.id)
            if (first && !armed && ApproachDetector.initialArmed(distance, radius)) {
                armed = true
                table.update(row.copy(armed = true, updatedAt = now))
            } else if (!first && !armed && ApproachDetector.shouldArm(distance, radius)) {
                armed = true
                table.update(row.copy(armed = true, updatedAt = now))
            }
            val fell = approachHistory.fell(row.id, now, distance)
            approachHistory.observe(row.id, now, distance)
            val speed = sig.speedKmh ?: tick.data.speed?.toDouble()
            val fix = ApproachDetector.Fix(
                distanceM = distance,
                radiusM = radius,
                accuracyMeters = location.accuracyMeters,
                distanceFell = fell,
                speedKmh = speed,
            )
            if (ApproachDetector.shouldFire(armed, fix)) {
                fireRow(table, row.copy(armed = true), now)
                return
            }
        }
        if (routeAwareFire(tick, placeLat, placeLon, radius)) {
            fireRow(table, row.copy(armed = true), now)
        }
    }

    private fun routeAwareFire(tick: CarSignalsTick, placeLat: Double, placeLon: Double, radius: Int): Boolean {
        val nav = tick.nav
        if (!nav.guidanceActive) return false
        val route = navStore.current()
        val endLat = route?.destinationLat ?: route?.currentTarget?.lat
        val endLon = route?.destinationLon ?: route?.currentTarget?.lon
        return ApproachDetector.routeAwareFire(
            ApproachDetector.RouteCheck(
                guidanceActive = nav.guidanceActive,
                remainingRouteMeters = nav.totalDistanceMeters,
                routeEndLat = endLat,
                routeEndLon = endLon,
                placeLat = placeLat,
                placeLon = placeLon,
                radiusM = radius,
            ),
        )
    }

    private suspend fun evaluateLeave(table: ReminderDao, row: ReminderEntity, now: Long, location: CarLocation?) {
        val placeLat = row.lat ?: return
        val placeLon = row.lon ?: return
        val radius = LeaveDetector.effectiveRadiusM(row.radiusM ?: settings.remindersLeaveM())
        if (location == null) return
        val distance = PlaceGeometry.distanceMeters(location.latitude, location.longitude, placeLat, placeLon)
        if (!row.armed) {
            if (LeaveDetector.isInside(distance, radius)) table.update(row.copy(armed = true, updatedAt = now))
            return
        }
        if (!LeaveDetector.movedBeyond(distance, radius)) return
        if (!TriggerSchedule.weekdayAllowed(row.daysMask, now, gateway.phoneZone())) return
        // A blocked (still cooling down) edge disarms so a new entry is required before it fires again.
        if (!fireRow(table, row, now)) table.update(row.copy(armed = false, updatedAt = now))
    }

    private suspend fun evaluateBattery(
        table: ReminderDao,
        row: ReminderEntity,
        now: Long,
        sig: CarSignals,
        tick: CarSignalsTick,
    ) {
        val soc = tick.data.soc ?: sig.socPercent ?: return
        val threshold = row.value ?: return
        val carOn = sig.powered || sig.driveReady
        val edge = ThresholdDetector.batteryStep(soc, threshold, row.armed, carOn)
        if (edge.fires && TriggerSchedule.weekdayAllowed(row.daysMask, now, gateway.phoneZone()) &&
            fireRow(table, row.copy(armed = edge.armed), now)
        ) {
            return
        }
        if (edge.armed != row.armed) table.update(row.copy(armed = edge.armed, updatedAt = now))
    }

    private suspend fun evaluateOdometer(
        table: ReminderDao,
        row: ReminderEntity,
        now: Long,
        tick: CarSignalsTick,
        sig: CarSignals,
    ) {
        val odometer = tick.data.mileage ?: sig.odometerKm ?: return
        val threshold = row.value ?: return
        val edge = ThresholdDetector.odometerStep(odometer, threshold, row.armed)
        if (edge.fires && TriggerSchedule.weekdayAllowed(row.daysMask, now, gateway.phoneZone()) &&
            fireRow(table, row.copy(armed = edge.armed), now)
        ) {
            return
        }
        if (edge.armed != row.armed) table.update(row.copy(armed = edge.armed, updatedAt = now))
    }

    /**
     * Fires a car or place reminder row: marks it fired and done (or active again for
     * `every_time`), records the fire and submits its P1 initiative. Returns false when an
     * `every_time` row is still within its one-hour cooldown.
     */
    private suspend fun fireRow(table: ReminderDao, row: ReminderEntity, now: Long): Boolean {
        val everyTime = row.repeatEnum() == ReminderRepeat.EVERY_TIME
        if (everyTime && TriggerSchedule.withinCooldown(row.lastFiredAt, now)) return false
        val updated = row.copy(
            state = if (everyTime) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
            armed = false,
            pendingDelivery = true,
            lastFiredAt = now,
            firedCount = row.firedCount + 1,
            updatedAt = now,
        )
        table.update(updated)
        approachHistory.drop(row.id)
        submitInitiative(updated, now, late = false)
        return true
    }

    private fun submitInitiative(row: ReminderEntity, now: Long, late: Boolean) {
        val kind = row.kindEnum() ?: return
        val zone = gateway.phoneZone()
        val trigger = ReminderTextFormat.trigger(row, zone, now)
        // A reminder fire is a SYSTEM path: it must not reset the conversation idle timer.
        val conversation = conversationStore.acquire(markActivity = false)
        val entities = conversation.entityStore
        val entity = service.view(entities, row, 0L)
        val ref = entity.ref

        val card = cardFactory.reminderCard("${CARD_PREFIX}${row.id}-${row.firedCount}", entity, fired = true)
        val initiativeId = "${INITIATIVE_PREFIX}${row.id}-${row.firedCount}"
        val language = settings.voiceLanguage()
        val latePhrase = phrases.earlierReminder(language, row.text)
        val initiative = Initiative(
            id = initiativeId,
            kind = InitiativeKind.REMINDER,
            text = if (late) latePhrase else phrases.reminder(language, row.text),
            triggerAttributes = mapOf(ATTR_REF to ref.value),
            card = card,
            createdAtMs = now,
            capNavigationHold = kind == ReminderKind.ARRIVE || kind == ReminderKind.PARK,
            lateText = latePhrase,
        )
        if (!initiativeEngine.submit(initiative)) return
        synchronized(inFlightLock) {
            inFlight[initiativeId] = InFlight(row.id, ref, row.text, trigger, late)
        }
    }

    private suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> onStart(event)
            is CarSignalEvent.Off -> onOff(event)
            else -> Unit
        }
    }

    private suspend fun onStart(event: CarSignalEvent.Start) {
        parkDetector.reset()
        val now = event.atMs
        val location = feed.latestLocation() ?: signals.current().location
        val zone = gateway.phoneZone()
        // Missed car-only time reminders are marked and submitted first; pending rows marked while
        // the process was not running are then delivered late below.
        evaluateTime(gateway.nowMs(), carOn = true)
        repository.locked { table ->
            fireCarStartRows(table, now, zone)
            fireLeaveAtStartRows(table, now, location, zone)
            deliverPendingLate(table, now)
        }
    }

    private suspend fun fireCarStartRows(table: ReminderDao, now: Long, zone: ZoneId) {
        for (row in table.activeCarAndPlace()) {
            if (qualifiesCarStart(row, now, zone)) fireRow(table, row, now)
        }
    }

    private fun qualifiesCarStart(row: ReminderEntity, now: Long, zone: ZoneId): Boolean {
        if (row.kindEnum() != ReminderKind.CAR_START) return false
        val check = CarStartDetector.StartCheck(
            everyTime = row.repeatEnum() == ReminderRepeat.EVERY_TIME,
            firedCount = row.firedCount,
            lastFiredAtMs = row.lastFiredAt,
            startAtMs = now,
            daysMask = row.daysMask,
            zone = zone,
        )
        return CarStartDetector.qualifies(check)
    }

    private suspend fun fireLeaveAtStartRows(
        table: ReminderDao,
        now: Long,
        location: CarLocation?,
        zone: ZoneId,
    ) {
        if (location == null) return
        for (row in table.activeCarAndPlace()) {
            if (isLeaveAtStart(row, location, now, zone)) fireLeaveRow(table, row, now)
        }
    }

    private fun isLeaveAtStart(row: ReminderEntity, location: CarLocation, now: Long, zone: ZoneId): Boolean {
        if (row.kindEnum() != ReminderKind.LEAVE) return false
        val placeLat = row.lat ?: return false
        val placeLon = row.lon ?: return false
        val radius = LeaveDetector.effectiveRadiusM(row.radiusM ?: settings.remindersLeaveM())
        val distance = PlaceGeometry.distanceMeters(location.latitude, location.longitude, placeLat, placeLon)
        if (!LeaveDetector.isInside(distance, radius)) return false
        return TriggerSchedule.weekdayAllowed(row.daysMask, now, zone)
    }

    private suspend fun fireLeaveRow(table: ReminderDao, row: ReminderEntity, now: Long) {
        // A blocked (still cooling down) edge disarms, like evaluateLeave.
        if (!fireRow(table, row, now)) table.update(row.copy(armed = false, updatedAt = now))
    }

    /**
     * Delivers reminders still marked `pendingDelivery` at the car start: rows whose delivery
     * was cut short (car off before the speech, or a process that died) as `<Earlier reminder>`.
     */
    private suspend fun deliverPendingLate(table: ReminderDao, now: Long) {
        val pending = table.pendingDelivery()
        if (pending.isEmpty()) return
        val activeRowIds = synchronized(inFlightLock) { inFlight.values.mapTo(HashSet()) { it.rowId } }
        for (row in pending) {
            if (row.id in activeRowIds) continue
            submitInitiative(row, now, late = true)
        }
    }

    /**
     * Marks reminders still in flight as late when the car turns off: only ids the initiative
     * engine still holds pending count, and the ignition-off park cause fires the park rows.
     */
    private suspend fun onOff(event: CarSignalEvent.Off) {
        val sig = signals.current()
        val cause = parkDetector.onIgnitionOff(sig.driveMillis)
        val pendingIds = initiativeEngine.pendingSnapshot().mapTo(HashSet()) { it.id }
        synchronized(inFlightLock) {
            inFlight.filterKeys { it in pendingIds }.values.forEach { it.late = true }
        }
        if (cause == null) return
        fireParkRows(event.atMs)
    }

    /** Fires active park rows for a park cause, honouring the weekday mask and cooldown. */
    private suspend fun fireParkRows(now: Long) {
        val zone = gateway.phoneZone()
        repository.locked { table ->
            for (row in table.activeCarAndPlace()) {
                if (row.kindEnum() == ReminderKind.PARK && TriggerSchedule.weekdayAllowed(row.daysMask, now, zone)) {
                    fireRow(table, row, now)
                }
            }
        }
    }

    private suspend fun onSecond() {
        val now = clock()
        settleDeliveries(now)
        val sig = signals.current()
        val carOn = sig.powered || sig.driveReady
        val parkCause = parkDetector.onTick(sig.gear, sig.driveMillis, carOn, sig.driverSeatbeltBelted?.not(), now)
        if (parkCause != null) fireParkRows(now)
        evaluateTime(gateway.nowMs(), carOn)
        maybePurge(now)
        maybeSync(now)
    }

    /** Clears `pendingDelivery` and records the event for reminders that left the initiative queue. */
    private suspend fun settleDeliveries(now: Long) {
        val pendingIds = initiativeEngine.pendingSnapshot().mapTo(HashSet()) { it.id }
        val delivered = synchronized(inFlightLock) {
            val finished = inFlight.filterKeys { it !in pendingIds }
            finished.keys.forEach { inFlight.remove(it) }
            finished.values.toList()
        }
        if (delivered.isEmpty()) return
        val recorder = engine.get()
        for (entry in delivered) {
            repository.locked { table ->
                table.byId(entry.rowId)?.let { row ->
                    if (row.pendingDelivery) table.update(row.copy(pendingDelivery = false, updatedAt = now))
                }
            }
            if (entry.late) {
                recorder.recordEvent(ConversationEvents.reminderDeliveredLate(entry.ref), now)
            } else {
                recorder.recordEvent(ConversationEvents.reminderFired(entry.ref, entry.text, entry.trigger), now)
            }
        }
    }

    private sealed interface TimePlan {
        val occurrence: Long
        val repeat: ReminderRepeat

        data class Fire(override val occurrence: Long, override val repeat: ReminderRepeat) : TimePlan
        data class Missed(override val occurrence: Long, override val repeat: ReminderRepeat) : TimePlan
        data class Skip(override val occurrence: Long, override val repeat: ReminderRepeat) : TimePlan
    }

    /**
     * Evaluates the active time reminders at [now], which must be read from
     * [ReminderCalendarGateway.nowMs] so occurrences are compared on the phone clock they were
     * resolved against. Rows with nothing to do are skipped on the cached [ReminderTimeIndex];
     * only a row that needs a state change takes the table lock. The plan is recomputed from the
     * row read under the lock, so an overlapping pass (car start) that already advanced the row
     * cannot have its plan applied twice.
     */
    private suspend fun evaluateTime(now: Long, carOn: Boolean) {
        val zone = gateway.phoneZone()
        for (row in repository.activeTimeIndexed()) {
            if (planTime(row, now, zone, carOn) == null) continue
            repository.locked { table ->
                val current = table.byId(row.id) ?: return@locked
                if (current.stateEnum() != ReminderState.ACTIVE) return@locked
                val fresh = planTime(current, now, zone, carOn) ?: return@locked
                applyTimePlan(table, current, fresh, now, zone, carOn)
            }
        }
    }

    private fun planTime(row: ReminderEntity, now: Long, zone: ZoneId, carOn: Boolean): TimePlan? {
        val atMs = row.atMs ?: return null
        val repeat = row.repeatEnum()
        val snooze = row.snoozeUntilMs
        val occurrence = if (snooze != null) {
            snooze
        } else {
            val rrule = if (repeat.isTimeRepeat) row.rrule else null
            RecurrenceEvaluator.nextFor(atMs, rrule, row.lastFiredAt ?: (atMs - 1L), zone) ?: return null
        }
        if (now < occurrence) return null
        val carOnlyPending = row.pendingCalendar
        val announce = carOnlyPending || settings.remindersAnnounceInCar()
        val dueNow = now - occurrence <= FIRE_GRACE_MS
        if (!dueNow) {
            return if (carOnlyPending) TimePlan.Missed(occurrence, repeat) else TimePlan.Skip(occurrence, repeat)
        }
        if (!carOn || !announce) {
            // Car off at the reminder time: the phone reminded the driver; the car does not repeat
            // it. A car-only reminder was not on the phone, so it is marked and announced at the
            // next start.
            return if (carOnlyPending && !carOn) TimePlan.Missed(occurrence, repeat) else TimePlan.Skip(occurrence, repeat)
        }
        return TimePlan.Fire(occurrence, repeat)
    }

    private suspend fun applyTimePlan(
        table: ReminderDao,
        row: ReminderEntity,
        plan: TimePlan,
        now: Long,
        zone: ZoneId,
        carOn: Boolean,
    ) {
        when (plan) {
            is TimePlan.Fire -> fireTimeRow(table, row, plan.occurrence, now, plan.repeat)
            is TimePlan.Skip -> skipTimeOccurrence(table, row, plan.occurrence, now, zone, plan.repeat)
            is TimePlan.Missed -> {
                // A missed car-only reminder is announced right away when the car is on now.
                val updated = markMissedTime(table, row, plan.occurrence, now, plan.repeat)
                if (carOn) submitInitiative(updated, now, late = true)
            }
        }
    }

    private suspend fun markMissedTime(
        table: ReminderDao,
        row: ReminderEntity,
        occurrence: Long,
        now: Long,
        repeat: ReminderRepeat,
    ): ReminderEntity {
        val updated = row.copy(
            state = if (repeat.isTimeRepeat) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
            lastFiredAt = occurrence,
            firedCount = row.firedCount + 1,
            pendingDelivery = true,
            updatedAt = now,
        )
        table.update(updated)
        return updated
    }

    @Suppress("NestedBlockDepth")
    private suspend fun skipTimeOccurrence(
        table: ReminderDao,
        row: ReminderEntity,
        occurrence: Long,
        now: Long,
        zone: ZoneId,
        repeat: ReminderRepeat,
    ) {
        if (row.snoozeUntilMs != null) {
            val state = if (repeat.isTimeRepeat) row.state else ReminderState.DONE.wire
            table.update(row.copy(snoozeUntilMs = null, state = state, updatedAt = now))
            return
        }
        if (!repeat.isTimeRepeat) {
            table.update(row.copy(state = ReminderState.DONE.wire, lastFiredAt = occurrence, updatedAt = now))
            return
        }
        val atMs = row.atMs ?: return
        val last = lastOccurrenceUpTo(atMs, row.rrule, occurrence, now, zone)
        table.update(row.copy(lastFiredAt = last, updatedAt = now))
    }

    /** Advances from [first] to the newest occurrence at or before [now], at most [MAX_SKIP_STEPS] times. */
    private fun lastOccurrenceUpTo(atMs: Long, rrule: String?, first: Long, now: Long, zone: ZoneId): Long {
        var last = first
        var steps = 0
        while (steps < MAX_SKIP_STEPS) {
            val next = RecurrenceEvaluator.nextOccurrence(atMs, rrule, last, zone) ?: return last
            if (next > now) return last
            last = next
            steps++
        }
        return last
    }

    private suspend fun fireTimeRow(
        table: ReminderDao,
        row: ReminderEntity,
        occurrence: Long,
        now: Long,
        repeat: ReminderRepeat,
    ) {
        val wasSnoozed = row.snoozeUntilMs != null
        val anchor = if (wasSnoozed) row.lastFiredAt ?: occurrence else occurrence
        val updated = row.copy(
            state = if (repeat.isTimeRepeat) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
            pendingDelivery = true,
            snoozeUntilMs = null,
            lastFiredAt = anchor,
            firedCount = row.firedCount + 1,
            updatedAt = now,
        )
        table.update(updated)
        submitInitiative(updated, now, late = false)
    }

    private suspend fun maybePurge(now: Long) {
        if (now - lastPurgeAtMs < PURGE_INTERVAL_MS) return
        lastPurgeAtMs = now
        repository.purgeFinishedBefore(now - DONE_RETENTION_MS)
    }

    private suspend fun maybeSync(now: Long) {
        if (!linkConnected) return
        val hasPending = repository.read { table -> table.pendingCalendar().isNotEmpty() }
        if (hasPending && now < pushBackoffUntilMs) return
        val interval = if (hasPending) PUSH_RETRY_INTERVAL_MS else SYNC_INTERVAL_MS
        if (now - lastSyncAtMs < interval) return
        syncWithPhone()
    }

    private suspend fun syncWithPhone() {
        syncMutex.withLock {
            lastSyncAtMs = clock()
            verifyCalendarRows()
            pushPendingCalendar()
        }
    }

    /**
     * Verifies indexed time reminders against the phone calendar: edits on the phone refresh the
     * row (text, start, repeat), a deleted event deletes the row. The phone calls run without the
     * table lock while the one-second evaluator keeps running, so a row that fires during
     * verification settles independently; when the phone then answers `not_found` the row is
     * deleted (a once row that just fired is already done, so dropping it is harmless).
     */
    @Suppress("NestedBlockDepth")
    private suspend fun verifyCalendarRows() {
        for (row in repository.withCalendarEvent()) {
            val eventId = row.calendarEventId ?: continue
            when (val result = gateway.event(eventId)) {
                is LinkResult.Ok -> applyEventRefresh(row, result.value)
                is LinkResult.Err -> when (result.failure.status) {
                    LinkStatus.NOT_FOUND -> repository.locked { table ->
                        table.byCalendarEventId(eventId)?.let { table.deleteById(it.id) }
                    }
                    LinkStatus.PHONE_UNAVAILABLE, LinkStatus.PERMISSION_MISSING -> return
                    else -> Unit
                }
            }
        }
    }

    private suspend fun applyEventRefresh(row: ReminderEntity, event: PhoneEvent, now: Long = clock()) {
        if (event.status == PhoneEventStatus.CANCELLED) {
            repository.locked { table ->
                table.byCalendarEventId(event.eventId)?.let { table.deleteById(it.id) }
            }
            return
        }
        val refreshed = refreshFromEvent(row, event, now)
        repository.locked { table ->
            table.byId(row.id)?.let { current ->
                table.update(
                    current.copy(
                        text = refreshed.text,
                        atMs = refreshed.atMs,
                        rrule = refreshed.rrule,
                        repeat = refreshed.repeat,
                        daysMask = refreshed.daysMask,
                        updatedAt = refreshed.updatedAt,
                    ),
                )
            }
        }
    }

    private fun refreshFromEvent(row: ReminderEntity, event: PhoneEvent, now: Long): ReminderEntity {
        val rrule = event.rrule?.trim()?.takeIf { it.isNotEmpty() }
        val parsed = rrule?.let { RecurrenceEvaluator.parse(it) }
        val repeat = repeatFromRule(parsed)
        val daysMask = daysMaskFromRule(parsed, repeat)
        val title = event.title.trim()
        return row.copy(
            text = title.ifEmpty { row.text },
            atMs = event.beginMs,
            rrule = rrule,
            repeat = repeat.wire,
            daysMask = daysMask,
            updatedAt = now,
        )
    }

    private fun repeatFromRule(rule: RecurrenceEvaluator.ParsedRule?): ReminderRepeat {
        if (rule == null) return ReminderRepeat.ONCE
        return when (rule.frequency) {
            RecurrenceEvaluator.Frequency.DAILY -> ReminderRepeat.DAILY
            RecurrenceEvaluator.Frequency.WEEKLY ->
                if (rule.byDay == WEEKDAYS) ReminderRepeat.WEEKDAYS else ReminderRepeat.WEEKLY
            RecurrenceEvaluator.Frequency.MONTHLY -> ReminderRepeat.MONTHLY
            RecurrenceEvaluator.Frequency.YEARLY -> ReminderRepeat.YEARLY
        }
    }

    private fun daysMaskFromRule(rule: RecurrenceEvaluator.ParsedRule?, repeat: ReminderRepeat): Int {
        if (rule == null || repeat != ReminderRepeat.WEEKLY) return 0
        return RecurrenceEvaluator.weekdayMask(rule.byDay)
    }

    /**
     * Pushes time reminders stored with `pending_calendar` (phone unreachable or car-only) to the
     * phone calendar with their idempotency key; each becomes a normal linked time reminder.
     * A non-transient failure (missing calendar, read-only, bad request) stops the loop and backs
     * off exponentially up to [PUSH_MAX_BACKOFF_MS] instead of retrying every 30 s.
     */
    private suspend fun pushPendingCalendar() {
        val rows = repository.read { table -> table.pendingCalendar() }
        if (rows.isEmpty()) return
        val calendarId = pushCalendarId() ?: return
        for (row in rows) {
            if (!pushRow(row, calendarId)) return
        }
    }

    /** Resolves the reminder calendar for a push, backing off when one is missing or unusable. */
    private suspend fun pushCalendarId(): String? = when (val choice = gateway.resolveCalendarId()) {
        is CalendarChoice.Selected -> choice.calendarId
        CalendarChoice.NoCalendar -> {
            schedulePushBackoff()
            null
        }
        is CalendarChoice.Unavailable -> {
            if (choice.status != LinkStatus.PHONE_UNAVAILABLE) schedulePushBackoff()
            null
        }
    }

    /** Pushes one pending row; returns false when the loop must stop (transient or backed-off failure). */
    private suspend fun pushRow(row: ReminderEntity, calendarId: String): Boolean {
        val atMs = row.atMs ?: return true
        val opKey = ensureOpKey(row)
        val draft = gateway.draft(row.text, atMs, row.rrule, calendarId)
        return when (val result = gateway.create(opKey, draft)) {
            is LinkResult.Ok -> {
                pushFailureCount = 0
                pushBackoffUntilMs = 0L
                markPushed(row.id, result.value.eventId)
                true
            }
            is LinkResult.Err -> when (result.failure.status) {
                LinkStatus.PHONE_UNAVAILABLE, LinkStatus.PERMISSION_MISSING -> false
                else -> {
                    schedulePushBackoff()
                    false
                }
            }
        }
    }

    private suspend fun ensureOpKey(row: ReminderEntity): String {
        row.pendingOpKey?.let { return it }
        val key = LinkOpKeys.newOpKey()
        repository.locked { table ->
            table.byId(row.id)?.let { table.update(it.copy(pendingOpKey = key)) }
        }
        return key
    }

    private suspend fun markPushed(rowId: Long, eventId: String) {
        repository.locked { table ->
            table.byId(rowId)?.let { current ->
                table.update(current.copy(calendarEventId = eventId, pendingCalendar = false, updatedAt = clock()))
            }
        }
    }

    /** Doubles the push retry delay after a failure, capped at [PUSH_MAX_BACKOFF_MS]. */
    private fun schedulePushBackoff() {
        pushFailureCount = (pushFailureCount + 1).coerceAtMost(MAX_PUSH_BACKOFF_STEPS)
        // 60 s, 120 s, 240 s, 480 s, then 30 s x 2^5 = 960 s capped to PUSH_MAX_BACKOFF_MS (15 min).
        val shift = pushFailureCount.coerceAtLeast(0)
        val delay = minOf(PUSH_MAX_BACKOFF_MS, PUSH_RETRY_INTERVAL_MS shl shift)
        pushBackoffUntilMs = clock() + delay
    }

    private class InFlight(
        val rowId: Long,
        val ref: EntityRef,
        val text: String,
        val trigger: String,
        var late: Boolean,
    )

    private companion object {
        const val TICK_INTERVAL_MS = 1_000L
        const val FIRE_GRACE_MS = 60_000L
        const val PURGE_INTERVAL_MS = 3_600_000L
        const val DONE_RETENTION_MS = 7L * 86_400_000L
        const val SYNC_INTERVAL_MS = 15L * 60_000L
        const val PUSH_RETRY_INTERVAL_MS = 30_000L
        const val PUSH_MAX_BACKOFF_MS = 15 * 60_000L
        const val MAX_PUSH_BACKOFF_STEPS = 5
        const val MAX_SKIP_STEPS = 600
        const val CARD_PREFIX = "rem-"
        const val INITIATIVE_PREFIX = "reminder-"
        const val ATTR_REF = "ref"
        val WEEKDAYS: Set<DayOfWeek> = setOf(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY,
        )
    }
}
