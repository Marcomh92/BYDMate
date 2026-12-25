package com.bydmate.app.data.reminders

import android.util.Log
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.agent.nav.DESTINATION_ROUTE_LABEL
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativePriority
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.signals.PowerState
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
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import java.time.ZoneId
import java.util.AbstractMap.SimpleImmutableEntry
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
 * outside it. The phone calendar verification runs on its own loop, never inside the one-second
 * evaluation (REM-11), and is skipped entirely while calendar content is switched off (D-1):
 * car-table reminders keep firing, but no phone event is fetched or persisted.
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
    private val elapsed: () -> Long = clock,
    private val ignition: IgnitionSource? = null,
    private val pairingStore: LinkPairingStore? = null,
    private val phoneContent: PhoneContentAccess? = null,
) {

    private val phrases = PhraseCatalog()
    private val inFlightLock = Any()
    private val inFlight = LinkedHashMap<String, InFlight>()
    private val firstObservation = HashSet<Long>()
    private val approachHistory = ApproachDetector.History()
    private val parkDetector = ParkDetector(ParkDetector.BELT_UNBUCKLED_RULE_DEFAULT)
    private val syncMutex = Mutex()
    private val started = AtomicBoolean(false)
    @Volatile
    private var linkConnected = false
    private var lastSyncAtElapsedMs = 0L
    private var lastPurgeAtElapsedMs = 0L
    private var pushFailureCount = 0
    private var pushBackoffUntilElapsedMs = 0L
    @Volatile
    private var leaveAtStartPending = false
    private var linkedPhoneId: ByteArray? = null

    /** When the current stop in gear P began (the clock of `created_at`); null while not in P. */
    @Volatile
    private var parkStopStartedAtMs: Long? = null

    /** Park rows already fired in the current stop, so "Later" means the next one. */
    private val parkFiredThisStop: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    init {
        service.bindQueue(ReminderCanceller { key, reason -> initiativeEngine.cancelByKey(key, reason) })
    }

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
                if (connected && !wasConnected) syncWithPhone(reset = true)
            }
        }
        scope.launch {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                onSecond()
            }
        }
        scope.launch {
            while (isActive) {
                delay(SYNC_POLL_INTERVAL_MS)
                maybeSync()
            }
        }
        pairingStore?.let { store ->
            linkedPhoneId = store.lastPhoneId()
            store.addPairingChangedListener { onPairingChanged(store, scope) }
        }
    }

    /**
     * Detaches the phone events only when a different phone than the previous one is paired:
     * unpairing and pairing the same phone again keep the links.
     */
    private fun onPairingChanged(store: LinkPairingStore, scope: CoroutineScope) {
        val current = store.lastPhoneId() ?: return
        val previous = linkedPhoneId
        linkedPhoneId = current
        if (previous == null || previous.contentEquals(current)) return
        scope.launch { detachFromPhoneEvents() }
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
            applyLeaveAtStartIfPending(table, now, location)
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
        // REM-05: only an accurate, recent fix may arm, disarm or fire a place trigger.
        if (location != null && ReminderFixes.isGoodFix(location, now)) {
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
        // REM-06: route-based firing only once armed (the car has left the place since the
        // reminder was made) and only when the current guidance target is that place.
        if (armed && routeAwareFire(tick, placeLat, placeLon, radius)) {
            fireRow(table, row.copy(armed = true), now)
        }
    }

    private fun routeAwareFire(tick: CarSignalsTick, placeLat: Double, placeLon: Double, radius: Int): Boolean {
        val nav = tick.nav
        if (!nav.guidanceActive) return false
        val route = navStore.current() ?: return false
        val target = route.currentTarget
        val endLat: Double
        val endLon: Double
        if (target != null) {
            endLat = target.lat ?: return false
            endLon = target.lon ?: return false
        } else {
            endLat = route.destinationLat ?: return false
            endLon = route.destinationLon ?: return false
        }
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
        if (location == null || !ReminderFixes.isGoodFix(location, now)) return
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
        val carOn = isCarOn(sig)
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
     * `every_time` row is still within its one-hour cooldown. [late] submits the delivery as
     * "Earlier reminder" (D-15: park fired at car off).
     */
    private suspend fun fireRow(table: ReminderDao, row: ReminderEntity, now: Long, late: Boolean = false): Boolean {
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
        submitInitiative(updated, now, late)
        return true
    }

    private fun submitInitiative(row: ReminderEntity, now: Long, late: Boolean) {
        val kind = row.kindEnum() ?: return
        val zone = gateway.phoneZone()
        val trigger = ReminderTextFormat.trigger(row, zone, now)
        val entity = currentView(row)
        val ref = entity.ref

        val card = reminderCard("${CARD_PREFIX}${row.id}-${row.firedCount}", entity, row.id)
        val initiativeId = ReminderInitiativeKeys.forRow(row.id, row.firedCount)
        val language = settings.voiceLanguage()
        val latePhrase = phrases.earlierReminder(language, row.text)
        // D-9: time reminders carry the phone-calendar title (phone content) and place reminders
        // may carry a third-party place name; both stay out of persisted stores and the phrase cache.
        val origin = reminderOrigin(row, kind)
        val initiative = Initiative(
            id = initiativeId,
            kind = InitiativeKind.REMINDER,
            text = if (late) latePhrase else phrases.reminder(language, row.text),
            triggerAttributes = DeliveryRefAttributes { currentView(row).ref.value },
            card = card,
            createdAtMs = now,
            capNavigationHold = kind == ReminderKind.ARRIVE || kind == ReminderKind.PARK,
            lateText = latePhrase,
            untrustedBlocks = reminderUntrustedBlocks(row, kind),
            origin = origin,
            belongsToParking = kind == ReminderKind.PARK && !late,
        )
        if (!initiativeEngine.submit(initiative)) return
        // Register the in-flight bookkeeping first so a failing markLate cannot strand the row.
        synchronized(inFlightLock) {
            inFlight[initiativeId] = InFlight(row.id, row.text, trigger, late, origin)
        }
        if (late) markLateOrLog(initiativeId)
    }

    /** The entity of [row] in the conversation that is live now; refs do not outlive a conversation. */
    private fun currentView(row: ReminderEntity): Entity.Reminder {
        // A reminder fire is a SYSTEM path: it must not reset the conversation idle timer.
        val conversation = conversationStore.acquire(markActivity = false)
        return service.view(conversation.entityStore, row, 0L)
    }

    /**
     * The D-9 content origin of a fired reminder: a time reminder carries its phone-calendar
     * item's title ([ContentOrigin.PHONE]); an arrive or leave reminder at a place someone else
     * named is [ContentOrigin.THIRD_PARTY]; everything else is [ContentOrigin.CAR].
     */
    private fun reminderOrigin(row: ReminderEntity, kind: ReminderKind): ContentOrigin = when {
        kind == ReminderKind.TIME -> ContentOrigin.PHONE
        thirdPartyPlaceName(row, kind) != null -> ContentOrigin.THIRD_PARTY
        else -> ContentOrigin.CAR
    }

    /** The third-party place-name block of an arrive or leave reminder (D-9); empty without one. */
    private fun reminderUntrustedBlocks(row: ReminderEntity, kind: ReminderKind): List<String> {
        val label = sanitizeBlockText(thirdPartyPlaceName(row, kind).orEmpty()) ?: return emptyList()
        return listOf("place: \"$label\"")
    }

    /** The label of a place reminder unless it is the driver's (saved place, Home, Work) or neutral. */
    private fun thirdPartyPlaceName(row: ReminderEntity, kind: ReminderKind): String? {
        if (!kind.isPlace || row.placeId != null) return null
        val label = row.label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return label.takeIf { it.lowercase(Locale.ROOT) !in OWN_PLACE_LABELS }
    }

    /** Sanitizes third-party text for an `<untrusted>` block: phone numbers masked, no quotes or tags. */
    private fun sanitizeBlockText(raw: String): String? {
        val cleaned = ContextSanitizer.name(raw)
            .replace('"', '\'')
            .replace('<', '(')
            .replace('>', ')')
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    /** Marks pending item [id] late; a failing engine call is logged so delivery bookkeeping continues. */
    private fun markLateOrLog(id: String) {
        runCatching { initiativeEngine.markLate(id) }
            .onFailure { error -> Log.w(TAG, "mark late failed: ${error.javaClass.simpleName}") }
    }

    /**
     * Builds the fired reminder card and stamps every reminder action with the stored [rowId]
     * (REM-04), so a tap still resolves the right row after the conversation expired.
     */
    private fun reminderCard(cardId: String, entity: Entity.Reminder, rowId: Long): EntityCard {
        val base = cardFactory.reminderCard(cardId, entity, fired = true)
        return base.copy(
            buttons = base.buttons.map { button ->
                val action = button.action
                if (action is CardAction.Reminder) {
                    button.copy(action = action.copy(rowId = rowId))
                } else {
                    button
                }
            },
        )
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
        clearParkStop()
        val now = event.atMs
        val sig = signals.current()
        val location = feed.latestLocation() ?: sig.location
        val zone = gateway.phoneZone()
        // Missed car-only time reminders are marked and submitted first; pending rows marked while
        // the process was not running are then delivered late below.
        evaluateTime(gateway.nowMs(), carOn = true)
        repository.locked { table ->
            fireCarStartRows(table, now, zone)
            if (location != null && ReminderFixes.isGoodFix(location, now)) {
                leaveAtStartPending = false
                fireLeaveAtStartRows(table, now, location, zone)
            } else {
                // REM-15: apply the leave-at-start rule to the first good fix of the drive.
                leaveAtStartPending = table.activeCarAndPlace().any { it.kindEnum() == ReminderKind.LEAVE }
            }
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
        if (location == null || !ReminderFixes.isGoodFix(location, now)) return
        for (row in table.activeCarAndPlace()) {
            if (isLeaveAtStart(row, location, now, zone)) fireLeaveRow(table, row, now)
        }
    }

    /** Applies the leave-at-start rule on the first good fix of a drive (REM-15). */
    private suspend fun applyLeaveAtStartIfPending(table: ReminderDao, now: Long, location: CarLocation?) {
        if (!leaveAtStartPending) return
        if (location == null || !ReminderFixes.isGoodFix(location, now)) return
        leaveAtStartPending = false
        fireLeaveAtStartRows(table, now, location, gateway.phoneZone())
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
     * Turns off the car (D-15): the ignition-off park cause fires the park rows late if they
     * were not already fired, and reminders still in flight are marked late so the next start
     * introduces them as earlier reminders.
     */
    private suspend fun onOff(event: CarSignalEvent.Off) {
        leaveAtStartPending = false
        val sig = signals.current()
        val cause = parkDetector.onIgnitionOff(sig.driveMillis)
        val pending = initiativeEngine.pendingSnapshot()
            .filter { it.kind == InitiativeKind.REMINDER && it.priority == InitiativePriority.P1 }
        val pendingIds = pending.mapTo(HashSet()) { it.id }
        // Update the in-flight bookkeeping before marking late so a failing engine call cannot
        // skip it; each markLate failure is logged so the remaining pending items still mark.
        synchronized(inFlightLock) {
            inFlight.filterKeys { it in pendingIds }.values.forEach { it.late = true }
        }
        pending.forEach { markLateOrLog(it.id) }
        if (cause == null) return
        fireParkRows(event.atMs, late = true)
    }

    /**
     * Fires active park rows for a park cause, honouring the weekday mask and cooldown. A row
     * made during this stop, or already fired in it, waits for the next one.
     */
    private suspend fun fireParkRows(now: Long, late: Boolean) {
        val zone = gateway.phoneZone()
        repository.locked { table ->
            val stopStartedAt = parkStopStartedAtMs ?: Long.MAX_VALUE
            val due = table.activeCarAndPlace()
                .filter { it.kindEnum() == ReminderKind.PARK }
                .filter { it.id !in parkFiredThisStop && it.createdAt <= stopStartedAt }
                .filter { TriggerSchedule.weekdayAllowed(it.daysMask, now, zone) }
            for (row in due) {
                if (fireRow(table, row, now, late)) parkFiredThisStop += row.id
            }
        }
    }

    /** Follows the gear so [fireParkRows] knows which stop it is in; an unknown gear changes nothing. */
    private fun trackParkStop(gear: Int?) {
        if (gear == null) return
        if (gear != GEAR_PARK) {
            clearParkStop()
        } else if (parkStopStartedAtMs == null) {
            parkStopStartedAtMs = gateway.nowMs()
        }
    }

    private fun clearParkStop() {
        parkStopStartedAtMs = null
        parkFiredThisStop.clear()
    }

    private suspend fun onSecond() {
        val now = clock()
        settleDeliveries(now)
        cancelStaleQueued()
        val sig = signals.current()
        trackParkStop(sig.gear)
        val carOn = isCarOn(sig)
        val parkCause = parkDetector.onTick(
            gear = sig.gear,
            driveMillis = sig.driveMillis,
            powered = carOn,
            driveReady = carOn && sig.driveReady,
            seatbeltUnbuckled = sig.driverSeatbeltBelted?.not(),
            atWallMs = now,
        )
        if (parkCause != null) fireParkRows(now, late = false)
        evaluateTime(gateway.nowMs(), carOn)
        maybePurge()
    }

    /** D-10: report power from the three-state source, falling back to the motion signals. */
    private fun isCarOn(sig: CarSignals): Boolean = when (ignition?.powerState?.value) {
        PowerState.ON -> true
        PowerState.OFF -> false
        PowerState.UNKNOWN, null -> sig.powered || sig.driveReady
    }

    /**
     * Clears `pendingDelivery` and records the event for reminders that left the initiative
     * queue. Rows cancelled, done or postponed before delivery are skipped, and the in-flight
     * snapshot is taken under the lock (REM-07).
     */
    private suspend fun settleDeliveries(now: Long) {
        val delivered = synchronized(inFlightLock) {
            val pendingIds = initiativeEngine.pendingSnapshot().mapTo(HashSet()) { it.id }
            val finished = inFlight.filterKeys { it !in pendingIds }
            finished.keys.forEach { inFlight.remove(it) }
            finished.values.toList()
        }
        if (delivered.isEmpty()) return
        val recorder = engine.get()
        for (entry in delivered) {
            var delivering: ReminderEntity? = null
            repository.locked { table ->
                table.byId(entry.rowId)?.let { row ->
                    if (row.pendingDelivery) {
                        delivering = row
                        table.update(row.copy(pendingDelivery = false, updatedAt = now))
                    }
                }
            }
            val ref = currentView(delivering ?: continue).ref
            if (entry.late) {
                val origin = if (entry.origin.isPhoneContent) ContentOrigin.PHONE else ContentOrigin.CAR
                recorder.recordSurfaceEvent(
                    ConversationEvent.of(ConversationEvents.reminderDeliveredLate(ref), now, origin),
                )
            } else {
                recorder.recordSurfaceEvent(
                    ConversationEvent.of(
                        ConversationEvents.reminderFired(ref, entry.text, entry.trigger),
                        now,
                        entry.origin,
                    ),
                )
            }
        }
    }

    /**
     * Cancels queued reminder deliveries whose row was cancelled, deleted or completed directly
     * in the table (REM-07); service paths cancel immediately by key.
     */
    private suspend fun cancelStaleQueued() {
        val pending = initiativeEngine.pendingSnapshot().filter { it.kind == InitiativeKind.REMINDER }
        if (pending.isEmpty()) return
        for (item in pending) {
            val entry = synchronized(inFlightLock) { inFlight[item.id] } ?: continue
            val stillPending = repository.read { table -> table.byId(entry.rowId)?.pendingDelivery == true }
            if (!stillPending) initiativeEngine.cancel(item.id, ReminderInitiativeKeys.DROP_CANCELLED)
        }
    }

    private sealed interface TimePlan {
        val occurrence: Long

        /** The row recurs, so it stays active after this occurrence. */
        val series: Boolean

        data class Fire(override val occurrence: Long, override val series: Boolean) : TimePlan
        data class Missed(override val occurrence: Long, override val series: Boolean) : TimePlan
        data class Skip(override val occurrence: Long, override val series: Boolean) : TimePlan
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
        val series = row.isSeries()
        val snooze = row.snoozeUntilMs
        val occurrence = snooze ?: nextDue(atMs, row.rrule, row.lastFiredAt ?: (atMs - 1L), zone) ?: return null
        if (now < occurrence) return null
        // Without a phone event the phone reminds nobody, so the car has to.
        val carOnly = row.calendarEventId == null
        // A car-only reminder or one the driver postponed ("Later") is kept pending while the car
        // is unavailable and announced at the next start (REM-08).
        val snoozed = snooze != null
        val keepPending = carOnly || snoozed
        val announce = carOnly || settings.remindersAnnounceInCar()
        val dueNow = now - occurrence <= FIRE_GRACE_MS
        if (!dueNow) {
            return if (keepPending) TimePlan.Missed(occurrence, series) else TimePlan.Skip(occurrence, series)
        }
        if (!carOn || !announce) {
            // Car off at the reminder time: the phone reminded the driver; the car does not repeat
            // it. A car-only or postponed reminder was not announced by the phone, so it stays
            // pending and is announced at the next start.
            return if (keepPending && !carOn) {
                TimePlan.Missed(occurrence, series)
            } else {
                TimePlan.Skip(occurrence, series)
            }
        }
        return TimePlan.Fire(occurrence, series)
    }

    /**
     * The next occurrence after [afterMs]. A phone rule the car cannot evaluate yields only
     * [atMs], the occurrence the phone reported last (REM-12).
     */
    private fun nextDue(atMs: Long, rrule: String?, afterMs: Long, zone: ZoneId): Long? {
        if (!rrule.isNullOrBlank() && RecurrenceEvaluator.parse(rrule) == null) {
            return atMs.takeIf { it > afterMs }
        }
        return RecurrenceEvaluator.nextFor(atMs, rrule, afterMs, zone)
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
            is TimePlan.Fire -> fireTimeRow(table, row, plan.occurrence, now, plan.series)
            is TimePlan.Skip -> skipTimeOccurrence(table, row, plan.occurrence, now, zone, plan.series)
            is TimePlan.Missed -> {
                // A missed car-only or postponed reminder is announced right away when the car is on now.
                val updated = markMissedTime(table, row, plan.occurrence, now, zone, plan.series)
                if (carOn) submitInitiative(updated, now, late = true)
            }
        }
    }

    /**
     * Marks a missed occurrence and keeps the row pending. A repeating series advances
     * `lastFiredAt` past every occurrence that was missed, so days away from the car produce a
     * single announcement (REM-09); a snoozed row keeps its anchor (REM-08).
     */
    private suspend fun markMissedTime(
        table: ReminderDao,
        row: ReminderEntity,
        occurrence: Long,
        now: Long,
        zone: ZoneId,
        series: Boolean,
    ): ReminderEntity {
        val wasSnoozed = row.snoozeUntilMs != null
        val atMs = row.atMs ?: occurrence
        val last = when {
            wasSnoozed -> row.lastFiredAt ?: atMs
            series -> lastOccurrenceUpTo(atMs, row.rrule, occurrence, now, zone)
            else -> occurrence
        }
        val updated = row.copy(
            state = if (series) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
            lastFiredAt = last,
            firedCount = row.firedCount + 1,
            pendingDelivery = true,
            snoozeUntilMs = null,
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
        series: Boolean,
    ) {
        if (row.snoozeUntilMs != null) {
            val state = if (series) row.state else ReminderState.DONE.wire
            table.update(row.copy(snoozeUntilMs = null, state = state, updatedAt = now))
            return
        }
        if (!series) {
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
        series: Boolean,
    ) {
        val wasSnoozed = row.snoozeUntilMs != null
        val anchor = if (wasSnoozed) row.lastFiredAt ?: occurrence else occurrence
        val updated = row.copy(
            state = if (series) ReminderState.ACTIVE.wire else ReminderState.DONE.wire,
            pendingDelivery = true,
            snoozeUntilMs = null,
            lastFiredAt = anchor,
            firedCount = row.firedCount + 1,
            updatedAt = now,
        )
        table.update(updated)
        submitInitiative(updated, now, late = false)
    }

    private suspend fun maybePurge() {
        val nowElapsed = elapsed()
        if (nowElapsed - lastPurgeAtElapsedMs < PURGE_INTERVAL_MS) return
        lastPurgeAtElapsedMs = nowElapsed
        repository.purgeFinishedBefore(clock() - DONE_RETENTION_MS)
    }

    /**
     * Runs the phone calendar verification and pending push outside the one-second evaluation
     * (REM-11). Intervals are measured on elapsed real time; the pending push backs off
     * exponentially on non-transient failures.
     */
    private suspend fun maybeSync() {
        if (!linkConnected || !allowsCalendar()) return
        if (elapsed() - lastSyncAtElapsedMs < PUSH_RETRY_INTERVAL_MS) return
        syncMutex.withLock {
            if (!linkConnected || !allowsCalendar()) return@withLock
            val nowElapsed = elapsed()
            val hasPending = repository.read { table -> table.pendingCalendar().isNotEmpty() }
            if (hasPending && nowElapsed < pushBackoffUntilElapsedMs) return@withLock
            val interval = if (hasPending) PUSH_RETRY_INTERVAL_MS else SYNC_INTERVAL_MS
            if (nowElapsed - lastSyncAtElapsedMs < interval) return@withLock
            lastSyncAtElapsedMs = nowElapsed
            verifyCalendarRows()
            if (!allowsCalendar()) return@withLock
            pushPendingCalendar()
        }
    }

    private suspend fun syncWithPhone(reset: Boolean = false) {
        syncMutex.withLock {
            if (reset) {
                lastSyncAtElapsedMs = 0L
                pushFailureCount = 0
                pushBackoffUntilElapsedMs = 0L
            }
            if (!allowsCalendar()) return@withLock
            lastSyncAtElapsedMs = elapsed()
            verifyCalendarRows()
            if (!allowsCalendar()) return@withLock
            pushPendingCalendar()
        }
    }

    /** True while calendar content is switched on (D-1); assumed on for direct test callers. */
    private fun allowsCalendar(): Boolean = phoneContent?.allows(PhoneContentKind.CALENDAR) ?: true

    /**
     * Detaches active time reminders from the previous phone's events, whose ids mean nothing on
     * the new one: each row continues as a car-only reminder with its text and repeat rule, and
     * is written to the new phone only when the driver edits it.
     */
    private suspend fun detachFromPhoneEvents() {
        val now = clock()
        repository.locked { table ->
            for (row in table.withCalendarEvent()) {
                if (row.stateEnum() != ReminderState.ACTIVE) continue
                table.update(
                    row.copy(
                        calendarEventId = null,
                        pendingCalendar = false,
                        pendingOpKey = null,
                        updatedAt = now,
                    ),
                )
            }
        }
    }

    /**
     * Verifies active indexed time reminders against the phone calendar: edits on the phone
     * refresh the row (text, start, repeat), a deleted event deletes the row (REM-10). Finished
     * rows are never refreshed so their `updatedAt` stays the done time and the 7-day clean-up
     * can purge them. The phone calls run without the table lock while the one-second evaluator
     * keeps running, so a row that fires during verification settles independently; when the
     * phone then answers `not_found` the once row that just fired is already done, so dropping
     * it is harmless.
     */
    private suspend fun verifyCalendarRows() {
        if (!allowsCalendar()) return
        for (row in repository.withCalendarEvent()) {
            if (!allowsCalendar()) return
            if (!verifyCalendarRow(row)) return
        }
    }

    /** Verifies one indexed row; false when the link became unreachable and the pass must stop. */
    @Suppress("NestedBlockDepth")
    private suspend fun verifyCalendarRow(row: ReminderEntity): Boolean {
        if (row.stateEnum() != ReminderState.ACTIVE) return true
        val eventId = row.calendarEventId ?: return true
        return when (val result = gateway.event(eventId)) {
            is LinkResult.Ok -> {
                applyEventRefresh(row, result.value)
                true
            }
            is LinkResult.Err -> when (result.failure.status) {
                LinkStatus.NOT_FOUND -> {
                    deleteActiveRowByEventId(eventId)
                    true
                }
                LinkStatus.PHONE_UNAVAILABLE, LinkStatus.PERMISSION_MISSING -> false
                else -> true
            }
        }
    }

    private suspend fun deleteActiveRowByEventId(eventId: String) {
        repository.locked { table ->
            table.byCalendarEventId(eventId)
                ?.takeIf { it.stateEnum() == ReminderState.ACTIVE }
                ?.let { table.deleteById(it.id) }
        }
    }

    private suspend fun applyEventRefresh(row: ReminderEntity, event: PhoneEvent, now: Long = clock()) {
        if (event.status == PhoneEventStatus.CANCELLED) {
            repository.locked { table ->
                table.byId(row.id)
                    ?.takeIf { it.stateEnum() == ReminderState.ACTIVE }
                    ?.let { table.deleteById(it.id) }
            }
            return
        }
        val zone = gateway.phoneZone()
        repository.locked { table ->
            table.byId(row.id)?.let { current ->
                if (current.stateEnum() != ReminderState.ACTIVE) return@locked
                table.update(refreshReminderFromEvent(current, event, zone, now))
            }
        }
    }

    /**
     * Pushes time reminders stored with `pending_calendar` (phone unreachable or car-only) to the
     * phone calendar with their idempotency key; each becomes a normal linked time reminder.
     * A non-transient failure (missing calendar, read-only, bad request) stops the loop and backs
     * off exponentially up to [PUSH_MAX_BACKOFF_MS] instead of retrying every 30 s.
     */
    private suspend fun pushPendingCalendar() {
        if (!allowsCalendar()) return
        val rows = repository.read { table -> table.pendingCalendar() }
        if (rows.isEmpty()) return
        val calendarId = pushCalendarId() ?: return
        for (row in rows) {
            if (!allowsCalendar()) return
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
                pushBackoffUntilElapsedMs = 0L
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
        pushBackoffUntilElapsedMs = elapsed() + delay
    }

    /**
     * The `ref` trigger attribute, resolved when the trigger is built: a held reminder can outlive
     * the conversation it was submitted in.
     */
    private class DeliveryRefAttributes(private val ref: () -> String) : AbstractMap<String, String>() {
        override val entries: Set<Map.Entry<String, String>>
            get() = setOf(SimpleImmutableEntry(ATTR_REF, ref()))
    }

    private class InFlight(
        val rowId: Long,
        val text: String,
        val trigger: String,
        var late: Boolean,
        val origin: ContentOrigin,
    )

    private companion object {
        const val TAG = "ReminderEngine"
        const val TICK_INTERVAL_MS = 1_000L
        const val SYNC_POLL_INTERVAL_MS = 1_000L
        const val FIRE_GRACE_MS = 60_000L
        const val PURGE_INTERVAL_MS = 3_600_000L
        const val DONE_RETENTION_MS = 7L * 86_400_000L
        const val SYNC_INTERVAL_MS = 15L * 60_000L
        const val PUSH_RETRY_INTERVAL_MS = 30_000L
        const val PUSH_MAX_BACKOFF_MS = 15 * 60_000L
        const val MAX_PUSH_BACKOFF_STEPS = 5
        const val MAX_SKIP_STEPS = 600
        const val CARD_PREFIX = "rem-"
        const val ATTR_REF = "ref"
        const val GEAR_PARK = 1
        val OWN_PLACE_LABELS: Set<String> =
            setOf("home", "work", APPOINTMENT_ROUTE_LABEL, DESTINATION_ROUTE_LABEL)
                .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    }
}
