package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.InitiativeTraceKind
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignalsPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The initiative engine (Section 4.8): one queue for P1 reminders/message reading and P2
 * proactive items, with priorities, hold rules, rate limits, "be quiet", delivery and expiry.
 *
 * **Priorities (4.8.2):** P1 before P2; oldest P1 first, earliest-expiring P2 first (P2 without
 * expiry after the expiring ones, then oldest).
 *
 * **Hold rules (4.8.3)**, re-checked every [tickIntervalMs] (`500 ms`):
 * `voice_session` (voice busy, then 2 s after it ends), `call` (busy, then 3 s),
 * `navigation_guidance` (playing, then 1 s after; capped at 20 s total for initiatives with
 * [Initiative.capNavigationHold], after which only a prompt actively playing now plus its
 * 500 ms tail holds), `maneuver` (within 200 m, P2 only), `reverse`, and
 * `list_or_confirmation` (visible list/confirmation card, capped at 30 s). While the car is
 * off (`car_off`) nothing is delivered: a held P1 reminder stays pending and is delivered as
 * late at the next start. A held P1 reminder's card is shown silently through
 * [InitiativeDeliverer.showHeldCard]. **P1 is never dropped (AV-21).**
 *
 * **P2 drops:** expired by kind ([defaultExpiryMs]), `setting_off` ([featureEnabled]),
 * `rate_limited` (at most [maxPerDrive] spoken P2 items per drive, at least [gapMs] between
 * them), `open_question` (one open question at a time), `duplicate` (same kind and non-blank
 * [Initiative.dedupeKey]; an item with a null or blank dedupe key has no entity identity and is
 * never deduped; running-late repeats only when [Initiative.lateByMs] grew by at
 * least [AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS]), `be_quiet`, `arrived` for a
 * pending closing-time item, and `failed` after [MAX_DELIVERY_ATTEMPTS] consecutive delivery
 * failures. A failing P1 pauses (`delivery_failed`) until the next [CarSignalEvent.Start].
 * Drive state resets on [CarSignalEvent.Start]; an [CarSignalEvent.Off] marks pending P1
 * reminders late.
 *
 * **Be quiet (4.8.4):** [setBeQuiet] mutes P2 for the rest of the drive; P1 still shows its
 * card and is spoken only when [speakRemindersWhenQuiet] is on (otherwise its card shows
 * silently through [InitiativeDeliverer.deliver] with `speak = false`; a message read-out is
 * handled silently through its read-out callback).
 *
 * **Trace:** created on submit, `held` with reason and duration when a hold ends or the item
 * drops, `dropped` with reason, `delivered` or `delivered late`.
 */
