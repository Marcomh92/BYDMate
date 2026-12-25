package com.bydmate.app.assistant.services

import android.content.SharedPreferences
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.CalendarTimeParser
import com.bydmate.app.assistant.capabilities.calendar.effectiveVisibleCalendarIds
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.entities.ProjectedEvent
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
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import com.bydmate.app.voice.proactiveWords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/** Radius for "already there" and assistant-route coordinate matching (Section 4.9.2). */
private const val MATCH_RADIUS_METERS = 300.0

/** An event starting within this window at car start triggers the leave-at-start alert. */
internal const val LEAVE_START_WINDOW_MS = 90 * 60_000L

/** Running-late considers events that started at most this long ago while they have not ended. */
internal const val RUNNING_LATE_PAST_WINDOW_MS = 4 * 60 * 60_000L

/** Running-late looks at events that start at most this far ahead. */
internal const val RUNNING_LATE_FUTURE_WINDOW_MS = 3 * 60 * 60_000L

/** Longest the drive-start briefing and the at-start check wait for the phone's data (D-14). */
internal const val BRIEFING_PHONE_WAIT_MS = 60_000L

/** Longest the drive-start briefing waits for leave times once the calendar data is readable. */
internal const val BRIEFING_LEAVE_TIMES_WAIT_MS = 20_000L

/**
 * Longest a pending briefing pauses lead-time and after-leave-by evaluation: the phone wait plus
 * voice readiness, composing and the briefing's own lifetime in the queue. The composer can wait
 * for movement indefinitely (`when_moving`), so a parked drive must not stay suppressed.
 */
private const val BRIEFING_PENDING_WINDOW_MS = BRIEFING_PHONE_WAIT_MS + 150_000L

/** How long the at-start check waits for travel times that follow the calendar data. */
private const val TRAVEL_WAIT_MS = 2 * 60_000L

/** A lead alert whose stated minutes are off by more than this is not spoken. */
private const val LEAD_DRIFT_MINUTES = 1

private const val ATTR_EVENT = "event"

/** A car first seen this close to the event counts as already on its way there. */
private const val CLOSING_IN_NEAR_METERS = 500.0

/** Window over which the distance to the event must shrink to count as heading there. */
private const val TREND_MIN_AGE_MS = 60_000L
private const val TREND_MAX_AGE_MS = 120_000L
private const val TREND_MIN_GAIN_METERS = 200.0

/** Once heading there: a detour this far out, or no progress for this long, ends it. */
private const val DETOUR_TOLERANCE_METERS = 800.0
private const val PROGRESS_METERS = 50.0
private const val STALLED_AFTER_MS = 5 * 60_000L

private const val MINUTE_MS = 60_000L
private const val START_ALERT_PREFIX = "leave:START:"
private const val LEAVE_ALERT_PREFIX = "leave:"
private const val ALERT_LEDGER_KEY = "alert_keys"
private const val ALERT_LEDGER_MAX_ENTRIES = 64

private val WHITESPACE = Regex("\\s+")

/** The navigation facts a monitor compares with an event (Section 4.9.2). */
internal data class NavRouteState(
    val destination: String,
    val etaSeconds: Int,
    val active: Boolean,
    /** Remaining route distance in metres; 0 when unknown. */
    val remainingMeters: Int = 0,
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
    val remainingMeters = tickNav?.totalDistanceMeters?.takeIf { it > 0 }
        ?: facts.remainingDistanceMeters.takeIf { it > 0 }
        ?: snap.totalDistMeters
    return NavRouteState(
        destination = destination,
        etaSeconds = etaSeconds,
        active = active,
        remainingMeters = remainingMeters,
    )
}

/**
 * False while the hub's arrival time was last reported before [route] started, so it still
 * belongs to the route that was replaced. True without an assistant route.
 */
