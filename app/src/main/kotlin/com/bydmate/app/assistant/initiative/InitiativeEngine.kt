package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignalsPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The initiative engine (Section 4.8): one queue for P1 reminders/message reading and P2
 * proactive items, with priorities, hold rules, rate limits, "be quiet", delivery and expiry.
 *
 * **Priorities (4.8.2):** P1 before P2; oldest P1 first, earliest-expiring P2 first (P2 without
 * expiry after the expiring ones, then oldest). [tick] picks the first ready item, so a held or
 * paused item never blocks another item behind it (HAR-08).
 *
 * **Clocks (D-4):** holds, gap, expiry and retry cooldown are durations on [elapsedClock]; an
 * [Initiative.expiresAtMs] is turned into an elapsed deadline at submit, so a later correction of
 * the phone offset neither shortens nor stretches it. [clock] (phone-aligned) only stamps items
 * and diagnostics.
 *
 * **Hold rules (4.8.3)**, re-checked every [tickIntervalMs] (`500 ms`):
 * `voice_session` (voice busy, then 2 s after it ends), `call` (busy, then 3 s),
 * `navigation_guidance` (prompt playback only, including its 1 s tail, capped at a universal
 * 20 s from when navigation started holding the item — no per-item exceptions, D-2),
 * `maneuver` (within 200 m, P2 only),
 * `reverse`, `list_or_confirmation` (visible list/confirmation card, capped at 30 s),
 * `rate_limited` (P2 inside the proactive gap: the item waits until the gap ends or it expires at
 * its own time, D-3), `deferred` (caller-set [Initiative.deferUntilElapsedMs]) and `car_off` (the
 * car is off or powering off). While the car is off nothing is delivered: a held P1 reminder
 * stays pending and is delivered as late at the next start. A held P1 reminder's card is shown
 * silently through [InitiativeDeliverer.showHeldCard] unless a list or confirmation card is
 * visible or the car is off (HAR-03).
 *
 * **P1 is never dropped by a rule (AV-21)**; only a deadline its producer set
 * ([Initiative.expiresAtMs]) ends it.
 *
 * An [Initiative.isTimeCritical] item skips the gap. An item dropped unspoken as `expired`,
 * `stale` or `car_off`, or skipped at delivery, is reported through [Initiative.onDropped].
 *
 * **P2 drops:** only expired by kind ([defaultExpiryMs]), `setting_off` ([featureEnabled]),
 * `be_quiet`, `open_question` (one open question at a time), `duplicate` (same kind and
 * non-blank [Initiative.dedupeKey] already delivered this drive; running-late repeats only when
 * [Initiative.lateByMs] grew by at least
 * [AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS]), the per-drive maximum
 * (`max_per_drive`: distinct [Initiative.alertKey] alerts, so "Leave in 10 minutes" and "Time to
 * leave" for one event count once and never block each other, D-3), `arrived` for a pending
 * closing-time item, and `failed` after [MAX_DELIVERY_ATTEMPTS] consecutive delivery failures.
 * A failing P1 pauses (`delivery_failed`) until the next [CarSignalEvent.Start]. Submitting an
 * item with the dedupe key or [Initiative.alertKey] of a pending one replaces that item
 * (`replaced`). Drive state resets on [CarSignalEvent.Start]; [CarSignalEvent.Off] marks pending
 * P1 reminders late and drops optional P2 items (HAR-14); [CarSignalEvent.Arrival] drops
 * closing-time and destination-weather items.
 *
 * [Initiative.isStillValid] and the deliverer are only ever called with the engine lock released,
 * so an owner may submit or cancel while holding its own lock.
 *
 * **Be quiet (4.8.4):** [setBeQuiet] mutes P2 for the rest of the drive; P1 still shows its
 * card and is spoken only when [speakRemindersWhenQuiet] is on (otherwise its card shows
 * silently through [InitiativeDeliverer.deliver] with `speak = false`).
 *
 * **Cancellation and re-checks (HAR-04):** [cancelRunningSystemTurn] cancels an in-flight
 * delivery and leaves its item pending; a hold re-checked right before speaking returns the
 * item to the queue. [revalidate] settles items whose [Initiative.isStillValid] is false.
 *
 * **Diagnostics (HAR-13):** decisions (submitted, held with reason, delivered, dropped with
 * reason) go to the bounded, content-free [diagnostics] log and the trace journal instead of
 * the unbounded [trace] timeline. [trace] is kept for the deliverer's own Stage/card trace.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one queue engine: ports/budgets constructor, queue API and its single state machine
class InitiativeEngine(
    private val deliverer: InitiativeDeliverer,
    /** Trace handed to the deliverer for Stage/card events; initiative decisions use [diagnostics]. */
    val trace: TurnTrace = TurnTrace(ActionOrigin.SYSTEM),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxPerDrive: () -> Int = { 3 },
    private val gapMs: () -> Long = { 10 * 60_000L },
    private val speakRemindersWhenQuiet: () -> Boolean = { true },
    private val featureEnabled: (InitiativeKind) -> Boolean = { true },
    private val holdInputs: () -> InitiativeHoldInputs = { InitiativeHoldInputs() },
    private val signals: CarSignalsPort? = null,
    private val tickIntervalMs: Long = AssistantBudgets.INITIATIVE_TICK_MS,
    /** Bounded content-free decision log in the diagnostics (HAR-13). */
    val diagnostics: InitiativeDiagnostics = InitiativeDiagnostics(),
    /** Monotonic time for every duration; production passes `SystemClock.elapsedRealtime`. */
    private val elapsedClock: () -> Long = clock,
) {
    private val lock = Any()
    private val pending = mutableListOf<Initiative>()
    private var delivering = false
    private var deliveringId: String? = null
    private var activeDeliveryJob: Job? = null
    private var activeCancelReason: String? = null
    /** A cancel that arrived after selection but before the delivery job was published. */
    private var pendingSystemCancelReason: String? = null
    /** True once the in-flight delivery job completed; a cancel arriving after that is refused. */
    private var deliveryJobFinished = false
    private val cancelledDuringDelivery = mutableSetOf<String>()
    /** [Initiative.onDropped] callbacks collected under [lock], run by [runReleases]. */
    private val releasesDue = mutableListOf<() -> Unit>()

    private val p2AlertsThisDrive = mutableSetOf<String>()
    private var lastP2DeliveredAtElapsedMs: Long? = null
    private var lastP2DeliveredAlertKey: String? = null
    private var beQuiet = false
    private var openQuestion = false
    private var questionInitiativeId: String? = null
    // Set while an asksQuestion item is being delivered: the Stage can drop its QUESTION window
    // synchronously inside deliver(), and the listener must record `no_listen` for that item
    // before the success branch decides whether the open-question lock may be set.
    private var questionDeliveryId: String? = null
    private val deliveredByKey = mutableMapOf<Pair<InitiativeKind, String>, Initiative>()
    private val lateIds = mutableSetOf<String>()
    private val heldCardShown = mutableSetOf<String>()
    private val retryAfterMs = mutableMapOf<String, Long>()
    private val failureCounts = mutableMapOf<String, Int>()
    private val failurePaused = mutableSetOf<String>()
    private val activeHolds = mutableMapOf<String, String>()
    /** Expiry of each pending item on [elapsedClock]; absent for an item without a deadline. */
    private val deadlinesElapsedMs = mutableMapOf<String, Long>()

    /** When each pending item was submitted, on [elapsedClock]. */
    private val submittedElapsedMs = mutableMapOf<String, Long>()

    private var voiceWasActive = false
    private var voiceFreeAtMs: Long? = null
    private var callWasActive = false
    private var callFreeAtMs: Long? = null
    private var cardVisibleSinceMs: Long? = null

    /**
     * Last sample instant at which a navigation guidance prompt was playing, or null when none
     * has been seen. The 1 s D-2 tail counts from this instant, so a tick that arrives late
     * cannot extend the tail past `lastPlaying + 1 s`, and unlike playback detection being
     * unavailable it leaves no hold at all.
     */
    private var navPromptLastPlayingAtMs: Long? = null

    /**
     * When the current navigation-guidance hold started for each pending item (D-2). The 20 s
     * cap limits one hold, not the item's age: an item created long before a prompt starts is
     * still held while that prompt plays, up to 20 s from this instant.
     */
    private val navHoldSinceMs = mutableMapOf<String, Long>()

    /** One in-flight delivery attempt outcome. */
    private sealed interface DeliveryOutcome {
        /** The deliverer returned a result. */
        data class Done(val result: InitiativeDeliveryResult) : DeliveryOutcome

        /** The delivery was cancelled by [cancelRunningSystemTurn] with the given reason. */
        data class Cancelled(val reason: String) : DeliveryOutcome
    }

    @Volatile
    private var holdObserver: HoldObserver? = null

    private class HoldObserver(val isWanted: () -> Boolean, val onSample: (HoldReason?) -> Unit)

    init {
        deliverer.attachHoldCheck { item -> currentHoldReason(item) }
    }

    /**
     * Reports on every [tick], while [isWanted] is true, what would hold a P1 message item back
     * right now (null: the assistant is free). Lets a producer follow "busy" without judging it
     * itself. [onSample] runs on the tick's coroutine with the engine lock released.
     */
    fun setHoldObserver(isWanted: () -> Boolean, onSample: (HoldReason?) -> Unit) {
        holdObserver = HoldObserver(isWanted, onSample)
    }

    /**
     * Subscribes to [signals] events (drive reset, late marking, arrival) and runs [tick]
     * every [tickIntervalMs] in [scope] for the process lifetime.
     */
    fun start(scope: CoroutineScope) {
        signals?.let { source ->
            scope.launch { source.events.collect { onSignalEvent(it) } }
        }
        scope.launch {
            while (isActive) {
                delay(tickIntervalMs)
                tick()
            }
        }
    }

    /**
     * Queues [initiative]. Returns false, after recording `submitted` and `dropped`, when the item
     * is already past its [Initiative.expiresAtMs] or, for P2, fails another drop rule. A pending
     * item with the same id, dedupe key or [Initiative.alertKey] is replaced by the new one.
     */
    fun submit(initiative: Initiative): Boolean {
        val now = clock()
        val elapsed = elapsedClock()
        synchronized(lock) {
            val created = if (initiative.createdAtMs == 0L) initiative.copy(createdAtMs = now) else initiative
            val effective = if (created.priority == InitiativePriority.P2 && created.expiresAtMs == null) {
                created.copy(expiresAtMs = defaultExpiryMs(created.kind, now, gapMs()))
            } else {
                created
            }
            val deadline = effective.expiresAtMs?.let { elapsed + (it - now) }
            recordSubmitted(effective, now)
            val reason = dropReasonLocked(effective, deadline, elapsed)
            if (reason != null) {
                recordDropped(effective, reason, now)
                return false
            }
            replacePendingLocked(effective, now)
            pending += effective
            submittedElapsedMs[effective.id] = elapsed
            deadline?.let { deadlinesElapsedMs[effective.id] = it }
            return true
        }
    }

    /**
     * Cancels pending initiative [id] (for example a queued message read-out whose link content
     * was cleared per AV-16) and records it dropped with [reason]. Returns false when no
     * pending item has that id. When the item is being delivered right now, the in-flight
     * delivery is discarded without a second diagnostic entry and without recording it as
     * delivered.
     */
    fun cancel(id: String, reason: String = DropReason.CANCELLED): Boolean {
        val now = clock()
        synchronized(lock) {
            val item = pending.firstOrNull { it.id == id } ?: return false
            dropPendingLocked(item, reason, now)
            return true
        }
    }

    /**
     * Cancels every pending item whose id, [Initiative.dedupeKey] or [Initiative.alertKey]
     * equals [key], recording dropped with [reason]. Returns true when at least one item matched.
     */
    fun cancelByKey(key: String, reason: String = DropReason.CANCELLED): Boolean {
        if (key.isBlank()) return false
        val now = clock()
        synchronized(lock) {
            val matches = pending.filter { it.id == key || it.dedupeKey == key || it.alertKey == key }
            matches.forEach { dropPendingLocked(it, reason, now) }
            return matches.isNotEmpty()
        }
    }

    /**
     * Marks the pending item [id] late, so its delivery (or next retry) uses its `lateText`
     * and records `delivered late` (an "Earlier reminder" at the next start). Returns false
     * when no pending item has that id.
     */
    fun markLate(id: String): Boolean {
        synchronized(lock) {
            if (pending.none { it.id == id }) return false
            lateIds += id
            return true
        }
    }

    /**
     * Settles every pending item whose [Initiative.isStillValid] predicate returns false as
     * dropped with reason `stale` (AV-16 freshness guard). Returns the number of items dropped.
     * [tick] also checks the guard before selecting and before speaking.
     */
    fun revalidate(): Int {
        val stale = invalidItems(pendingSnapshot())
        val now = clock()
        val dropped = synchronized(lock) { dropStaleLocked(stale, now) }
        runReleases()
        return dropped
    }

    /** Runs the owners' guards; never call it with [lock] held, they take their own locks. */
    private fun invalidItems(items: List<Initiative>): List<Initiative> =
        items.filter { it.isStillValid?.invoke() == false }

    /** Drops those of [stale] that are still the pending instance and returns how many were. */
    private fun dropStaleLocked(stale: List<Initiative>, now: Long): Int {
        val stillPending = stale.filter { item -> pending.any { it === item } }
        stillPending.forEach { dropPendingLocked(it, DropReason.STALE, now) }
        return stillPending.size
    }

    /**
     * Cancels an in-flight SYSTEM delivery, leaving its item in the queue to be delivered
     * again once the caller's reason (for example `driver_input`) clears (HAR-04). Returns true
     * while the delivery job runs or between selection and the job's start; false when the engine
     * is idle or the job already finished. A delivery that had already handed its speech over
     * when the cancel arrived still counts as delivered.
     */
    fun cancelRunningSystemTurn(reason: String): Boolean {
        val job = synchronized(lock) {
            val active = activeDeliveryJob
            if (active != null) {
                activeCancelReason = reason
                active
            } else if (delivering && !deliveryJobFinished) {
                // The item is selected but its delivery job is not published yet; [runDelivery]
                // reads this flag when it assigns the job, so the cancel is never lost.
                pendingSystemCancelReason = reason
                null
            } else {
                return false
            }
        }
        job?.cancel(CancellationException(reason))
        return true
    }

    /**
     * Re-samples the hold inputs and returns the wire reason holding [item] back right now, or
     * null when it may speak. Used by the deliverer right before speaking (HAR-04) and by
     * callers that need the current hold state.
     */
    fun currentHoldReason(item: Initiative): String? = holdReason(item)?.wire

    private fun holdReason(item: Initiative): HoldReason? {
        val inputs = holdInputs()
        val elapsed = elapsedClock()
        synchronized(lock) {
            updateHoldTimersLocked(inputs, elapsed)
            return holdReasonLocked(item, inputs, elapsed)
        }
    }

    /** Returns true when the observer took a sample, so the hold timers have to be kept. */
    private fun sampleHoldObserver(): Boolean {
        val observer = holdObserver ?: return false
        // The observer is not the engine's code: whatever it throws, the tick loop goes on.
        return runCatching {
            val isWanted = observer.isWanted()
            if (isWanted) observer.onSample(holdReason(HOLD_PROBE))
            isWanted
        }.getOrDefault(true)
    }

    private fun dropPendingLocked(item: Initiative, reason: String, now: Long) {
        pending.removeAll { it.id == item.id }
        clearItemStateLocked(item.id)
        if (questionDeliveryId == item.id) questionDeliveryId = null
        if (deliveringId == item.id) cancelledDuringDelivery += item.id
        if (reason in RELEASING_DROP_REASONS) item.onDropped?.let { releasesDue += it }
        recordDropped(item, reason, now)
    }

    /** Tells the producers of dropped items; never call it with [lock] held. */
    private fun runReleases() {
        val due = synchronized(lock) { releasesDue.toList().also { releasesDue.clear() } }
        due.forEach { it() }
    }

    private fun clearItemStateLocked(id: String) {
        retryAfterMs.remove(id)
        failureCounts.remove(id)
        failurePaused.remove(id)
        lateIds.remove(id)
        heldCardShown.remove(id)
        activeHolds.remove(id)
        navHoldSinceMs.remove(id)
        deadlinesElapsedMs.remove(id)
        submittedElapsedMs.remove(id)
    }

    private fun replacePendingLocked(newer: Initiative, now: Long) {
        pending
            .filter { supersedes(newer, it) }
            .forEach { dropPendingLocked(it, DropReason.REPLACED, now) }
    }

    /** Whether [newer] takes the place of the pending [older] (D-3: one pending item per alert). */
    private fun supersedes(newer: Initiative, older: Initiative): Boolean {
        val dedupeKey = dedupeKeyOf(newer)
        val sameDedupeKey = dedupeKey != null && dedupeKeyOf(older) == dedupeKey
        val sameAlert = !newer.alertKey.isNullOrBlank() && older.alertKey == newer.alertKey
        return older.id == newer.id || sameDedupeKey || sameAlert
    }

    /**
     * Applies one evaluation: drops expired, stale and ineligible items, updates hold state (showing a held P1
     * reminder's card silently once), picks the first ready item in priority order and delivers
     * at most one initiative. Returns the delivered initiative, or null when nothing was due,
     * was held or failed.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ComplexCondition", "LoopWithTooManyJumpStatements") // one evaluation pass
    suspend fun tick(): Initiative? {
        val isObserved = sampleHoldObserver()
        val queued = synchronized(lock) {
            if (delivering) return null
            if (pending.isEmpty()) {
                if (!isObserved) resetHoldTimersLocked()
                return null
            }
            pending.toList()
        }
        val inputs = holdInputs()
        val stale = invalidItems(queued)
        val now = clock()
        val elapsed = elapsedClock()
        var chosen: Initiative? = null
        var firstAttempt = true
        val heldCards = mutableListOf<Initiative>()
        synchronized(lock) {
            if (delivering) return null
            updateHoldTimersLocked(inputs, elapsed)
            dropRejectedLocked(now, elapsed)
            dropStaleLocked(stale, now)
            sortPendingLocked()
            for (candidate in pending.toList()) {
                val hold = holdReasonLocked(candidate, inputs, elapsed)
                if (hold != null) {
                    noteHeldLocked(candidate, hold.wire, now)
                    if (candidate.priority == InitiativePriority.P1 && candidate.card != null &&
                        heldCards.isEmpty() && !inputs.listOrConfirmationVisible &&
                        hold != HoldReason.CarOff && heldCardShown.add(candidate.id)
                    ) {
                        heldCards += candidate
                    }
                    continue
                }
                activeHolds.remove(candidate.id)
                chosen = candidate
                delivering = true
                deliveringId = candidate.id
                deliveryJobFinished = false
                firstAttempt = (failureCounts[candidate.id] ?: 0) == 0
                if (candidate.asksQuestion) questionDeliveryId = candidate.id
                break
            }
        }
        runReleases()
        heldCards.forEach { showHeldCard(it) }
        val item = chosen ?: return null
        val speakNow = synchronized(lock) {
            !(item.priority == InitiativePriority.P1 && beQuiet && !speakRemindersWhenQuiet())
        }
        val lateNow = synchronized(lock) { lateIds.contains(item.id) }
        val options = InitiativeDeliveryOptions(
            speak = speakNow,
            late = lateNow,
            firstAttempt = firstAttempt,
        )
        val outcome = try {
            runDelivery(item, options)
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                delivering = false
                if (deliveringId == item.id) deliveringId = null
                activeDeliveryJob = null
                activeCancelReason = null
                pendingSystemCancelReason = null
                deliveryJobFinished = false
                if (questionDeliveryId == item.id) questionDeliveryId = null
            }
            throw cancelled
        }
        val nowAfter = clock()
        val canRecord = synchronized(lock) {
            delivering = false
            if (deliveringId == item.id) deliveringId = null
            pendingSystemCancelReason = null
            deliveryJobFinished = false
            recordOutcomeLocked(item, outcome, nowAfter)
        }
        runReleases()
        return if (canRecord) item else null
    }

    @Suppress("TooGenericExceptionCaught") // delivery boundary: any failure becomes a failed delivery; cancellation is rethrown
    private suspend fun runDelivery(item: Initiative, options: InitiativeDeliveryOptions): DeliveryOutcome {
        var result: InitiativeDeliveryResult? = null
        var failure: Throwable? = null
        var requestCancel: String? = null
        coroutineScope {
            // LAZY + publish-then-start (HAR-04): a cancel arriving while the job is launched
            // sets the cancel reason under the lock, so the delivery can never run uncancelled.
            val job = launch(start = CoroutineStart.LAZY) {
                try {
                    result = deliverer.deliver(item, trace, options)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error
                }
            }
            val cancelBeforeStart = synchronized(lock) {
                activeDeliveryJob = job
                val pending = pendingSystemCancelReason
                pendingSystemCancelReason = null
                activeCancelReason = pending
                pending
            }
            if (cancelBeforeStart != null) {
                job.cancel(CancellationException(cancelBeforeStart))
            } else {
                job.start()
            }
            try {
                job.join()
            } finally {
                synchronized(lock) {
                    requestCancel = activeCancelReason
                    activeCancelReason = null
                    activeDeliveryJob = null
                    deliveryJobFinished = true
                }
            }
        }
        val done = result
        val cancelledReason = requestCancel
        return when {
            // A cancel that arrived during the synchronous hand-off changes nothing: the speech is
            // already queued, and keeping the item would speak it twice.
            done != null && done.delivered -> DeliveryOutcome.Done(done)
            cancelledReason != null -> DeliveryOutcome.Cancelled(cancelledReason)
            done != null -> DeliveryOutcome.Done(done)
            failure != null -> DeliveryOutcome.Done(InitiativeDeliveryResult(delivered = false))
            else -> throw CancellationException("initiative delivery cancelled")
        }
    }

    private fun recordOutcomeLocked(item: Initiative, outcome: DeliveryOutcome, now: Long): Boolean {
        if (cancelledDuringDelivery.remove(item.id)) {
            clearQuestionDeliveryLocked(item)
            return false
        }
        return when (outcome) {
            is DeliveryOutcome.Cancelled -> {
                noteHeldLocked(item, outcome.reason, now)
                clearQuestionDeliveryLocked(item)
                false
            }
            is DeliveryOutcome.Done -> recordResultLocked(item, outcome.result, now)
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount") // success, requeue, retry and exhausted-attempt branches
    private fun recordResultLocked(item: Initiative, result: InitiativeDeliveryResult, now: Long): Boolean {
        result.requeueReason?.let { reason ->
            noteHeldLocked(item, reason, now)
            clearQuestionDeliveryLocked(item)
            return false
        }
        if (!result.delivered) {
            val attempts = (failureCounts[item.id] ?: 0) + 1
            failureCounts[item.id] = attempts
            if (attempts >= MAX_DELIVERY_ATTEMPTS) {
                retryAfterMs.remove(item.id)
                if (item.priority == InitiativePriority.P2) {
                    dropPendingLocked(item, DropReason.FAILED, now)
                } else {
                    // P1 is never dropped: pause retries until the next start edge.
                    failurePaused += item.id
                }
            } else {
                retryAfterMs[item.id] = elapsedClock() + AssistantBudgets.INITIATIVE_DELIVERY_RETRY_MS
            }
            clearQuestionDeliveryLocked(item)
            item.onFailed?.let { releasesDue += it }
            return false
        }
        val wasLate = item.id in lateIds || result.late
        pending.removeAll { it.id == item.id }
        clearItemStateLocked(item.id)
        val skippedReason = result.skippedReason
        if (skippedReason != null) {
            item.onDropped?.let { releasesDue += it }
            recordDropped(item, skippedReason, now)
            clearQuestionDeliveryLocked(item)
            return true
        }
        recordDelivered(item, wasLate, now)
        if (item.priority == InitiativePriority.P2) {
            val alertKey = alertKeyOf(item)
            p2AlertsThisDrive += alertKey
            lastP2DeliveredAtElapsedMs = elapsedClock()
            lastP2DeliveredAlertKey = alertKey
            dedupeKeyOf(item)?.let { deliveredByKey[it] = item }
        }
        if (item.asksQuestion) {
            // The unavailable listener consumes questionDeliveryId when the window was already
            // dropped during delivery; only an open window locks.
            if (questionDeliveryId == item.id) {
                openQuestion = true
                questionInitiativeId = item.id
            }
            questionDeliveryId = null
        }
        return true
    }

    private fun clearQuestionDeliveryLocked(item: Initiative) {
        if (item.asksQuestion && questionDeliveryId == item.id) questionDeliveryId = null
    }

    private suspend fun showHeldCard(cardInitiative: Initiative) {
        try {
            deliverer.showHeldCard(cardInitiative, trace)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed held-card preview never fails the initiative; delivery still proceeds.
        }
    }

    /**
     * Marks P2 muted for the rest of the drive ("Be quiet", Section 4.8.4); P1 reminders still
     * show their card and are spoken only when "Speak reminders while quiet" is on.
     */
    fun setBeQuiet() {
        synchronized(lock) { beQuiet = true }
    }

    fun clearBeQuiet() {
        synchronized(lock) { beQuiet = false }
    }

    fun isBeQuiet(): Boolean = synchronized(lock) { beQuiet }

    /** Clears the open-question lock once the driver answered or a new turn started. */
    fun clearOpenQuestion() {
        synchronized(lock) {
            openQuestion = false
            questionInitiativeId = null
        }
    }

    /**
     * Clears the open-question lock once the Stage's QUESTION listening window closed normally
     * (timer, barge-in or a new turn), so a later answer cannot be attributed to a finished
     * question.
     */
    fun onQuestionWindowClosed() {
        synchronized(lock) {
            openQuestion = false
            questionInitiativeId = null
        }
    }

    /**
     * Records `no_listen` on the question being delivered or currently open when the Stage
     * dropped its QUESTION listening window because `VoiceSessionPort.openSession` returned false
     * (Section 4.8.5), and releases the open-question lock since no voice answer can arrive.
     */
    fun onQuestionListenUnavailable() {
        val now = clock()
        synchronized(lock) {
            val pendingId = questionDeliveryId
            if (pendingId != null) {
                recordDelivered(id = pendingId, kind = kindWireOfLocked(pendingId), late = false, atMs = now)
                questionDeliveryId = null
                questionInitiativeId = null
                openQuestion = false
                return
            }
            val id = questionInitiativeId ?: return
            recordDelivered(id = id, kind = kindWireOfLocked(id), late = false, atMs = now)
            questionInitiativeId = null
            openQuestion = false
        }
    }

    /** Sort-ordered pending snapshot for monitoring and tests. */
    fun pendingSnapshot(): List<Initiative> = synchronized(lock) {
        sortPendingLocked()
        pending.toList()
    }

    /**
     * Applies a car signal event: [CarSignalEvent.Start] resets the per-drive P2 counters,
     * "be quiet", dedupe history and open question; [CarSignalEvent.Off] marks pending P1
     * reminders as late so their delivery records `delivered late`, drops pending message
     * steps because AV-16 cleared link content at ignition off, and drops optional P2 items
     * (HAR-14); [CarSignalEvent.Arrival] drops pending closing-time and destination-weather items.
     */
    fun onSignalEvent(event: CarSignalEvent) {
        val now = clock()
        synchronized(lock) {
            when (event) {
                is CarSignalEvent.Start -> {
                    p2AlertsThisDrive.clear()
                    lastP2DeliveredAtElapsedMs = null
                    lastP2DeliveredAlertKey = null
                    beQuiet = false
                    deliveredByKey.clear()
                    retryAfterMs.clear()
                    failureCounts.clear()
                    failurePaused.clear()
                    activeHolds.clear()
                    openQuestion = false
                    questionInitiativeId = null
                }
                is CarSignalEvent.Off -> {
                    pending
                        .filter { it.priority == InitiativePriority.P1 && it.kind == InitiativeKind.REMINDER }
                        .forEach { lateIds += it.id }
                    pending.filter { it.action != null }.forEach { item ->
                        dropPendingLocked(item, DropReason.IGNITION_OFF, now)
                    }
                    pending.filter { it.priority == InitiativePriority.P2 }.forEach { item ->
                        dropPendingLocked(item, DropReason.CAR_OFF, now)
                    }
                }
                is CarSignalEvent.Arrival -> dropKindsLocked(ARRIVAL_OBSOLETE_KINDS, DropReason.ARRIVED, now)
                is CarSignalEvent.Park -> Unit
            }
        }
        runReleases()
    }

    private fun dropKindsLocked(kinds: Set<InitiativeKind>, reason: String, now: Long) {
        pending
            .filter { it.kind in kinds && it.priority == InitiativePriority.P2 }
            .forEach { dropPendingLocked(it, reason, now) }
    }

    private fun dropRejectedLocked(now: Long, elapsed: Long) {
        pending.toList().forEach { candidate ->
            val reason = dropReasonLocked(candidate, deadlinesElapsedMs[candidate.id], elapsed)
            if (reason != null) dropPendingLocked(candidate, reason, now)
        }
    }

    private fun dropReasonLocked(item: Initiative, deadlineElapsedMs: Long?, elapsed: Long): String? {
        if (deadlineElapsedMs != null && elapsed >= deadlineElapsedMs) return DropReason.EXPIRED
        if (item.priority == InitiativePriority.P1) return null
        if (!featureEnabled(item.kind)) return DropReason.SETTING_OFF
        if (beQuiet) return DropReason.BE_QUIET
        if (item.asksQuestion && openQuestion) return DropReason.OPEN_QUESTION
        if (duplicateReasonLocked(item) != null) return DropReason.DUPLICATE
        if (exceedsPerDriveLocked(item)) return DropReason.MAX_PER_DRIVE
        return null
    }

    private fun exceedsPerDriveLocked(item: Initiative): Boolean {
        if (p2AlertsThisDrive.contains(alertKeyOf(item))) return false
        return p2AlertsThisDrive.size >= maxPerDrive().coerceAtLeast(0)
    }

    private fun duplicateReasonLocked(item: Initiative): String? {
        val key = dedupeKeyOf(item) ?: return null
        val previous = deliveredByKey[key] ?: return null
        if (item.kind == InitiativeKind.RUNNING_LATE && item.lateByMs != null && previous.lateByMs != null) {
            val grownBy = item.lateByMs - previous.lateByMs
            if (grownBy >= AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS) return null
        }
        return DropReason.DUPLICATE
    }

    /**
     * Dedupe identity of [item]: its kind plus its explicit, non-blank [Initiative.dedupeKey].
     * Returns null when the item has no usable key, since without an entity key there is nothing
     * to dedupe on.
     */
    private fun dedupeKeyOf(item: Initiative): Pair<InitiativeKind, String>? =
        item.dedupeKey?.takeIf { it.isNotBlank() }?.let { item.kind to it }

    /**
     * Unified alert identity for the per-drive maximum (D-3): [Initiative.alertKey] when set,
     * else the dedupe key, else the item id, each scoped by kind for the fallbacks.
     */
    private fun alertKeyOf(item: Initiative): String {
        item.alertKey?.takeIf { it.isNotBlank() }?.let { return it }
        item.dedupeKey?.takeIf { it.isNotBlank() }?.let { return "${item.kind.wire}:$it" }
        return "${item.kind.wire}:${item.id}"
    }

    private fun sortPendingLocked() {
        pending.sortWith(Comparator { a, b ->
            val byPriority = a.priority.ordinal.compareTo(b.priority.ordinal)
            if (byPriority != 0) return@Comparator byPriority
            if (a.priority == InitiativePriority.P1) {
                a.createdAtMs.compareTo(b.createdAtMs)
            } else {
                val ea = deadlinesElapsedMs[a.id]
                val eb = deadlinesElapsedMs[b.id]
                when {
                    ea != null && eb != null && ea != eb -> ea.compareTo(eb)
                    ea != null && eb == null -> -1
                    ea == null && eb != null -> 1
                    else -> a.createdAtMs.compareTo(b.createdAtMs)
                }
            }
        })
    }

    /** Applies the sampled [inputs] to the hold timers; [now] is on [elapsedClock]. */
    private fun updateHoldTimersLocked(inputs: InitiativeHoldInputs, now: Long) {
        if (inputs.voiceSessionActive) {
            voiceWasActive = true
            voiceFreeAtMs = null
        } else if (voiceWasActive) {
            voiceWasActive = false
            voiceFreeAtMs = now
        }
        if (inputs.callActive) {
            callWasActive = true
            callFreeAtMs = null
        } else if (callWasActive) {
            callWasActive = false
            callFreeAtMs = now
        }
        if (inputs.navigationPromptPlaying) {
            navPromptLastPlayingAtMs = now
        }
        if (inputs.listOrConfirmationVisible) {
            if (cardVisibleSinceMs == null) cardVisibleSinceMs = now
        } else {
            cardVisibleSinceMs = null
        }
    }

    private fun resetHoldTimersLocked() {
        voiceWasActive = false
        voiceFreeAtMs = null
        callWasActive = false
        callFreeAtMs = null
        cardVisibleSinceMs = null
        navPromptLastPlayingAtMs = null
        activeHolds.clear()
        navHoldSinceMs.clear()
    }

    @Suppress("CyclomaticComplexMethod", "ComplexCondition") // one ordered check per hold rule of Section 4.8.3
    private fun holdReasonLocked(item: Initiative, inputs: InitiativeHoldInputs, now: Long): HoldReason? {
        if (failurePaused.contains(item.id)) return HoldReason.DeliveryFailed
        retryAfterMs[item.id]?.let { if (now < it) return HoldReason.DeliveryBackoff }
        item.deferUntilElapsedMs?.let { if (now < it) return HoldReason.Deferred }
        // A call before the voice session: a call announced during a question counts as both.
        val callHeld = inputs.callActive ||
            callFreeAtMs?.let { now - it < AssistantBudgets.INITIATIVE_CALL_HOLD_MS } == true
        if (callHeld) return HoldReason.Call
        val voiceTailHeld = !item.skipsVoiceTail &&
            voiceFreeAtMs?.let { now - it < AssistantBudgets.INITIATIVE_VOICE_HOLD_MS } == true
        val voiceHeld = inputs.voiceSessionActive || voiceTailHeld
        if (voiceHeld) return HoldReason.VoiceSession
        val navigationTailHeld = navPromptLastPlayingAtMs?.let { lastPlayingAt ->
            now - lastPlayingAt in 0 until AssistantBudgets.INITIATIVE_NAV_PROMPT_TAIL_MS
        } == true
        if (inputs.navigationPromptPlaying || navigationTailHeld) {
            val holdSinceMs = navHoldSinceMs.getOrPut(item.id) { now }
            if (now - holdSinceMs in 0 until AssistantBudgets.INITIATIVE_NAV_HOLD_CAP_MS) {
                return HoldReason.NavigationGuidance
            }
        } else {
            navHoldSinceMs.remove(item.id)
        }
        if (item.priority == InitiativePriority.P2) {
            val distance = inputs.maneuverDistanceMeters
            if (distance != null && distance in 0..AssistantBudgets.INITIATIVE_MANEUVER_HOLD_METERS) {
                return HoldReason.Maneuver
            }
        }
        if (inputs.reverseGear) return HoldReason.ReverseGear
        val cardSince = cardVisibleSinceMs
        if (inputs.listOrConfirmationVisible && cardSince != null &&
            now - cardSince < AssistantBudgets.INITIATIVE_CARD_HOLD_CAP_MS
        ) {
            return HoldReason.ListOrConfirmation
        }
        val isGapBound = item.priority == InitiativePriority.P2 && !item.isTimeCritical
        if (isGapBound && gapHeldLocked(now, alertKeyOf(item))) {
            return HoldReason.Gap
        }
        val car = signals?.current()
        val carOff = car != null && !car.powered && !car.driveReady
        if (carOff || (inputs.poweringOff && !isParkingMomentLocked(item, now))) return HoldReason.CarOff
        return null
    }

    /**
     * Whether [item] may still speak while the car is powering off (D-15): the switch-off itself is
     * the usual park moment. Bounded from its submission, because a powering-off car can stay in
     * that state long after the driver left, and speech nobody hears would count as delivered.
     */
    private fun isParkingMomentLocked(item: Initiative, now: Long): Boolean {
        val submittedAt = submittedElapsedMs[item.id] ?: return false
        return item.belongsToParking && now - submittedAt in 0 until PARKING_MOMENT_MS
    }

    /**
     * Whether [now] (on [elapsedClock]) is inside the P2 gap. An item of the alert that was last
     * delivered is not held: the lead and due phases of one event count as one alert (D-3,
     * BUG-048).
     */
    private fun gapHeldLocked(now: Long, alertKey: String): Boolean {
        val last = lastP2DeliveredAtElapsedMs ?: return false
        if (alertKey == lastP2DeliveredAlertKey) return false
        val gap = gapMs()
        return gap > 0 && now - last in 0 until gap
    }

    private fun noteHeldLocked(item: Initiative, reason: String, now: Long) {
        if (activeHolds[item.id] == reason) return
        activeHolds[item.id] = reason
        diagnostics.record(InitiativeDecision.Held(item.id, item.kind.wire, reason, now))
    }

    private fun kindWireOfLocked(id: String): String =
        pending.firstOrNull { it.id == id }?.kind?.wire.orEmpty()

    private fun recordSubmitted(item: Initiative, now: Long) {
        diagnostics.record(InitiativeDecision.Submitted(item.id, item.kind.wire, now))
    }

    private fun recordDelivered(item: Initiative, late: Boolean, now: Long) {
        recordDelivered(item.id, item.kind.wire, late, now)
    }

    private fun recordDelivered(id: String, kind: String, late: Boolean, atMs: Long) {
        diagnostics.record(InitiativeDecision.Delivered(id, kind, late, atMs))
    }

    private fun recordDropped(item: Initiative, reason: String, now: Long) {
        diagnostics.record(InitiativeDecision.Dropped(item.id, item.kind.wire, reason, now))
    }

    companion object {
        /** P2 leave-time expiry (Section 4.8.3). */
        const val LEAVE_TIME_TTL_MS = 5 * 60_000L

        /** P2 running-late expiry. */
        const val RUNNING_LATE_TTL_MS = 3 * 60_000L

        /**
         * How long a break or destination-weather item outlives the gap between alerts, so one
         * queued just after another alert can still be spoken.
         */
        const val GAP_HELD_GRACE_MS = 5 * 60_000L

        private const val DEFAULT_GAP_MS = 10 * 60_000L

        /** Stands for any P1 message item when the hold rules are sampled for the observer. */
        private val HOLD_PROBE = Initiative(id = "hold-probe", kind = InitiativeKind.MESSAGE_READING, text = "")

        private val RELEASING_DROP_REASONS = setOf(DropReason.EXPIRED, DropReason.STALE, DropReason.CAR_OFF)

        /** How long after its submission an item about parking may speak in a car powering off. */
        const val PARKING_MOMENT_MS = 10_000L

        /** P2 arrival-summary expiry. */
        const val ARRIVAL_SUMMARY_TTL_MS = 60_000L

        /** P2 closing time has no time expiry: it lasts until arrival (Section 4.8.3). */
        const val CLOSING_TIME_UNTIL_ARRIVAL = true

        /** P2 kinds that are about the destination still ahead, obsolete once the car arrived. */
        private val ARRIVAL_OBSOLETE_KINDS =
            setOf(InitiativeKind.CLOSING_TIME, InitiativeKind.DESTINATION_WEATHER)

        /** Consecutive failed delivery attempts before P2 drops (`failed`) / P1 pauses until start. */
        const val MAX_DELIVERY_ATTEMPTS = 3

        /**
         * The kind-specific P2 expiry from submission time (Section 4.8.3), or null when the
         * kind expires on arrival instead (closing time) or has no expiry. [gapMs] is the
         * configured gap between P2 alerts.
         */
        fun defaultExpiryMs(kind: InitiativeKind, now: Long, gapMs: Long = DEFAULT_GAP_MS): Long? = when (kind) {
            InitiativeKind.LEAVE_TIME -> now + LEAVE_TIME_TTL_MS
            InitiativeKind.RUNNING_LATE -> now + RUNNING_LATE_TTL_MS
            InitiativeKind.BREAK, InitiativeKind.DESTINATION_WEATHER -> now + gapMs + GAP_HELD_GRACE_MS
            InitiativeKind.ARRIVAL_SUMMARY -> now + ARRIVAL_SUMMARY_TTL_MS
            InitiativeKind.BRIEFING, InitiativeKind.CLOSING_TIME,
            InitiativeKind.REMINDER, InitiativeKind.MESSAGE_READING -> null
        }
    }
}
