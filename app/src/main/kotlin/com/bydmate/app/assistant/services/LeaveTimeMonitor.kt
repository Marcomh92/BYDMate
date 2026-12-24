package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.capabilities.calendar.CalendarTimeParser
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Radius for "already there" and assistant-route coordinate matching (Section 4.9.2). */
private const val MATCH_RADIUS_METERS = 300.0

/** An event starting within this window at car start triggers the leave-at-start alert. */
internal const val LEAVE_START_WINDOW_MS = 90 * 60_000L

/** Running-late considers events that started at most this long ago while they have not ended. */
internal const val RUNNING_LATE_PAST_WINDOW_MS = 4 * 60 * 60_000L

/** Running-late looks at events that start at most this far ahead. */
internal const val RUNNING_LATE_FUTURE_WINDOW_MS = 3 * 60 * 60_000L

/**
 * Longest a pending briefing pauses lead-time and after-leave-by evaluation. The composer can
 * wait for movement indefinitely (`when_moving`), so a parked drive must not stay suppressed.
 */
private const val BRIEFING_PENDING_WINDOW_MS = 30_000L

private const val ATTR_EVENT = "event"

private val WHITESPACE = Regex("\\s+")

/** The navigation facts a monitor compares with an event (Section 4.9.2). */
internal data class NavRouteState(
    val destination: String,
    val etaSeconds: Int,
    val active: Boolean,
)

/**
 * Reads the live navigation view from the tick (when it carries facts) with the hub snapshot as
 * the fallback, so a tick-only or hub-only test and the real feed behave alike.
 */
internal fun navRouteState(
    tick: CarSignalsTick?,
    snapshot: () -> NavGuidanceHub.Snapshot,
): NavRouteState {
    val snap = snapshot()
    val facts = snap.routeFacts
    val tickNav = tick?.nav
    val destination = tickNav?.destination?.takeIf { it.isNotBlank() } ?: facts.destination
    val etaSeconds = tickNav?.etaSeconds?.takeIf { it > 0 }
        ?: facts.remainingTimeSec.takeIf { it > 0 }
        ?: snap.etaSeconds
    val active = tickNav?.guidanceActive == true || snap.active || facts.hasData
    return NavRouteState(destination = destination, etaSeconds = etaSeconds, active = active)
}

/** Strips case and extra whitespace for route-destination matching. */
internal fun normalizePlaceText(text: String?): String =
    text?.trim()?.lowercase(Locale.ROOT)?.replace(WHITESPACE, " ").orEmpty()

/** True when the normalized destination equals the normalized location or one contains the other. */
internal fun placeTextsMatch(destination: String?, location: String?): Boolean {
    val normalizedDestination = normalizePlaceText(destination)
    val normalizedLocation = normalizePlaceText(location)
    if (normalizedDestination.isEmpty() || normalizedLocation.isEmpty()) return false
    if (normalizedDestination == normalizedLocation) return true
    if (normalizedDestination.contains(normalizedLocation)) return true
    return normalizedLocation.contains(normalizedDestination)
}

/**
 * True when the active route already goes to [event] (Section 4.9.2, revision 4):
 * an assistant-started route matches by [NavigationStateStore.Route.sourceRef] or by
 * coordinates within 300 m, and never by text; with no assistant route, a Maps-started
 * route matches by normalized destination text only.
 */
internal fun routeGoesToEvent(
    route: NavigationStateStore.Route?,
    nav: NavRouteState,
    event: Entity.Event,
): Boolean {
    if (route != null) {
        val eventKey = eventInstanceKey(event)
        val sourceRef = route.sourceRef
        if (!sourceRef.isNullOrBlank() && eventKey != null && sourceRef == eventKey) return true
        val destinationLat = route.destinationLat ?: return false
        val destinationLon = route.destinationLon ?: return false
        val eventLat = event.lat ?: return false
        val eventLon = event.lon ?: return false
        return PlaceGeometry.distanceMeters(destinationLat, destinationLon, eventLat, eventLon) <= MATCH_RADIUS_METERS
    }
    return placeTextsMatch(nav.destination, event.location)
}

/** Content-free per-instance event key: `<eventId>@<instanceBeginMs>`, else the local ref. */
internal fun eventKey(event: Entity.Event): String =
    eventInstanceKey(event) ?: event.ref.value

/** Timed, physical events only: never online, all-day, cancelled or reminder items. */
internal fun isTimedPhysicalEvent(event: Entity.Event): Boolean {
    if (event.kind != EventItemKind.EVENT) return false
    if (event.allDay) return false
    if (event.online) return false
    return event.status != EventStatus.CANCELLED
}