@Suppress("TooManyFunctions", "LongParameterList") // initiative queue API; ports and budgets are the constructor
class InitiativeEngine(
    private val deliverer: InitiativeDeliverer,
    /** The trace lifecycle events (`initiative ...`) are recorded into. */
    val trace: TurnTrace = TurnTrace(ActionOrigin.SYSTEM),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxPerDrive: () -> Int = { 3 },
    private val gapMs: () -> Long = { 10 * 60_000L },
    private val speakRemindersWhenQuiet: () -> Boolean = { true },
    private val featureEnabled: (InitiativeKind) -> Boolean = { true },
    private val holdInputs: () -> InitiativeHoldInputs = { InitiativeHoldInputs() },
    private val signals: CarSignalsPort? = null,
    private val tickIntervalMs: Long = AssistantBudgets.INITIATIVE_TICK_MS,
) {
    private val lock = Any()
    private val pending = mutableListOf<Initiative>()
    private var delivering = false
    private var deliveringId: String? = null
    private val cancelledDuringDelivery = mutableSetOf<String>()

    private var p2DeliveredThisDrive = 0
    private var lastP2DeliveredAtMs: Long? = null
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

    private var heldCandidateId: String? = null
    private var holdReason: String? = null
    private var holdStartedAtMs: Long? = null

    private var voiceWasActive = false
    private var voiceFreeAtMs: Long? = null
    private var callWasActive = false
    private var callFreeAtMs: Long? = null
    private var navWasPlaying = false
    private var navHoldStartedAtMs: Long? = null
    private var navGuidanceFreeAtMs: Long? = null
    private var navGuidanceStoppedAtMs: Long? = null
    private var navCapCandidateId: String? = null
    private var navCapStartedAtMs: Long? = null
    private var cardVisibleSinceMs: Long? = null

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
     * Queues [initiative]. P2 items that fail a drop rule are rejected immediately (traced
     * created then dropped) and return false; P1 items are always queued (AV-21).
     */
    fun submit(initiative: Initiative): Boolean {
        val now = clock()
        synchronized(lock) {
            val created = if (initiative.createdAtMs == 0L) initiative.copy(createdAtMs = now) else initiative
            val effective = if (created.priority == InitiativePriority.P2 && created.expiresAtMs == null) {
                created.copy(expiresAtMs = defaultExpiryMs(created.kind, now))
            } else {
                created
            }
            trace.initiative(effective.id, InitiativeTraceKind.CREATED)
            val reason = rejectReasonLocked(effective, now)
            if (reason != null) {
                trace.initiative(effective.id, InitiativeTraceKind.DROPPED, reason = reason)
                return false
            }
            pending += effective
            return true
        }
    }

    /**
     * Cancels pending initiative [id] (for example a queued message read-out whose link content
     * was cleared per AV-16) and traces it `dropped` with [reason]. Returns false when no
     * pending item has that id. When the item is being delivered right now, the in-flight
     * delivery is discarded without a second trace and without recording it as delivered.
     */
    fun cancel(id: String, reason: String = "cancelled"): Boolean {
        val now = clock()
        synchronized(lock) {
            val item = pending.firstOrNull { it.id == id } ?: return false
            dropItemLocked(item, reason, now)
            return true
        }
    }

    private fun dropItemLocked(item: Initiative, reason: String, now: Long) {
        pending.removeAll { it.id == item.id }
        retryAfterMs.remove(item.id)
        failureCounts.remove(item.id)
        failurePaused.remove(item.id)
        lateIds.remove(item.id)
        heldCardShown.remove(item.id)
        if (questionDeliveryId == item.id) questionDeliveryId = null
        if (deliveringId == item.id) cancelledDuringDelivery += item.id
        flushHeldForLocked(item.id, now)
        trace.initiative(item.id, InitiativeTraceKind.DROPPED, reason = reason)
    }

    /**
     * Applies one 500 ms evaluation: drops ineligible P2 items, updates hold state (showing a
     * held P1 reminder's card silently once) and delivers at most one initiative. Returns the
     * delivered initiative, or null when nothing was due or the delivery failed.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ComplexCondition") // one evaluation pass
    suspend fun tick(): Initiative? {
        val now = clock()
        synchronized(lock) {
            if (delivering) return null
            if (pending.isEmpty()) {
                resetHoldTimersLocked()
                return null
            }
        }
        val inputs = holdInputs()
        var chosen: Initiative? = null
        var heldCard: Initiative? = null
        var firstAttempt = true
        synchronized(lock) {
            if (delivering) return null
            updateHoldTimersLocked(inputs, now)
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (candidate.priority == InitiativePriority.P1) continue
                val reason = rejectReasonLocked(candidate, now)
                if (reason != null) {
                    iterator.remove()
                    retryAfterMs.remove(candidate.id)
                    failureCounts.remove(candidate.id)
                    failurePaused.remove(candidate.id)
                    flushHeldForLocked(candidate.id, now)
                    trace.initiative(candidate.id, InitiativeTraceKind.DROPPED, reason = reason)
                }
            }
            sortPendingLocked()
            val first = pending.firstOrNull()
            if (first == null) {
                navCapCandidateId = null
                navCapStartedAtMs = null
            } else {
                if (!first.capNavigationHold) {
                    navCapCandidateId = null
                    navCapStartedAtMs = null
                } else if (navCapCandidateId != null && navCapCandidateId != first.id) {
                    navCapCandidateId = null
                    navCapStartedAtMs = null
                }
                val backoffUntil = retryAfterMs[first.id]
                val reason = when {
                    failurePaused.contains(first.id) -> "delivery_failed"
                    backoffUntil != null && now < backoffUntil -> "delivery_backoff"
                    else -> holdReasonLocked(first, inputs, now)
                }
                if (reason != null) {
                    // The navigation cap starts only when the navigation hold actually begins
                    // for this candidate, not when the item first reaches the queue head.
                    if (first.capNavigationHold && reason == "navigation_guidance" &&
                        navCapCandidateId != first.id
                    ) {
                        navCapCandidateId = first.id
                        navCapStartedAtMs = now
                    }
                    if (heldCandidateId != first.id || holdReason != reason) {
                        putHeldLocked(first.id, reason, now)
                    }
                    // A reminder card queues behind a visible list/confirmation card and is not
                    // shown while the car is off: its card would replace or wake the other card.
                    // Delivery backoff and paused retries keep the held card visible.
                    if (first.priority == InitiativePriority.P1 && first.card != null &&
                        reason != "list_or_confirmation" && reason != "car_off" &&
                        heldCardShown.add(first.id)
                    ) {
                        heldCard = first
                    }
                } else {
                    flushHeldForLocked(first.id, now)
                    chosen = first
                    delivering = true
                    deliveringId = first.id
                    firstAttempt = (failureCounts[first.id] ?: 0) == 0
                    if (first.asksQuestion) questionDeliveryId = first.id
                }
            }
        }

        heldCard?.let { cardInitiative ->
            try {
                deliverer.showHeldCard(cardInitiative, trace)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed held-card preview never fails the initiative; delivery still proceeds.
            }
        }
        val item = chosen ?: return null
        val speakNow = synchronized(lock) {
            !(item.priority == InitiativePriority.P1 && beQuiet && !speakRemindersWhenQuiet())
        }
        val lateNow = synchronized(lock) { lateIds.contains(item.id) }
        val result = try {
            deliverer.deliver(
                initiative = item,
                trace = trace,
                options = InitiativeDeliveryOptions(
                    speak = speakNow,
                    late = lateNow,
                    firstAttempt = firstAttempt,
                ),
            )
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                delivering = false
                if (deliveringId == item.id) deliveringId = null
                cancelledDuringDelivery.remove(item.id)
                if (questionDeliveryId == item.id) questionDeliveryId = null
            }
            throw cancelled
        } catch (_: Exception) {
            InitiativeDeliveryResult(delivered = false)
        }

        val canRecord = synchronized(lock) {
            delivering = false
            if (deliveringId == item.id) deliveringId = null
            val wasCancelled = cancelledDuringDelivery.remove(item.id)
            if (wasCancelled) {
                false
            } else if (!result.delivered) {
                val attempts = (failureCounts[item.id] ?: 0) + 1
                failureCounts[item.id] = attempts
                if (attempts >= MAX_DELIVERY_ATTEMPTS) {
                    retryAfterMs.remove(item.id)
                    if (item.priority == InitiativePriority.P2) {
                        pending.removeAll { it.id == item.id }
                        failureCounts.remove(item.id)
                        heldCardShown.remove(item.id)
                        lateIds.remove(item.id)
                        trace.initiative(item.id, InitiativeTraceKind.DROPPED, reason = "failed")
                    } else {
                        // P1 is never dropped: pause retries until the next start edge.
                        failurePaused += item.id
                    }
                } else {
                    retryAfterMs[item.id] =
                        clock() + AssistantBudgets.INITIATIVE_DELIVERY_RETRY_MS
                }
                if (item.asksQuestion && questionDeliveryId == item.id) questionDeliveryId = null
                false
            } else {
                retryAfterMs.remove(item.id)
                failureCounts.remove(item.id)
                failurePaused.remove(item.id)
                pending.removeAll { it.id == item.id }
                heldCardShown.remove(item.id)
                val wasLate = lateIds.remove(item.id) || result.late
                if (result.skippedReason != null) {
                    trace.initiative(item.id, InitiativeTraceKind.DROPPED, reason = result.skippedReason)
                    if (questionDeliveryId == item.id) questionDeliveryId = null
                } else {
                    trace.initiative(
                        item.id,
                        if (wasLate) InitiativeTraceKind.DELIVERED_LATE else InitiativeTraceKind.DELIVERED,
                    )
                    if (item.priority == InitiativePriority.P2) {
                        p2DeliveredThisDrive++
                        lastP2DeliveredAtMs = clock()
                        dedupeKeyOf(item)?.let { deliveredByKey[it] = item }
                    }
                    if (item.asksQuestion) {
                        // The unavailable listener consumes questionDeliveryId when the window
                        // was already dropped during delivery; only an open window locks.
                        if (questionDeliveryId == item.id) {
                            openQuestion = true
                            questionInitiativeId = item.id
                        }
                        questionDeliveryId = null
                    }
                }
                true
            }
        }
        return if (canRecord) item else null
    }

    /**
     * Marks P2 muted for the rest of the drive ("Be quiet", Section 4.8.4); P1 reminders still
     * show their card and are spoken only when "Speak reminders while quiet" is on, and a queued
     * message read-out is handled silently (marked played and recorded without speech).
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
        synchronized(lock) {
            val pendingId = questionDeliveryId
            if (pendingId != null) {
                trace.initiative(pendingId, InitiativeTraceKind.DELIVERED, reason = "no_listen")
                questionDeliveryId = null
                questionInitiativeId = null
                openQuestion = false
                return
            }
            val id = questionInitiativeId ?: return
            trace.initiative(id, InitiativeTraceKind.DELIVERED, reason = "no_listen")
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
     * reminders as late so their delivery records `delivered late`, and drops pending message
     * read-outs because AV-16 cleared link content at ignition off; [CarSignalEvent.Arrival]
     * drops pending closing-time items.
     */
    fun onSignalEvent(event: CarSignalEvent) {
        val now = clock()
        synchronized(lock) {
            when (event) {
                is CarSignalEvent.Start -> {
                    p2DeliveredThisDrive = 0
                    lastP2DeliveredAtMs = null
                    beQuiet = false
                    deliveredByKey.clear()
                    retryAfterMs.clear()
                    failureCounts.clear()
                    failurePaused.clear()
                    openQuestion = false
                    questionInitiativeId = null
                    navWasPlaying = false
                    navGuidanceStoppedAtMs = null
                    navHoldStartedAtMs = null
                    navGuidanceFreeAtMs = null
                    navCapCandidateId = null
                    navCapStartedAtMs = null
                }
                is CarSignalEvent.Off -> {
                    pending
                        .filter { it.priority == InitiativePriority.P1 && it.kind == InitiativeKind.REMINDER }
                        .forEach { lateIds += it.id }
                    pending.filter { it.readOut != null }.forEach { item ->
                        dropItemLocked(item, "ignition_off", now)
                    }
                }
                is CarSignalEvent.Arrival -> dropKindLocked(InitiativeKind.CLOSING_TIME, "arrived", now)
                is CarSignalEvent.Park -> Unit
            }
        }
    }

    private fun dropKindLocked(kind: InitiativeKind, reason: String, now: Long) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.kind == kind && item.priority == InitiativePriority.P2) {
                iterator.remove()
                retryAfterMs.remove(item.id)
                flushHeldForLocked(item.id, now)
                trace.initiative(item.id, InitiativeTraceKind.DROPPED, reason = reason)
            }
        }
    }

    private fun rejectReasonLocked(item: Initiative, now: Long): String? {
        if (item.priority == InitiativePriority.P1) return null
        if (!featureEnabled(item.kind)) return "setting_off"
        if (item.expiresAtMs != null && now >= item.expiresAtMs) return "expired"
        if (beQuiet) return "be_quiet"
        if (item.asksQuestion && openQuestion) return "open_question"
        duplicateReasonLocked(item)?.let { return it }
        if (p2DeliveredThisDrive >= maxPerDrive()) return "rate_limited"
        val last = lastP2DeliveredAtMs
        if (last != null && now - last < gapMs()) return "rate_limited"
        return null
    }

    private fun duplicateReasonLocked(item: Initiative): String? {
        val key = dedupeKeyOf(item) ?: return null
        if (pending.any {
                it.id != item.id && it.priority == InitiativePriority.P2 && dedupeKeyOf(it) == key
            }
        ) {
            return "duplicate"
        }
        val previous = deliveredByKey[key] ?: return null
        if (item.kind == InitiativeKind.RUNNING_LATE && item.lateByMs != null && previous.lateByMs != null) {
            val grownBy = item.lateByMs - previous.lateByMs
            if (grownBy >= AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS) return null
        }
        return "duplicate"
    }

    /**
     * Dedupe identity of [item]: its kind plus its explicit, non-blank [Initiative.dedupeKey].
     * Returns null when the item has no usable key, since without an entity key there is nothing
     * to dedupe on.
     */
    private fun dedupeKeyOf(item: Initiative): Pair<InitiativeKind, String>? =
        item.dedupeKey?.takeIf { it.isNotBlank() }?.let { item.kind to it }

    private fun sortPendingLocked() {
        pending.sortWith(Comparator { a, b ->
            val byPriority = a.priority.ordinal.compareTo(b.priority.ordinal)
            if (byPriority != 0) return@Comparator byPriority
            if (a.priority == InitiativePriority.P1) {
                a.createdAtMs.compareTo(b.createdAtMs)
            } else {
                val ea = a.expiresAtMs
                val eb = b.expiresAtMs
                when {
                    ea != null && eb != null && ea != eb -> ea.compareTo(eb)
                    ea != null && eb == null -> -1
                    ea == null && eb != null -> 1
                    else -> a.createdAtMs.compareTo(b.createdAtMs)
                }
            }
        })
    }

    @Suppress("CyclomaticComplexMethod") // one timer refresh per independent hold input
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
        if (inputs.navigationGuidancePlaying) {
            if (navHoldStartedAtMs == null) navHoldStartedAtMs = now
            navGuidanceFreeAtMs = null
        } else if (navHoldStartedAtMs != null) {
            val freeAt = navGuidanceFreeAtMs ?: now.also { navGuidanceFreeAtMs = it }
            if (now - freeAt >= AssistantBudgets.INITIATIVE_NAV_HOLD_MS) {
                navGuidanceFreeAtMs = null
                navHoldStartedAtMs = null
            }
        }
        if (inputs.navigationPromptPlaying) {
            navWasPlaying = true
            navGuidanceStoppedAtMs = null
        } else if (navWasPlaying) {
            navWasPlaying = false
            navGuidanceStoppedAtMs = now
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
        navWasPlaying = false
        navHoldStartedAtMs = null
        navGuidanceFreeAtMs = null
        navGuidanceStoppedAtMs = null
        navCapCandidateId = null
        navCapStartedAtMs = null
        cardVisibleSinceMs = null
        heldCandidateId = null
        holdReason = null
        holdStartedAtMs = null
    }

    @Suppress("CyclomaticComplexMethod") // one ordered check per hold rule of Section 4.8.3
    private fun holdReasonLocked(item: Initiative, inputs: InitiativeHoldInputs, now: Long): String? {
        val voiceHeld = inputs.voiceSessionActive ||
            voiceFreeAtMs?.let { now - it < AssistantBudgets.INITIATIVE_VOICE_HOLD_MS } == true
        if (voiceHeld) return "voice_session"
        val callHeld = inputs.callActive ||
            callFreeAtMs?.let { now - it < AssistantBudgets.INITIATIVE_CALL_HOLD_MS } == true
        if (callHeld) return "call"
        if (item.capNavigationHold) {
            val capStarted = navCapStartedAtMs?.takeIf { navCapCandidateId == item.id }
            if (capStarted == null ||
                now - capStarted < AssistantBudgets.INITIATIVE_NAV_HOLD_CAP_MS
            ) {
                if (navHoldStartedAtMs != null) return "navigation_guidance"
            } else {
                // Past the 20 s cap, wait only for the prompt that is playing now, plus its tail.
                val stoppedAt = navGuidanceStoppedAtMs
                if (inputs.navigationPromptPlaying ||
                    (stoppedAt != null &&
                        now - stoppedAt < AssistantBudgets.INITIATIVE_NAV_PROMPT_TAIL_MS)
                ) {
                    return "navigation_guidance"
                }
            }
        } else if (navHoldStartedAtMs != null) {
            return "navigation_guidance"
        }
        if (item.priority == InitiativePriority.P2) {
            val distance = inputs.maneuverDistanceMeters
            if (distance != null && distance in 0..AssistantBudgets.INITIATIVE_MANEUVER_HOLD_METERS) {
                return "maneuver"
            }
        }
        if (inputs.reverseGear) return "reverse"
        val cardSince = cardVisibleSinceMs
        if (inputs.listOrConfirmationVisible && cardSince != null &&
            now - cardSince < AssistantBudgets.INITIATIVE_CARD_HOLD_CAP_MS
        ) {
            return "list_or_confirmation"
        }
        val car = signals?.current()
        if (car != null && !car.powered && !car.driveReady) return "car_off"
        return null
    }

    private fun putHeldLocked(id: String, reason: String, now: Long) {
        if (heldCandidateId != null && heldCandidateId != id) flushHeldLocked(now)
        if (heldCandidateId == id && holdReason != reason) {
            val started = holdStartedAtMs ?: now
            trace.initiative(
                id,
                InitiativeTraceKind.HELD,
                reason = holdReason,
                heldMs = (now - started).coerceAtLeast(0),
            )
        }
        heldCandidateId = id
        holdReason = reason
        holdStartedAtMs = now
    }

    private fun flushHeldForLocked(id: String, now: Long) {
        if (heldCandidateId == id) flushHeldLocked(now)
    }

    private fun flushHeldLocked(now: Long) {
        val id = heldCandidateId ?: return
        val started = holdStartedAtMs ?: now
        trace.initiative(
            id,
            InitiativeTraceKind.HELD,
            reason = holdReason,
            heldMs = (now - started).coerceAtLeast(0),
        )
        heldCandidateId = null
        holdReason = null
        holdStartedAtMs = null
    }

    companion object {
        /** P2 leave-time expiry (Section 4.8.3). */
        const val LEAVE_TIME_TTL_MS = 5 * 60_000L

        /** P2 running-late expiry. */
        const val RUNNING_LATE_TTL_MS = 3 * 60_000L

        /** P2 break expiry. */
        const val BREAK_TTL_MS = 10 * 60_000L

        /** P2 destination-weather expiry. */
        const val DESTINATION_WEATHER_TTL_MS = 10 * 60_000L

        /** P2 arrival-summary expiry. */
        const val ARRIVAL_SUMMARY_TTL_MS = 60_000L

        /** P2 closing time has no time expiry: it lasts until arrival (Section 4.8.3). */
        const val CLOSING_TIME_UNTIL_ARRIVAL = true

        /** Consecutive failed delivery attempts before P2 drops (`failed`) / P1 pauses until start. */
        const val MAX_DELIVERY_ATTEMPTS = 3

        /**
         * The kind-specific P2 expiry from submission time (Section 4.8.3), or null when the
         * kind expires on arrival instead (closing time) or has no expiry.
         */
        fun defaultExpiryMs(kind: InitiativeKind, now: Long): Long? = when (kind) {
            InitiativeKind.LEAVE_TIME -> now + LEAVE_TIME_TTL_MS
            InitiativeKind.RUNNING_LATE -> now + RUNNING_LATE_TTL_MS
            InitiativeKind.BREAK -> now + BREAK_TTL_MS
            InitiativeKind.DESTINATION_WEATHER -> now + DESTINATION_WEATHER_TTL_MS
            InitiativeKind.ARRIVAL_SUMMARY -> now + ARRIVAL_SUMMARY_TTL_MS
            InitiativeKind.BRIEFING, InitiativeKind.CLOSING_TIME,
            InitiativeKind.REMINDER, InitiativeKind.MESSAGE_READING -> null
        }
    }
}