internal fun isEtaOfRoute(route: NavigationStateStore.Route?, snapshot: NavGuidanceHub.Snapshot): Boolean {
    if (route == null) return true
    val reportedAtMs = if (snapshot.routeFacts.remainingTimeSec > 0) {
        snapshot.routeFacts.updatedAtMs
    } else {
        snapshot.lastUpdateMs
    }
    return reportedAtMs <= 0L || reportedAtMs >= route.startedAtMs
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
@Suppress("LongParameterList") // calendar, cache, settings, clock, entity store and policy flag are distinct inputs
internal fun loadRunningLateEvents(
    calendarService: CalendarService,
    cache: LinkCalendarCache?,
    settings: AssistantSettings,
    nowMs: Long,
    store: EntityStore,
    allowed: Boolean = true,
): List<Entity.Event> {
    if (!allowed) return emptyList()
    val byKey = LinkedHashMap<String, Entity.Event>()
    calendarService.upcoming(nowMs, store).forEach { event -> byKey[eventKey(event)] = event }
    if (cache != null) {
        val visibleCalendars = effectiveVisibleCalendarIds(settings.calendarVisibleIds(), cache.calendars.value)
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
    if (phone.allDay || CalendarLeaveByResolver.isOnline(phone.location, phone.online)) return false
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
 * only when [onBriefingSettled] reports that no briefing was spoken for that start, or once the
 * data the briefing lacked arrives; when the phone is paired, the at-start check runs when the
 * first calendar data of the drive arrives, even later (D-14), and waits up to two minutes for
 * travel times still being computed, also after a spoken briefing that left the start open. An
 * alert the engine drops unspoken is released and composed again while it still applies. A pending briefing pauses lead/due evaluation for at most
 * [BRIEFING_PENDING_WINDOW_MS], so a parked `when_moving` briefing cannot suppress those alerts
 * indefinitely.
 *
 * Alerts are suppressed when the car is already at the event or has been getting closer to it
 * over the last one to two minutes (PRO-03), or when the calendar switch is off (D-1), checked
 * again by each initiative's `isStillValid` guard just before speaking. Lead alerts speak the
 * real minutes left (PRO-13); one held until that number is wrong is dropped and composed again.
 * Every alert carries a Navigate card (PRO-15), and [ProactiveAlertLedger] prevents repeating an
 * alert after an app restart mid-drive by storing only a hash of the content-free alert key.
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
    /**
     * Off-switch policy (D-1): with the calendar off the monitor neither alerts nor contributes
     * a leave line. Null treats calendar as allowed for direct test calls; Hilt injects it.
     */
    private val phoneContent: PhoneContentAccess? = null,
    /** D-14 phone-refresh readiness; null keeps direct tests immediate. */
    private val phoneData: PhoneDataReadiness? = null,
    /** Persists only hashes of alerts already given on this drive (unconfirmed requirement). */
    private val alertLedger: ProactiveAlertLedger = ProactiveAlertLedger(),
    /** Card button texts, read per alert so an app language change applies without a restart. */
    private val cardText: () -> BriefingCardStrings = { BriefingCardStrings() },
    /** Monotonic time of the briefing pause and the travel wait. */
    private val elapsedClock: () -> Long = clock,
) : BriefingLeaveStartSource {

    /** Heading-there state of one event, judged from its distance trend. */
    private class Approach {
        val trend = DistanceTrend()
        var isApproaching = false
        var closestMeters = 0.0
        var progressAtElapsedMs = 0L
    }

    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val attempted = mutableSetOf<String>()
    private val approaches = mutableMapOf<String, Approach>()
    private var contributedEvent: Entity.Event? = null
    private var travelWaitSinceElapsedMs: Long? = null
    private var carOn = false
    private var driveEpoch = 0L
    private var activeStartAtMs: Long? = null
    /** Stamp of the last start seen in [onSignalEvent], whose later offs arrive in order. */
    private var signalStartAtMs: Long? = null
    private var lastOffAtMs: Long? = null
    private var startHandledAtMs: Long? = null
    private var briefingPending = false
    private var briefingPendingSinceElapsedMs: Long? = null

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
        phoneData?.let { readiness ->
            scope.launch {
                readiness.calendarUpdatedAtMs.collect { updatedAtMs ->
                    if (updatedAtMs != null && updatedAtMs > 0L) onPhoneDataAvailable()
                }
            }
        }
    }

    /**
     * Handles car start (opens the drive and resets per-drive state), car off (stop car-on
     * evaluation and clear the active start), and ignores park and arrival. The at-start alert
     * is not submitted here: it waits for the briefing seam's settled callback.
     */
    suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> {
                synchronized(lock) { signalStartAtMs = event.atMs }
                beginDrive(event.atMs)
            }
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
        if (!settings.proactiveLeave() || !allowsCalendar()) return
        if (!isCarOn()) return
        retryStartAwaitingTravel()
        val now = clock()
        val epoch = synchronized(lock) {
            if (shouldPauseForBriefingLocked()) return
            driveEpoch
        }
        val nav = navRouteState(tick, navSnapshot)
        val route = navStore.current()
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val events = calendarService.upcoming(now, evaluationStore)
        val location = currentCarLocation()
        updateClosingIn(events, location, tick.measuredAtElapsedMs)
        val (attemptedSnapshot, closingInSnapshot) = synchronized(lock) {
            if (epoch != driveEpoch) return
            attempted.toSet() to approaches.filterValues { it.isApproaching }.keys.toSet()
        }
        val candidate = pickTickCandidate(
            events = events,
            route = route,
            nav = nav,
            nowMs = now,
            attempted = attemptedSnapshot,
            closingIn = closingInSnapshot,
            location = location,
        ) ?: return
        val event = candidate.first
        val phase = candidate.second
        val key = eventKey(event)
        val attemptKey = "${phase.name}:$key"
        val alertKey = "$LEAVE_ALERT_PREFIX${phase.name}:$key"
        synchronized(lock) {
            if (epoch != driveEpoch) return
            if (!attempted.add(attemptKey)) return
        }
        if (alertLedger.wasAlerted(alertKey)) return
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
        alertLedger.markAlerted(alertKey)
        if (epoch != synchronized(lock) { driveEpoch }) {
            // Car switched off while this tick evaluated; the engine drops P2 on its own and
            // the cancellation below prevents a stale item from surviving into the next drive.
            initiativeEngine.cancel(initiative.id, "drive_ended")
        }
    }

    /**
     * Supplies the leave-at-start line to the drive-start briefing (Section 4.9.1) when a
     * candidate exists that no leave alert of this drive announced yet and no earlier event is
     * still waiting for its travel time; the composer then owns the merged start line. A later [onBriefingSettled] with `accepted = false` still delivers
     * the standalone alert. [nowMs] is the composer's clock; its provider should use the same
     * phone-aligned clock as this monitor's own comparisons.
     */
    override suspend fun contribution(nowMs: Long, entities: EntityStore): BriefingLeaveStart? {
        if (!settings.proactiveLeave() || !allowsCalendar()) return null
        if (isStartHandled()) return null
        val event = findStartCandidate(nowMs, entities)
            ?.takeUnless { isAlreadyAnnounced(eventKey(it)) }
            ?.takeUnless { hasPendingTravel(nowMs, entities, beforeStartMs = it.startMs) }
        synchronized(lock) {
            if (activeStartAtMs != null) contributedEvent = event
        }
        return event?.let(::buildBriefingContribution)
    }

    private fun isStartHandled(): Boolean = synchronized(lock) {
        activeStartAtMs != null && startHandledAtMs == activeStartAtMs
    }

    /** True when a lead, due or at-start alert of this drive already named the event [key]. */
    private fun isAlreadyAnnounced(key: String): Boolean =
        alertLedger.wasAlerted("$START_ALERT_PREFIX$key") ||
            Phase.values().any { alertLedger.wasAlerted("$LEAVE_ALERT_PREFIX${it.name}:$key") }

    private fun shouldPauseForBriefingLocked(): Boolean {
        if (!briefingPending) return false
        val since = briefingPendingSinceElapsedMs
        if (since != null && elapsedClock() - since in 0L until BRIEFING_PENDING_WINDOW_MS) return true
        briefingPending = false
        briefingPendingSinceElapsedMs = null
        return false
    }

    private fun pickTickCandidate(
        events: List<Entity.Event>,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        nowMs: Long,
        attempted: Set<String>,
        closingIn: Set<String>,
        location: CarLocation?,
    ): Pair<Entity.Event, Phase>? = events.asSequence()
        .filter { isTimedPhysicalEvent(it) }
        .filter { it.startMs > nowMs && it.leaveByMs != null }
        .filter { !routeGoesToEvent(route, nav, it) }
        .filter { !isCarAtEvent(location, it) }
        .filter { eventKey(it) !in closingIn }
        .mapNotNull { event ->
            val phase = phaseOf(event, nowMs) ?: return@mapNotNull null
            val attemptKey = "${phase.name}:${eventKey(event)}"
            if (attemptKey in attempted) null else event to phase
        }
        .minByOrNull { it.first.leaveByMs ?: Long.MAX_VALUE }

    /** Registers the start whose briefing handling began; callbacks from an older start are ignored. */
    override fun onBriefingPending(startAtMs: Long) {
        beginDrive(startAtMs)
        val elapsedMs = elapsedClock()
        synchronized(lock) {
            if (activeStartAtMs == startAtMs && carOn) {
                briefingPending = true
                briefingPendingSinceElapsedMs = elapsedMs
            }
        }
    }

    /**
     * Reports whether the briefing for [startAtMs] was spoken. A spoken briefing owns the merged
     * start line, which then also covers a lead or due phase already reached. A briefing that
     * left the line out, or spoke of an event while an earlier one still lacks its travel time,
     * keeps the start open, as does one that was not spoken: the standalone at-start check runs.
     */
    override fun onBriefingSettled(startAtMs: Long, accepted: Boolean) {
        val spokenEvent = synchronized(lock) {
            if (activeStartAtMs != startAtMs) return@synchronized null
            briefingPending = false
            briefingPendingSinceElapsedMs = null
            contributedEvent.takeIf { accepted }
        }
        spokenEvent?.let(::markSpokenInBriefing)
        if (!accepted) beginDrive(startAtMs)
        if (spokenEvent != null && !hasPendingTravelBefore(spokenEvent)) {
            markStartHandled(startAtMs)
            return
        }
        deliverStandaloneStart(startAtMs)
    }

    private fun hasPendingTravelBefore(event: Entity.Event): Boolean {
        val store = conversationStore.current()?.entityStore ?: EntityStore()
        return hasPendingTravel(clock(), store, beforeStartMs = event.startMs)
    }

    private fun markSpokenInBriefing(event: Entity.Event) {
        val key = eventKey(event)
        alertLedger.markAlerted("$START_ALERT_PREFIX$key")
        val phase = phaseOf(event, clock()) ?: return
        synchronized(lock) { attempted.add("${phase.name}:$key") }
        alertLedger.markAlerted("$LEAVE_ALERT_PREFIX${phase.name}:$key")
    }

    /** Runs the at-start check again while it waits for travel times; gives up after [TRAVEL_WAIT_MS]. */
    private fun retryStartAwaitingTravel() {
        val (startAtMs, waitingSinceMs) = synchronized(lock) {
            val active = activeStartAtMs
            val since = travelWaitSinceElapsedMs
            if (active == null || since == null || briefingPending) return
            active to since
        }
        val isTravelWaitOver = elapsedClock() - waitingSinceMs >= TRAVEL_WAIT_MS
        deliverStandaloneStart(startAtMs, isTravelWaitOver)
        if (!isTravelWaitOver) return
        markStartHandled(startAtMs)
        synchronized(lock) { travelWaitSinceElapsedMs = null }
    }

    /**
     * True while an event that could need the at-start alert, and starts before [beforeStartMs],
     * still lacks its travel time.
     */
    private fun hasPendingTravel(nowMs: Long, store: EntityStore, beforeStartMs: Long): Boolean =
        calendarService.upcoming(nowMs, store).any { event ->
            isTimedPhysicalEvent(event) && event.startMs < beforeStartMs &&
                event.startMs > nowMs && event.startMs - nowMs <= LEAVE_START_WINDOW_MS &&
                event.travelMin == null &&
                (event.lat != null || !event.location.isNullOrBlank())
        }

    /** D-14: runs the at-start leave check once the first calendar data of the drive arrives. */
    private suspend fun onPhoneDataAvailable() {
        val startAtMs = synchronized(lock) {
            val active = activeStartAtMs
            val waiting = active != null && carOn && startHandledAtMs != active
            if (waiting && !briefingPending) active else null
        } ?: return
        deliverStandaloneStart(startAtMs)
    }

    private fun beginDrive(startAtMs: Long) {
        synchronized(lock) {
            val offAt = lastOffAtMs
            // An off and a start can share a stamp: a sleep gap is reported as off then on.
            if (offAt != null && startAtMs < offAt) return
            val active = activeStartAtMs
            if (active != null && startAtMs <= active) return
            activeStartAtMs = startAtMs
            attempted.clear()
            approaches.clear()
            contributedEvent = null
            travelWaitSinceElapsedMs = null
            alertLedger.clearDrive(startAtMs)
            carOn = true
            knownOff = false
            briefingPending = false
            briefingPendingSinceElapsedMs = null
            driveEpoch += 1
            startHandledAtMs = null
        }
    }

    private fun onCarOff(atMs: Long) {
        synchronized(lock) {
            val active = activeStartAtMs
            if (active != null && isOffOfEarlierDriveLocked(atMs, active)) {
                lastOffAtMs = maxOf(lastOffAtMs ?: Long.MIN_VALUE, atMs)
                return
            }
            lastOffAtMs = atMs
            activeStartAtMs = null
            carOn = false
            knownOff = true
            briefingPending = false
            briefingPendingSinceElapsedMs = null
            driveEpoch += 1
        }
    }

    /**
     * True when an off at [atMs] does not end the drive started at [activeStart]. The off of a
     * sleep gap may be seen after the start sharing its stamp. Once that start was seen on the
     * signal flow, any other off follows it, even one stamped earlier after the car clock stepped
     * back; a drive opened by the briefing alone can still receive the previous drive's off.
     */
    private fun isOffOfEarlierDriveLocked(atMs: Long, activeStart: Long): Boolean =
        if (signalStartAtMs == activeStart) atMs == activeStart else atMs <= activeStart

    /**
     * Submits the at-start alert of a still open start. While an event that would come first
     * lacks its travel time the start stays open, unless [isTravelWaitOver].
     */
    private fun deliverStandaloneStart(startAtMs: Long, isTravelWaitOver: Boolean = false) {
        if (!startStillOpen(startAtMs)) return
        if (!settings.proactiveLeave() || !allowsCalendar()) {
            markStartHandled(startAtMs)
            return
        }
        val now = clock()
        val epoch = synchronized(lock) { driveEpoch }
        val key = pickStartKey(startAtMs, now, isTravelWaitOver) ?: return
        val conversation = conversationStore.acquire(markActivity = false)
        val event = findConversationEvent(conversation.entityStore, now, key) ?: return
        submitStartAlert(startAtMs, epoch, event, now)
    }

    /**
     * The event the at-start alert is about, or null when there is none to give now; the start is
     * then marked handled, unless calendar data or travel times are still to come.
     */
    private fun pickStartKey(startAtMs: Long, now: Long, isTravelWaitOver: Boolean): String? {
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val candidate = findStartCandidate(now, evaluationStore)
        // D-14: without calendar data yet, the first refresh runs this check again.
        if (candidate == null && !hasCalendarData()) return null
        val beforeStartMs = candidate?.startMs ?: Long.MAX_VALUE
        if (!isTravelWaitOver && hasPendingTravel(now, evaluationStore, beforeStartMs)) {
            awaitTravelTimes()
            return null
        }
        val key = candidate?.let(::eventKey)
        if (key == null || isAlreadyAnnounced(key)) {
            markStartHandled(startAtMs)
            return null
        }
        return key
    }

    private fun submitStartAlert(startAtMs: Long, epoch: Long, event: Entity.Event, now: Long) {
        val key = eventKey(event)
        // Resolve and build before claiming the start, so a first refresh whose event cannot be
        // resolved yet leaves the start open for the next refresh instead of consuming it.
        val alertKey = "$START_ALERT_PREFIX$key"
        val initiative = buildStartInitiative(event, key, now)
            .copy(onDropped = { reopenStart(startAtMs, alertKey) })
        if (!claimStart(startAtMs)) return
        if (!isDriveCurrent(epoch)) return
        val accepted = initiativeEngine.submit(initiative)
        if (!accepted) return
        alertLedger.markAlerted(alertKey)
        if (!isSameDrive(epoch)) {
            initiativeEngine.cancel(initiative.id, "drive_ended")
        }
    }

    private fun awaitTravelTimes() {
        val elapsedMs = elapsedClock()
        synchronized(lock) { if (travelWaitSinceElapsedMs == null) travelWaitSinceElapsedMs = elapsedMs }
    }

    /** Opens the start again for an at-start alert that was dropped unspoken; the ticks retry it. */
    private fun reopenStart(startAtMs: Long, alertKey: String) {
        alertLedger.forget(alertKey)
        val elapsedMs = elapsedClock()
        synchronized(lock) {
            if (activeStartAtMs != startAtMs || startHandledAtMs != startAtMs) return
            startHandledAtMs = null
            travelWaitSinceElapsedMs = elapsedMs
        }
    }

    private fun releasePhase(phase: Phase, key: String) {
        synchronized(lock) { attempted.remove("${phase.name}:$key") }
        alertLedger.forget("$LEAVE_ALERT_PREFIX${phase.name}:$key")
    }

    private fun startStillOpen(startAtMs: Long): Boolean = synchronized(lock) {
        activeStartAtMs == startAtMs && carOn && startHandledAtMs != startAtMs
    }

    /** Claims [startAtMs] as handled when the same drive is still active; false leaves it for a later refresh. */
    private fun claimStart(startAtMs: Long): Boolean = synchronized(lock) {
        if (activeStartAtMs != startAtMs || !carOn || startHandledAtMs == startAtMs) {
            false
        } else {
            startHandledAtMs = startAtMs
            travelWaitSinceElapsedMs = null
            true
        }
    }

    private fun isSameDrive(epoch: Long): Boolean = epoch == synchronized(lock) { driveEpoch }

    private fun isDriveCurrent(epoch: Long): Boolean = isSameDrive(epoch) && synchronized(lock) { carOn }

    private fun markStartHandled(startAtMs: Long) {
        synchronized(lock) {
            if (activeStartAtMs == startAtMs && carOn) startHandledAtMs = startAtMs
        }
    }

    /** True when calendar data is available or no phone refresh is being waited for (D-14). */
    private fun hasCalendarData(): Boolean {
        if (!allowsCalendar()) return true
        val readiness = phoneData ?: return true
        return !readiness.isPaired() || readiness.hasCalendarData()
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
        if (!allowsCalendar()) return null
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
            .filter { !isClosingIn(it) }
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

    private fun distanceToEvent(location: CarLocation?, event: Entity.Event): Double? {
        val carLat = location?.latitude ?: return null
        val carLon = location.longitude
        val eventLat = event.lat ?: return null
        val eventLon = event.lon ?: return null
        return PlaceGeometry.distanceMeters(carLat, carLon, eventLat, eventLon)
    }

    /** Records each event's distance on this tick and updates whether the car is heading there. */
    private fun updateClosingIn(events: List<Entity.Event>, location: CarLocation?, elapsedMs: Long) {
        if (location == null) return
        synchronized(lock) {
            for (event in events) {
                val distance = distanceToEvent(location, event) ?: continue
                val isFirstSighting = eventKey(event) !in approaches
                val approach = approaches.getOrPut(eventKey(event)) { Approach() }
                updateApproach(approach, distance, elapsedMs, isFirstSighting)
            }
        }
    }

    /**
     * Heading there starts when the distance shrank over the trend window (or the car is first
     * seen very near), and survives a traffic light or a short detour.
     */
    private fun updateApproach(approach: Approach, meters: Double, elapsedMs: Long, isFirstSighting: Boolean) {
        val gained = approach.trend.gainedMeters(elapsedMs, meters, TREND_MIN_AGE_MS, TREND_MAX_AGE_MS)
        if (!approach.isApproaching) {
            val hasClosedIn = gained != null && gained >= TREND_MIN_GAIN_METERS
            if (hasClosedIn || (isFirstSighting && meters <= CLOSING_IN_NEAR_METERS)) {
                approach.isApproaching = true
                approach.closestMeters = meters
                approach.progressAtElapsedMs = elapsedMs
            }
            return
        }
        if (meters <= approach.closestMeters - PROGRESS_METERS) {
            approach.closestMeters = meters
            approach.progressAtElapsedMs = elapsedMs
        }
        val hasTurnedAway = meters > approach.closestMeters + DETOUR_TOLERANCE_METERS
        if (hasTurnedAway || elapsedMs - approach.progressAtElapsedMs > STALLED_AFTER_MS) {
            approach.isApproaching = false
        }
    }

    private fun isClosingIn(event: Entity.Event): Boolean =
        synchronized(lock) { approaches[eventKey(event)]?.isApproaching == true }

    /** Location/route state re-checked immediately before an initiative is spoken (PRO-03). */
    private fun isStillAwayFromEvent(event: Entity.Event): Boolean {
        val location = currentCarLocation()
        if (isCarAtEvent(location, event)) return false
        if (isClosingIn(event)) return false
        val nav = navRouteState(tick = null, snapshot = navSnapshot)
        return !routeGoesToEvent(navStore.current(), nav, event)
    }

    private fun findConversationEvent(store: EntityStore, nowMs: Long, key: String): Entity.Event? =
        calendarService.upcoming(nowMs, store).firstOrNull { eventKey(it) == key }

    private fun buildStartInitiative(event: Entity.Event, key: String, nowMs: Long): Initiative {
        val time = formatEventStart(event)
        val travelMinutes = event.travelMin ?: 0
        val language = settings.voiceLanguage()
        val projected = project(event)
        val thirdParty = isThirdPartyEvent(event)
        // D-9: third-party (invited) event text never enters the trusted spoken sentence or
        // trigger line; it goes only into untrusted blocks.
        val title = if (thirdParty) APPOINTMENT_LABEL else projected.displayTitle()
        val spokenTitle = if (thirdParty) proactiveWords(language).appointmentSubject else title
        val spoken = phrases.leaveAway(language, spokenTitle, time, travelMinutes)
        val triggerText = "${event.ref.value} $title at $time is $travelMinutes minutes away; navigate?"
        return Initiative(
            id = "leave-start-$key-$nowMs",
            kind = InitiativeKind.LEAVE_TIME,
            text = spoken,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            card = leaveCard(event, nowMs),
            createdAtMs = nowMs,
            // D-3: all phases of one event share one alert identity for the per-drive maximum,
            // while their phase dedupe keys above let lead and due both speak.
            alertKey = "$LEAVE_ALERT_PREFIX$key",
            // Per phase so the lead/due stage after an at-start alert is not a §4.8.4 repeat;
            // the local attempted set still allows one start submission per drive.
            dedupeKey = "start:$key",
            // D-1: switching the calendar off also invalidates an alert already queued.
            isStillValid = { allowsCalendar() && isStillAwayFromEvent(event) },
            isTimeCritical = true,
            untrustedBlocks = if (thirdParty) untrustedEventBlocks(event, projected) else emptyList(),
            origin = if (thirdParty) ContentOrigin.THIRD_PARTY else ContentOrigin.PHONE,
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
        val projected = project(event)
        val thirdParty = isThirdPartyEvent(event)
        val title = if (thirdParty) APPOINTMENT_LABEL else projected.displayTitle()
        val spokenTitle = if (thirdParty) proactiveWords(language).appointment else title
        val minutesLeft = minutesLeftBeforeLeave(event, nowMs)
        val spoken: String
        val triggerText: String
        when (phase) {
            Phase.LEAD -> {
                spoken = phrases.leaveInMinutes(language, spokenTitle, time, minutesLeft)
                triggerText = "Leave in $minutesLeft minutes for ${event.ref.value} $title at $time; " +
                    "not navigating there."
            }
            Phase.DUE -> {
                spoken = phrases.timeToLeave(language, spokenTitle)
                triggerText = "Time to leave for ${event.ref.value} $title at $time; not navigating there."
            }
        }
        return Initiative(
            id = "leave-${phase.name.lowercase(Locale.ROOT)}-$key-$nowMs",
            kind = InitiativeKind.LEAVE_TIME,
            text = spoken,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            card = leaveCard(event, nowMs),
            createdAtMs = nowMs,
            // §4.8.4 dedupe is per kind + entity; §4.9.2's lead and after-leave-by stages are
            // distinct phases of that entity, so the key is phase-scoped rather than bare $key.
            dedupeKey = "${phase.name.lowercase(Locale.ROOT)}:$key",
            alertKey = "$LEAVE_ALERT_PREFIX$key",
            expiresAtMs = event.leaveByMs.takeIf { phase == Phase.LEAD },
            // D-1: switching the calendar off also invalidates an alert already queued.
            isStillValid = {
                allowsCalendar() && isStillAwayFromEvent(event) &&
                    (phase != Phase.LEAD || isLeadTextCurrent(event, key, minutesLeft))
            },
            // "Time to leave" cannot wait for the gap; the earlier "leave in N minutes" can.
            isTimeCritical = phase == Phase.DUE,
            onDropped = { releasePhase(phase, key) },
            untrustedBlocks = if (thirdParty) untrustedEventBlocks(event, projected) else emptyList(),
            origin = if (thirdParty) ContentOrigin.THIRD_PARTY else ContentOrigin.PHONE,
        )
    }

    /**
     * True while the leave time is still ahead and [spokenMinutes] matches the time left. Once
     * not, the lead attempt is released so the next tick composes the alert that fits now.
     */
    private fun isLeadTextCurrent(event: Entity.Event, key: String, spokenMinutes: Int): Boolean {
        val now = clock()
        val isLeaveTimeAhead = event.leaveByMs?.let { now < it } == true
        val drift = spokenMinutes - minutesLeftBeforeLeave(event, now)
        if (isLeaveTimeAhead && drift <= LEAD_DRIFT_MINUTES) return true
        releasePhase(Phase.LEAD, key)
        return false
    }

    /** Real minutes left before leave-by, not the configured lead time (PRO-13). */
    private fun minutesLeftBeforeLeave(event: Entity.Event, nowMs: Long): Int {
        val leaveByMs = event.leaveByMs ?: return 1
        val remaining = (leaveByMs - nowMs).coerceAtLeast(0L)
        return ceil(remaining.toDouble() / MINUTE_MS).toInt().coerceAtLeast(1)
    }

    /** Leave-alert card with a Navigate action for the projected event (PRO-15). */
    private fun leaveCard(event: Entity.Event, nowMs: Long): CardSpec {
        val title = project(event).displayTitle()
        return InfoCard(
            id = "leave-card-${event.ref.value}-$nowMs",
            title = title,
            buttons = cardText().let { text ->
                listOf(InfoCardButton(text.navigateButton, "${text.navigateSayPrefix} ${event.ref.value}"))
            },
        )
    }

    private fun buildBriefingContribution(event: Entity.Event): BriefingLeaveStart {
        val time = formatEventStart(event)
        val travelMinutes = event.travelMin ?: 0
        val language = settings.voiceLanguage()
        val projected = project(event)
        val title = projected.displayTitle()
        val isInvitation = isThirdPartyEvent(event)
        // D-9: the sentence is also spoken verbatim by the offline briefing.
        val spokenTitle = if (isInvitation) proactiveWords(language).appointmentSubject else title
        val spoken = phrases.leaveAway(language, spokenTitle, time, travelMinutes)
        if (!isInvitation) {
            return BriefingLeaveStart(
                triggerLine = "leave: ${event.ref.value} $title at $time, $travelMinutes min away",
                spoken = spoken,
                eventRef = event.ref,
            )
        }
        val triggerLine = "leave: ${event.ref.value} $time, $travelMinutes min away"
        val untrusted = buildList {
            val safeTitle = projected.title?.let { sanitizeBlockText(it) }.orEmpty()
            val safePlace = projected.location?.let { sanitizeBlockText(it) }.orEmpty()
            if (safeTitle.isNotEmpty()) add("title: \"$safeTitle\"")
            if (safePlace.isNotEmpty()) add("place: \"$safePlace\"")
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

    private fun isThirdPartyEvent(event: Entity.Event): Boolean = event.isThirdParty || !event.isOwnEvent

    /** Third-party title and place as untrusted-block lines; never trusted text (D-9). */
    private fun untrustedEventBlocks(event: Entity.Event, projected: ProjectedEvent): List<String> {
        val safeTitle = projected.title?.let(::sanitizeBlockText).orEmpty()
        val safePlace = projected.location?.let(::sanitizeBlockText).orEmpty()
        val parts = buildList {
            if (safeTitle.isNotEmpty()) add("title: \"$safeTitle\"")
            if (safePlace.isNotEmpty()) add("place: \"$safePlace\"")
        }
        return if (parts.isEmpty()) emptyList() else listOf("${event.ref.value} ${parts.joinToString("; ")}")
    }

    /** True while the calendar switch allows calendar content (D-1); assumed for direct test calls. */
    private fun allowsCalendar(): Boolean = phoneContent?.allows(PhoneContentKind.CALENDAR) ?: true

    /** The one projection of [event] at its effective calendar detail level (D-13, G6) in the monitor's phone zone. */
    private fun project(event: Entity.Event): ProjectedEvent =
        CalendarEventProjection.project(event, calendarService.detailLevel(event.calendarId), zone())

    private fun sanitizeBlockText(text: String?): String =
        text.orEmpty()
            .replace("\"", "'")
            .replace("<", "(")
            .replace(">", ")")
            .trim()

    private fun formatEventStart(event: Entity.Event): String =
        CalendarTimeParser.formatClock(event.startMs, zone())

    private enum class Phase { LEAD, DUE }

    companion object {
        /** Model-facing label replacing a third-party title in trigger text (O-3 label family, D-9). */
        private const val APPOINTMENT_LABEL = "Appointment"
    }
}

/**
 * Readiness of the phone's first calendar refresh after the link connects (D-14), also exposing
 * the cached calendars so the briefing resolves a calendar's effective detail level (G6).
 *
 * The production implementation wraps [LinkCalendarCache] and [LinkPairingStore]; tests can
 * supply a fake with a [StateFlow] for [calendarUpdatedAtMs]. A null readiness keeps direct
 * callers on the immediate, pre-D-14 path.
 */
interface PhoneDataReadiness {
    /** True when a phone pairing exists, so waiting for a refresh is meaningful. */
    fun isPaired(): Boolean

    /**
     * Refresh time of the calendar data the readable events were built from; null or 0 until
     * the first data is readable.
     */
    val calendarUpdatedAtMs: StateFlow<Long?>

    /** Requests a throttled calendar refresh when the cache is still empty. */
    fun requestRefresh()

    /** The phone's cached calendars; empty when no calendar data is exposed. */
    fun cachedCalendars(): List<PhoneCalendar> = emptyList()

    /** True once the first calendar data is available. */
    fun hasCalendarData(): Boolean = (calendarUpdatedAtMs.value ?: 0L) > 0L

    /**
     * Waits up to [timeoutMs] until the leave times of the readable calendar data are published
     * (or are not wanted), so a leave line is not judged before its travel time can be known.
     */
    suspend fun awaitLeaveTimes(timeoutMs: Long) = Unit

    /** Waits up to [timeoutMs] for the first calendar data; returns false on timeout. */
    suspend fun awaitCalendarData(timeoutMs: Long): Boolean {
        if (hasCalendarData()) return true
        requestRefresh()
        return withTimeoutOrNull(timeoutMs) {
            calendarUpdatedAtMs.first { (it ?: 0L) > 0L }
        } != null
    }

    /**
     * Waits up to [timeoutMs] for the phone to connect and hand over its message state, for a
     * start that needs messages but no calendar data.
     */
    suspend fun awaitMessages(timeoutMs: Long) = Unit
}

/** Connected phones push their unread messages within this time after the session opens. */
private const val MESSAGE_SETTLE_MS = 5_000L

/**
 * Production [PhoneDataReadiness] over the link pairing store, the calendar service's snapshot
 * stamp and the calendar cache; [linkState] is needed only by [awaitMessages].
 */
class CalendarPhoneDataReadiness(
    private val pairingStore: LinkPairingStore,
    private val calendarService: CalendarService,
    private val calendarCache: LinkCalendarCache,
    private val linkState: StateFlow<LinkState>? = null,
) : PhoneDataReadiness {
    override fun isPaired(): Boolean = pairingStore.isPaired()

    override val calendarUpdatedAtMs: StateFlow<Long?>
        get() = calendarService.rebuiltFromMs

    override fun requestRefresh() {
        if (calendarCache.updatedAtMs.value == 0L) calendarCache.requestRefresh()
    }

    override fun cachedCalendars(): List<PhoneCalendar> = calendarCache.calendars.value

    override suspend fun awaitLeaveTimes(timeoutMs: Long) {
        if (calendarService.rebuiltFromMs.value == null) return
        withTimeoutOrNull(timeoutMs) {
            calendarService.leaveTimesReadyFromMs.first { it != null && it == calendarService.rebuiltFromMs.value }
        }
    }

    override suspend fun awaitMessages(timeoutMs: Long) {
        val state = linkState ?: return
        if (state.value is LinkState.Connected) return
        withTimeoutOrNull(timeoutMs) {
            state.first { it is LinkState.Connected }
            delay(MESSAGE_SETTLE_MS)
        }
    }
}

/**
 * Per-drive alert dedupe persisted across an app restart mid-drive (unconfirmed requirement).
 *
 * Only SHA-256 hashes of alert keys are stored, never the keys themselves (which carry event
 * names/identifiers). The store is cleared when a new drive starts; direct tests use the
 * in-memory default, production wires a [SharedPreferences]-backed instance.
 */
class ProactiveAlertLedger(
    private val prefs: SharedPreferences? = null,
) {
    private val memory = linkedSetOf<String>()
    private var lastClearedStartAtMs: Long? = null

    /** True when [key] was already announced on this drive in this or a previous process. */
    fun wasAlerted(key: String): Boolean {
        val hash = hashKey(key)
        return synchronized(this) {
            if (prefs != null) {
                prefs.getStringSet(ALERT_LEDGER_KEY, emptySet()).orEmpty().contains(hash)
            } else {
                hash in memory
            }
        }
    }

    /** Records [key] as announced, storing only its hash. */
    fun markAlerted(key: String) {
        val hash = hashKey(key)
        synchronized(this) {
            if (prefs == null) {
                memory.add(hash)
                if (memory.size > ALERT_LEDGER_MAX_ENTRIES) {
                    memory.remove(memory.first())
                }
                return
            }
            val current = LinkedHashSet(prefs.getStringSet(ALERT_LEDGER_KEY, emptySet()).orEmpty())
            current.add(hash)
            while (current.size > ALERT_LEDGER_MAX_ENTRIES) current.remove(current.first())
            prefs.edit().putStringSet(ALERT_LEDGER_KEY, current).apply()
        }
    }

    /** Removes [key] again, for an alert that was queued but dropped unspoken. */
    fun forget(key: String) {
        val hash = hashKey(key)
        synchronized(this) {
            if (prefs == null) {
                memory.remove(hash)
                return
            }
            val current = LinkedHashSet(prefs.getStringSet(ALERT_LEDGER_KEY, emptySet()).orEmpty())
            if (current.remove(hash)) prefs.edit().putStringSet(ALERT_LEDGER_KEY, current).apply()
        }
    }

    /**
     * Clears all recorded alerts for a new drive. Several services share the ledger and each
     * passes the drive's [startAtMs], so only the first of them clears and a late one cannot
     * wipe marks already made on this drive. Null always clears.
     */
    fun clearDrive(startAtMs: Long? = null) {
        synchronized(this) {
            if (startAtMs != null && startAtMs == lastClearedStartAtMs) return
            lastClearedStartAtMs = startAtMs
            memory.clear()
            prefs?.edit()?.remove(ALERT_LEDGER_KEY)?.apply()
        }
    }

    private fun hashKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