/**
 * Snapshot events plus cache-only events for running-late (the snapshot may drop an event once
 * it starts). Snapshot events keep their resolved coordinates, leave-by and contact entities;
 * a cached event already mapped into [store] is reused rather than overwritten.
 */
internal fun loadRunningLateEvents(
    calendarService: CalendarService,
    cache: LinkCalendarCache?,
    settings: AssistantSettings,
    nowMs: Long,
    store: EntityStore,
): List<Entity.Event> {
    val byKey = LinkedHashMap<String, Entity.Event>()
    calendarService.upcoming(nowMs, store).forEach { event -> byKey[eventKey(event)] = event }
    if (cache != null) {
        val visibleCalendars = settings.calendarVisibleIds()
        val existing = store.all().filterIsInstance<Entity.Event>()
        cache.events.value
            .filter { isCacheCandidate(it, visibleCalendars, nowMs) }
            .forEach { phone ->
                val key = "${phone.eventId}@${phone.beginMs}"
                if (key !in byKey) byKey[key] = mapCacheEvent(phone, existing, store, calendarService)
            }
    }
    return byKey.values.sortedBy { it.startMs }
}

private fun isCacheCandidate(
    phone: com.bydmate.app.phonelink.PhoneEvent,
    visibleCalendars: Set<String>,
    nowMs: Long,
): Boolean {
    if (phone.kind != PhoneItemKind.EVENT) return false
    if (phone.allDay || phone.online) return false
    if (phone.status == com.bydmate.app.phonelink.PhoneEventStatus.CANCELLED) return false
    if (phone.selfStatus == PhoneSelfStatus.DECLINED) return false
    if (visibleCalendars.isNotEmpty() && phone.calendarId !in visibleCalendars) return false
    return phone.beginMs in (nowMs - RUNNING_LATE_PAST_WINDOW_MS)..(nowMs + RUNNING_LATE_FUTURE_WINDOW_MS)
}

private fun mapCacheEvent(
    phone: com.bydmate.app.phonelink.PhoneEvent,
    existing: List<Entity.Event>,
    store: EntityStore,
    calendarService: CalendarService,
): Entity.Event {
    val mapped = existing.firstOrNull { it.eventId == phone.eventId && it.instanceBeginMs == phone.beginMs }
    return mapped ?: CalendarEventMapper.map(
        phone = phone,
        calendarName = calendarService.calendarName(phone.calendarId),
        store = store,
        turnId = 0L,
    )
}

/**
 * Leave-time monitor (Section 4.9.2): one at-start alert when a located event starts within
 * 90 minutes and the car is not already there, then a lead-time alert before leave-by and an
 * after-leave-by alert while the car is on. Every alert is submitted as a P2 LEAVE_TIME
 * initiative; the engine owns holds, rate limits, expiry, deduplication and "be quiet".
 *
 * The same candidate evaluation answers [BriefingLeaveStartSource.contribution] so an at-start
 * alert merges into that drive's briefing (Section 4.9.1). Per the composer's seam contract the
 * monitor never speaks at the raw start edge: it delivers the standalone at-start initiative
 * only when [onBriefingSettled] reports that no briefing was accepted for that start. A pending
 * briefing pauses lead/due evaluation for at most [BRIEFING_PENDING_WINDOW_MS], so a parked
 * `when_moving` briefing cannot suppress those alerts indefinitely.
 */
@Suppress("LongParameterList", "TooManyFunctions") // one monitor: signals, calendar, nav and briefing seam
class LeaveTimeMonitor(
    private val settings: AssistantSettings,
    private val initiativeEngine: InitiativeEngine,
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val calendarService: CalendarService,
    private val navStore: NavigationStateStore,
    private val conversationStore: ConversationStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    private val zone: () -> ZoneId = { calendarService.phoneZone() },
    private val navSnapshot: () -> NavGuidanceHub.Snapshot = { NavGuidanceHub.snapshot() },
) : BriefingLeaveStartSource {

    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val attempted = mutableSetOf<String>()
    private var carOn = false
    private var driveEpoch = 0L
    private var activeStartAtMs: Long? = null
    private var lastOffAtMs: Long? = null
    private var startHandledAtMs: Long? = null
    private var briefingPending = false
    private var briefingPendingSinceMs: Long? = null

    @Volatile
    private var knownOff = false

    /**
     * Starts collecting car-signal events and signal-feed ticks once; the feed ticks drive the
     * lead-time and after-leave-by evaluation. Idempotent and non-blocking.
     */
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { signals.events.collect { onSignalEvent(it) } }
        scope.launch { feed.ticks.collect { onTick(it) } }
    }

    /**
     * Handles car start (opens the drive and resets per-drive state), car off (stop car-on
     * evaluation and clear the active start), and ignores park and arrival. The at-start alert
     * is not submitted here: it waits for the briefing seam's settled callback.
     */
    suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> beginDrive(event.atMs)
            is CarSignalEvent.Off -> onCarOff(event.atMs)
            is CarSignalEvent.Park, is CarSignalEvent.Arrival -> Unit
        }
    }

    /**
     * Evaluates the located event whose lead-time or after-leave-by phase has the earliest
     * leave-by while the car is on; each phase of each event is submitted at most once per
     * drive. Evaluation pauses while a briefing is pending, for at most
     * [BRIEFING_PENDING_WINDOW_MS].
     */
    suspend fun onTick(tick: CarSignalsTick) {
        if (!settings.proactiveLeave()) return
        if (!isCarOn()) return
        val now = clock()
        val epoch = synchronized(lock) {
            if (shouldPauseForBriefingLocked(now)) return
            driveEpoch
        }
        val nav = navRouteState(tick, navSnapshot)
        val route = navStore.current()
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val attemptedSnapshot = synchronized(lock) {
            if (epoch != driveEpoch) return
            attempted.toSet()
        }
        val candidate = pickTickCandidate(
            events = calendarService.upcoming(now, evaluationStore),
            route = route,
            nav = nav,
            nowMs = now,
            attempted = attemptedSnapshot,
        ) ?: return
        val event = candidate.first
        val phase = candidate.second
        val key = eventKey(event)
        val attemptKey = "${phase.name}:$key"
        synchronized(lock) {
            if (epoch != driveEpoch) return
            if (!attempted.add(attemptKey)) return
        }
        val conversation = conversationStore.acquire(markActivity = false)
        val conversationEvent = findConversationEvent(conversation.entityStore, now, key)
        if (conversationEvent == null) {
            synchronized(lock) { attempted.remove(attemptKey) }
            return
        }
        val initiative = buildLeadOrDueInitiative(conversationEvent, key, phase, now)
        val accepted = initiativeEngine.submit(initiative)
        if (!accepted) {
            // The engine rejected it (duplicate, rate limit, hold or setting off): keep the
            // attempt consumed so the one-second tick cannot spam the same phase.
            return
        }
        if (epoch != synchronized(lock) { driveEpoch }) {
            // Car switched off while this tick evaluated; the engine drops P2 on its own and
            // the cancellation below prevents a stale item from surviving into the next drive.
            initiativeEngine.cancel(initiative.id, "drive_ended")
        }
    }

    /**
     * Supplies the leave-at-start line to the drive-start briefing (Section 4.9.1) when a
     * candidate exists; the composer then owns the merged start line. A later
     * [onBriefingSettled] with `accepted = false` still delivers the standalone alert.
     * [nowMs] is the composer's clock; its provider should use the same phone-aligned clock as
     * this monitor's own comparisons.
     */
    override suspend fun contribution(nowMs: Long, entities: EntityStore): BriefingLeaveStart? {
        if (!settings.proactiveLeave()) return null
        val event = findStartCandidate(nowMs, entities) ?: return null
        return buildBriefingContribution(event)
    }

    private fun shouldPauseForBriefingLocked(nowMs: Long): Boolean {
        if (!briefingPending) return false
        val since = briefingPendingSinceMs
        if (since != null && nowMs - since in 0L until BRIEFING_PENDING_WINDOW_MS) return true
        briefingPending = false
        briefingPendingSinceMs = null
        return false
    }

    private fun pickTickCandidate(
        events: List<Entity.Event>,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        nowMs: Long,
        attempted: Set<String>,
    ): Pair<Entity.Event, Phase>? = events.asSequence()
        .filter { isTimedPhysicalEvent(it) }
        .filter { it.startMs > nowMs && it.leaveByMs != null }
        .filter { !routeGoesToEvent(route, nav, it) }
        .mapNotNull { event ->
            val phase = phaseOf(event, nowMs) ?: return@mapNotNull null
            val attemptKey = "${phase.name}:${eventKey(event)}"
            if (attemptKey in attempted) null else event to phase
        }
        .minByOrNull { it.first.leaveByMs ?: Long.MAX_VALUE }

    /** Registers the start whose briefing handling began; callbacks from an older start are ignored. */
    override fun onBriefingPending(startAtMs: Long) {
        beginDrive(startAtMs)
        val nowMs = clock()
        synchronized(lock) {
            if (activeStartAtMs == startAtMs && carOn) {
                briefingPending = true
                briefingPendingSinceMs = nowMs
            }
        }
    }

    /**
     * Reports whether the briefing for [startAtMs] was accepted. An accepted briefing owns the
     * merged start line; otherwise the standalone at-start initiative is submitted once for the
     * still-active start.
     */
    override fun onBriefingSettled(startAtMs: Long, accepted: Boolean) {
        synchronized(lock) {
            if (activeStartAtMs == startAtMs) {
                briefingPending = false
                briefingPendingSinceMs = null
            }
        }
        if (accepted) return
        beginDrive(startAtMs)
        val active = synchronized(lock) { activeStartAtMs == startAtMs && carOn }
        if (!active) return
        deliverStandaloneStart(startAtMs)
    }

    private fun beginDrive(startAtMs: Long) {
        synchronized(lock) {
            val offAt = lastOffAtMs
            if (offAt != null && startAtMs <= offAt) return
            val active = activeStartAtMs
            if (active != null && startAtMs <= active) return
            activeStartAtMs = startAtMs
            attempted.clear()
            carOn = true
            knownOff = false
            briefingPending = false
            briefingPendingSinceMs = null
            driveEpoch += 1
            startHandledAtMs = null
        }
    }

    private fun onCarOff(atMs: Long) {
        synchronized(lock) {
            lastOffAtMs = maxOf(lastOffAtMs ?: Long.MIN_VALUE, atMs)
            activeStartAtMs = null
            carOn = false
            knownOff = true
            briefingPending = false
            briefingPendingSinceMs = null
            driveEpoch += 1
        }
    }

    private fun deliverStandaloneStart(startAtMs: Long) {
        val claimed = synchronized(lock) {
            if (activeStartAtMs != startAtMs || !carOn || startHandledAtMs == startAtMs) {
                false
            } else {
                startHandledAtMs = startAtMs
                true
            }
        }
        if (!claimed || !settings.proactiveLeave()) return
        val now = clock()
        val epoch = synchronized(lock) { driveEpoch }
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val candidate = findStartCandidate(now, evaluationStore) ?: return
        val key = eventKey(candidate)
        val conversation = conversationStore.acquire(markActivity = false)
        val event = findConversationEvent(conversation.entityStore, now, key) ?: return
        val initiative = buildStartInitiative(event, key, now)
        if (epoch != synchronized(lock) { driveEpoch } || !synchronized(lock) { carOn }) return
        val accepted = initiativeEngine.submit(initiative)
        if (!accepted) return
        if (epoch != synchronized(lock) { driveEpoch }) {
            initiativeEngine.cancel(initiative.id, "drive_ended")
        }
    }

    private fun isCarOn(): Boolean {
        if (knownOff) return false
        val current = signals.current()
        return carOn || current.driveReady || current.powered
    }

    private fun phaseOf(event: Entity.Event, now: Long): Phase? {
        val leaveByMs = event.leaveByMs ?: return null
        if (now >= leaveByMs) return Phase.DUE
        val leadMinutes = settings.proactiveLeaveLeadMin().coerceAtLeast(0)
        val leadAtMs = leaveByMs - leadMinutes * 60_000L
        return if (now >= leadAtMs) Phase.LEAD else null
    }

    private fun findStartCandidate(nowMs: Long, store: EntityStore): Entity.Event? {
        val nav = navRouteState(tick = null, snapshot = navSnapshot)
        val route = navStore.current()
        val location = currentCarLocation()
        return calendarService.upcoming(nowMs, store)
            .asSequence()
            .filter { isTimedPhysicalEvent(it) }
            .filter { it.startMs > nowMs && it.startMs - nowMs <= LEAVE_START_WINDOW_MS }
            .filter { (it.travelMin ?: 0) > 0 }
            .filter { !routeGoesToEvent(route, nav, it) }
            .filter { !isCarAtEvent(location, it) }
            .sortedBy { it.startMs }
            .firstOrNull()
    }

    private fun currentCarLocation() =
        signals.current().location ?: feed.latestLocation() ?: feed.latest.value?.location

    private fun isCarAtEvent(location: CarLocation?, event: Entity.Event): Boolean {
        val carLat = location?.latitude ?: return false
        val carLon = location.longitude
        val eventLat = event.lat ?: return false
        val eventLon = event.lon ?: return false
        return PlaceGeometry.distanceMeters(carLat, carLon, eventLat, eventLon) <= MATCH_RADIUS_METERS
    }

    private fun findConversationEvent(store: EntityStore, nowMs: Long, key: String): Entity.Event? =
        calendarService.upcoming(nowMs, store).firstOrNull { eventKey(it) == key }

    private fun buildStartInitiative(event: Entity.Event, key: String, nowMs: Long): Initiative {
        val time = formatEventStart(event)
        val travelMinutes = event.travelMin ?: 0
        val language = settings.voiceLanguage()
        val spoken = phrases.leaveAway(language, event.title, time, travelMinutes)
        val triggerText = "${event.ref.value} ${event.title} at $time is $travelMinutes minutes away; navigate?"
        return Initiative(
            id = "leave-start-$key-$nowMs",
            kind = InitiativeKind.LEAVE_TIME,
            text = spoken,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            createdAtMs = nowMs,
            // Per phase so the lead/due stage after an at-start alert is not a §4.8.4 repeat;
            // the local attempted set still allows one start submission per drive.
            dedupeKey = "start:$key",
        )
    }

    private fun buildLeadOrDueInitiative(
        event: Entity.Event,
        key: String,
        phase: Phase,
        nowMs: Long,
    ): Initiative {
        val time = formatEventStart(event)
        val language = settings.voiceLanguage()
        val leadMinutes = settings.proactiveLeaveLeadMin().coerceAtLeast(0)
        val spoken: String
        val triggerText: String
        when (phase) {
            Phase.LEAD -> {
                spoken = phrases.leaveInMinutes(language, event.title, time, leadMinutes)
                triggerText = "Leave in $leadMinutes minutes for ${event.ref.value} ${event.title} at $time; " +
                    "not navigating there."
            }
            Phase.DUE -> {
                spoken = phrases.timeToLeave(language, event.title)
                triggerText = "Time to leave for ${event.ref.value} ${event.title} at $time; not navigating there."
            }
        }
        return Initiative(
            id = "leave-${phase.name.lowercase(Locale.ROOT)}-$key-$nowMs",
            kind = InitiativeKind.LEAVE_TIME,
            text = spoken,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            createdAtMs = nowMs,
            // §4.8.4 dedupe is per kind + entity; §4.9.2's lead and after-leave-by stages are
            // distinct phases of that entity, so the key is phase-scoped rather than bare $key.
            dedupeKey = "${phase.name.lowercase(Locale.ROOT)}:$key",
        )
    }

    private fun buildBriefingContribution(event: Entity.Event): BriefingLeaveStart {
        val time = formatEventStart(event)
        val travelMinutes = event.travelMin ?: 0
        val language = settings.voiceLanguage()
        val spoken = phrases.leaveAway(language, event.title, time, travelMinutes)
        val isInvitation = event.isThirdParty || !event.isOwnEvent
        if (!isInvitation) {
            return BriefingLeaveStart(
                triggerLine = "leave: ${event.ref.value} ${event.title} at $time, $travelMinutes min away",
                spoken = spoken,
                eventRef = event.ref,
            )
        }
        val triggerLine = "leave: ${event.ref.value} $time, $travelMinutes min away"
        val untrusted = buildList {
            val safeTitle = sanitizeBlockText(event.title)
            val safePlace = sanitizeBlockText(event.location)
            if (safeTitle.isNotEmpty()) add("title: \"$safeTitle\"")
            if (!event.online && safePlace.isNotEmpty()) add("place: \"$safePlace\"")
        }
        val blocks = if (untrusted.isEmpty()) {
            emptyList()
        } else {
            listOf("${event.ref.value} ${untrusted.joinToString("; ")}")
        }
        return BriefingLeaveStart(
            triggerLine = triggerLine,
            spoken = spoken,
            eventRef = event.ref,
            untrustedBlocks = blocks,
        )
    }

    private fun sanitizeBlockText(text: String?): String =
        text.orEmpty()
            .replace("\"", "'")
            .replace("<", "(")
            .replace(">", ")")
            .trim()

    private fun formatEventStart(event: Entity.Event): String =
        CalendarTimeParser.formatClock(event.startMs, zone())

    private enum class Phase { LEAD, DUE }
}
