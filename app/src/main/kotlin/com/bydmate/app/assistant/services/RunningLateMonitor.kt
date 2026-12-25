package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.calendar.CalendarTimeParser
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.capabilities.messages.MessageContacts
import com.bydmate.app.assistant.capabilities.messages.MessageProposalKeys
import com.bydmate.app.assistant.capabilities.messages.SendContact
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativeOffer
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PhoneContactNumber
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.PhoneNumberKind
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.AppOfferResult
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkContactKeys
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.proactiveWords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil

private const val ATTR_EVENT = "event"
private const val PROVENANCE_TOOL = "running_late"
private const val PROVENANCE_MONITOR_BACKEND = "monitor"
private const val PROVENANCE_CONTACTS_BACKEND = "contacts"
private const val MAX_ROUTE_NUMBERS = 5
private const val LATE_ALERT_KEY_PREFIX = "late:"

private const val RECOMPUTE_INTERVAL_MS = 5 * 60_000L
private const val INFERRED_RECOMPUTE_INTERVAL_MS = 10 * 60_000L
private const val MINUTE_MS = 60_000L
private const val INFERRED_EARLY_ALLOWANCE_MS = 30 * MINUTE_MS
private const val INFERRED_MAX_LATE_MS = 4 * 60 * MINUTE_MS
private const val INFERRED_MAX_SPEED_MPS = 45.0
private const val INFERRED_DISTANCE_MARGIN_METERS = 5_000.0

/** An appointment that started longer ago than this is never inferred from a route. */
private const val INFERRED_STARTED_ALLOWANCE_MS = 15 * MINUTE_MS

/** The car must have closed in by this much over two to three minutes. */
private const val INFERRED_TREND_MIN_AGE_MS = 2 * MINUTE_MS
private const val INFERRED_TREND_MAX_AGE_MS = 3 * MINUTE_MS
private const val INFERRED_MIN_GAIN_METERS = 500.0

/** A road route to the appointment is this much longer than the straight line, at most. */
private const val ROUTE_MAX_DETOUR_FACTOR = 1.5
private const val ROUTE_MAX_DETOUR_SLACK_METERS = 2_000.0
private const val ROUTE_SHORTER_TOLERANCE_METERS = 500.0

/** Targets this close together are one destination. */
private const val SAME_PLACE_METERS = 300.0
private const val NEW_ROUTE_DISTANCE_JUMP_METERS = 500
private const val NEW_ROUTE_ETA_JUMP_SECONDS = 60
private const val CONFIDENT_PLACE_LIMIT = 5
private val PLACE_TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}]+")

/**
 * Running-late monitor (Section 4.9.3): while the car is on and navigating to an event's
 * location (an upcoming or still-in-progress event), it compares the ETA from the live route
 * facts (or a Routes recompute every five minutes) with the event start. When the lateness
 * passes `proactive_late_min`, it submits a P2 RUNNING_LATE initiative; the initiative engine
 * owns holds, rate limits, expiry, deduplication and "be quiet". The alert skips the gap between
 * alerts, is stale once the latest tick no longer finds the driver late, and can be given again
 * when the engine drops it unspoken.
 *
 * A Maps/Android Auto route that supplies no destination facts is matched only when the car is
 * clearly heading to one appointment (O-4): it has coordinates, starts in the future or at most
 * 15 minutes ago, the car closed in on it over two minutes, and the remaining route distance
 * fits its distance. In any doubt nothing is said. Its Routes recompute is throttled to at most
 * one request every ten minutes, and its navigation generation keeps a new route from being
 * judged by the previous route's arrival time.
 *
 * When the organizer (or the only other attendee) resolves to a contact, a `MESSAGE_WRITE`
 * proposal carrying a localized running-late message in the driver's voice language is
 * registered before the initiative is submitted, and the initiative carries its confirmation
 * card (PRO-15). A call is offered only for that contact or a confidently matched place with
 * its exact name and phone (PRO-14); otherwise the plain alert is spoken.
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // one monitor: nav, calendar, contacts, message proposal and route cache
class RunningLateMonitor(
    private val settings: AssistantSettings,
    private val initiativeEngine: InitiativeEngine,
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val calendarService: CalendarService,
    private val navStore: NavigationStateStore,
    private val travelTime: TravelTimePort,
    private val conversationStore: ConversationStore,
    private val linkMessages: LinkMessagesSource,
    private val linkContacts: LinkContactsSource,
    private val contactsPort: ContactsPort? = null,
    private val placeSearch: PlaceSearchPort? = null,
    private val calendarCache: LinkCalendarCache? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    private val zone: () -> ZoneId = { calendarService.phoneZone() },
    private val navSnapshot: () -> NavGuidanceHub.Snapshot = { NavGuidanceHub.snapshot() },
    /**
     * Off-switch policy (D-1): with the calendar off no running-late alert is evaluated, with
     * messages off no message offer or SMS fallback is built. Null treats both as allowed for
     * direct test calls; Hilt injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
    /** Builds the running-late message confirmation card (PRO-15); default English for direct tests. */
    private val confirmationCards: ConfirmationCardFactory = ConfirmationCardFactory(),
    /** Persists only hashes of alerts already given on this drive (unconfirmed requirement). */
    private val alertLedger: ProactiveAlertLedger = ProactiveAlertLedger(),
) {
    private val started = AtomicBoolean(false)
    private val lock = Any()
    private var driveEpoch = 0L
    private val lastAttemptLateBy = mutableMapOf<String, Long>()
    private val recomputedEta = mutableMapOf<String, RecomputeCache>()
    private var navGeneration = 0L
    private var lastNavActive = false
    private var lastNavDestination = ""
    private var lastNavTotalDistanceMeters = 0
    private var lastNavEtaSeconds = 0
    private var lastInferredTrafficRequestMs = Long.MIN_VALUE
    private val distanceTrends = mutableMapOf<String, DistanceTrend>()
    /** Coordinates seen per event and place text: a started event rebuilt from the phone cache has none. */
    private val knownPlaces = mutableMapOf<String, Pair<Double, Double>>()
    /** Event the latest tick found the driver late for, or null. */
    private var lateEventKey: String? = null

    /**
     * Starts collecting car-signal events (drive resets) and signal-feed ticks once; idempotent
     * and non-blocking.
     */
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { signals.events.collect { onSignalEvent(it) } }
        scope.launch { feed.ticks.collect { onTick(it) } }
    }

    /** Resets per-drive state on car start (and clears the alert ledger) and car off. */
    suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start -> resetDrive(startAtMs = event.atMs)
            is CarSignalEvent.Off -> resetDrive(startAtMs = null)
            is CarSignalEvent.Park, is CarSignalEvent.Arrival -> Unit
        }
    }

    /**
     * Evaluates the active route against the event it goes to when the car is on and
     * navigating: ETA, threshold, local repeat throttle, then the offer and initiative. A
     * Maps/Android Auto route without usable destination facts may infer its appointment when
     * the car is clearly heading there (O-4), with at most one traffic request per 10 minutes.
     */
    suspend fun onTick(tick: CarSignalsTick) {
        if (!settings.proactiveLate() || !allowsCalendar()) return
        val nav = navRouteState(tick, navSnapshot)
        val route = navStore.current()
        val hasRoute = route != null || nav.destination.isNotBlank() || nav.active
        if (!hasRoute || !isNavigating(nav)) {
            noteLateEvent(null)
            return
        }
        val now = clock()
        val epoch = synchronized(lock) { driveEpoch }
        updateNavGeneration(route, nav, tick)
        val late = lateEventEta(route, nav, now, tick.measuredAtElapsedMs)
            ?.takeIf { (event, eta) -> eta - event.startMs > settings.proactiveLateMin() * MINUTE_MS }
        noteLateEvent(late?.let { eventKey(it.first) })
        val (event, eta) = late ?: return
        val lateBy = eta - event.startMs
        val key = eventKey(event)
        val alertKey = lateAlertKey(key, lateBy)
        if (alertLedger.wasAlerted(alertKey)) return
        if (!allowAttempt(key, lateBy, epoch)) return
        val conversation = conversationStore.acquire(markActivity = false)
        val conversationEvent = conversationEventFor(conversation.entityStore, now, key)
        if (conversationEvent == null) {
            releaseAttempt(key, lateBy, epoch)
            return
        }
        if (!submitLateAlert(conversation, conversationEvent, lateBy, eta, now, epoch, alertKey)) {
            releaseAttempt(key, lateBy, epoch)
        }
    }

    /** The route-matching late event and its ETA for this tick, or null when none matches. */
    private suspend fun lateEventEta(
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
        elapsedMs: Long,
    ): Pair<Entity.Event, Long>? {
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val events = loadRunningLateEvents(
            calendarService,
            calendarCache,
            settings,
            now,
            evaluationStore,
            allowed = allowsCalendar(),
        )
        val navEtaMs = if (nav.etaSeconds > 0) now + nav.etaSeconds * 1000L else null
        val placed = events.map(::withKnownPlace)
        val event = pickEvent(placed, route, nav, now, navEtaMs, elapsedMs) ?: return null
        val eta = resolveEta(event, route, nav, now) ?: return null
        return event to eta
    }

    private fun noteLateEvent(key: String?) {
        synchronized(lock) { lateEventKey = key }
    }

    /** Remembers [event]'s coordinates, or restores them when this build of the event lacks them. */
    private fun withKnownPlace(event: Entity.Event): Entity.Event = synchronized(lock) {
        val place = "${eventKey(event)}:${normalizePlaceText(event.location)}"
        val lat = event.lat
        val lon = event.lon
        if (lat != null && lon != null) {
            knownPlaces[place] = lat to lon
            return@synchronized event
        }
        val known = knownPlaces[place] ?: return@synchronized event
        event.copy(lat = known.first, lon = known.second)
    }

    private suspend fun conversationEventFor(store: EntityStore, now: Long, key: String): Entity.Event? =
        loadRunningLateEvents(
            calendarService = calendarService,
            cache = calendarCache,
            settings = settings,
            nowMs = now,
            store = store,
            allowed = allowsCalendar(),
        ).firstOrNull { eventKey(it) == key }

    private fun lateAlertKey(key: String, lateBy: Long): String {
        val growth = AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS.coerceAtLeast(1L)
        val bucket = (lateBy / growth).coerceAtLeast(0L)
        return "late:$key:$bucket"
    }

    /**
     * True while the car is on (`driveReady` or `powered`) and navigation is active
     * (`routeActive` or the hub/tick navigation state). A stale route alone never counts.
     */
    private fun isNavigating(nav: NavRouteState): Boolean {
        val current = signals.current()
        if (!current.driveReady && !current.powered) return false
        return current.routeActive || nav.active
    }

    /** Drops per-drive state; a non-null [startAtMs] is a new drive and clears its alert ledger. */
    private fun resetDrive(startAtMs: Long?) {
        synchronized(lock) {
            driveEpoch += 1
            lastAttemptLateBy.clear()
            lateEventKey = null
            recomputedEta.clear()
            navGeneration = 0L
            lastNavActive = false
            lastNavDestination = ""
            lastNavTotalDistanceMeters = 0
            lastNavEtaSeconds = 0
            lastInferredTrafficRequestMs = Long.MIN_VALUE
            distanceTrends.clear()
        }
        if (startAtMs != null) alertLedger.clearDrive(startAtMs)
    }

    private fun allowAttempt(key: String, lateBy: Long, epoch: Long): Boolean {
        return synchronized(lock) {
            if (epoch != driveEpoch) return@synchronized false
            val previous = lastAttemptLateBy[key]
            if (previous != null && lateBy - previous < AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS) {
                return@synchronized false
            }
            lastAttemptLateBy[key] = lateBy
            true
        }
    }

    /**
     * Clears an attempt marker when the tick did not reach submit (missing conversation event
     * or a transient gate refusal), so a later tick can retry.
     */
    private fun releaseAttempt(key: String, lateBy: Long, epoch: Long) {
        synchronized(lock) {
            if (epoch != driveEpoch) return
            if (lastAttemptLateBy[key] == lateBy) lastAttemptLateBy.remove(key)
        }
    }

    /**
     * Picks the route's matching event, ignoring events that have ended. A `sourceRef` match
     * wins; otherwise the match nearest to [now] wins (ties favour the upcoming event), so an
     * older same-place event cannot produce a stale alert. With a Maps/Android Auto route that
     * has no destination facts (O-4), a single clearly plausible appointment is inferred.
     */
    @Suppress("LongParameterList") // route facts and both clocks are distinct inputs
    private fun pickEvent(
        events: List<Entity.Event>,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
        navEtaMs: Long?,
        elapsedMs: Long,
    ): Entity.Event? {
        val candidates = events.asSequence()
            .filter { isTimedPhysicalEvent(it) }
            .filter { it.startMs in (now - RUNNING_LATE_PAST_WINDOW_MS)..(now + RUNNING_LATE_FUTURE_WINDOW_MS) }
            .filter { !hasEnded(it, now) }
            .toList()
        val matching = candidates.filter { routeGoesToEvent(route, nav, it) }
        if (matching.isNotEmpty()) {
            val sourceRef = route?.sourceRef
            if (!sourceRef.isNullOrBlank()) {
                matching.firstOrNull { eventInstanceKey(it) == sourceRef }?.let { return it }
            }
            return matching.minWithOrNull(
                compareBy<Entity.Event> { abs(it.startMs - now) }
                    .thenBy { if (it.startMs >= now) 0 else 1 }
                    .thenBy { it.startMs },
            )
        }
        if (!canInferRoute(route, nav)) return null
        return inferEvent(headingTargets(candidates, nav, now, elapsedMs), navEtaMs, now)
    }

    /**
     * The appointments the car is clearly heading to. Every located candidate's distance is
     * recorded on each call, so the trend exists once two minutes have passed.
     */
    private fun headingTargets(
        candidates: List<Entity.Event>,
        nav: NavRouteState,
        now: Long,
        elapsedMs: Long,
    ): List<Entity.Event> {
        val location = signals.current().location ?: feed.latestLocation() ?: feed.latest.value?.location
        if (location == null) return emptyList()
        return candidates.filter { event ->
            val lat = event.lat ?: return@filter false
            val lon = event.lon ?: return@filter false
            val distance = PlaceGeometry.distanceMeters(location.latitude, location.longitude, lat, lon)
            val gained = synchronized(lock) {
                distanceTrends.getOrPut(eventKey(event)) { DistanceTrend() }
                    .gainedMeters(elapsedMs, distance, INFERRED_TREND_MIN_AGE_MS, INFERRED_TREND_MAX_AGE_MS)
            }
            gained != null && gained >= INFERRED_MIN_GAIN_METERS &&
                event.startMs >= now - INFERRED_STARTED_ALLOWANCE_MS &&
                isRouteConsistent(distance, nav)
        }
    }

    /** True when the remaining route distance and ETA fit a destination [meters] away. */
    private fun isRouteConsistent(meters: Double, nav: NavRouteState): Boolean {
        val routeMeters = nav.remainingMeters.toDouble()
        if (routeMeters <= 0.0 || routeMeters < meters - ROUTE_SHORTER_TOLERANCE_METERS) return false
        if (routeMeters > meters * ROUTE_MAX_DETOUR_FACTOR + ROUTE_MAX_DETOUR_SLACK_METERS) return false
        if (nav.etaSeconds <= 0) return true
        return meters <= nav.etaSeconds * INFERRED_MAX_SPEED_MPS + INFERRED_DISTANCE_MARGIN_METERS
    }

    /** True for a Maps/Android Auto navigation route that supplies no destination text. */
    private fun canInferRoute(route: NavigationStateStore.Route?, nav: NavRouteState): Boolean =
        route == null && nav.destination.isBlank() && nav.active

    /**
     * Infers the appointment from a destination-less active route when the ETA and the
     * candidate's start time are clearly compatible (O-4). Targets at different places, or
     * events equally far from the ETA, stay ambiguous and produce no alert.
     */
    private fun inferEvent(
        heading: List<Entity.Event>,
        etaMs: Long?,
        now: Long,
    ): Entity.Event? {
        val plausible = heading.filter { isPlausibleArrival(it, etaMs) }
        if (plausible.isEmpty() || !isOnePlace(plausible)) return null
        val reference = etaMs ?: now
        val sorted = plausible.sortedWith(
            compareBy<Entity.Event> { abs(it.startMs - reference) }
                .thenBy { if (etaMs != null && it.startMs <= etaMs) 0 else 1 }
                .thenBy { it.startMs },
        )
        val best = sorted.first()
        val second = sorted.getOrNull(1)
        if (second != null && abs(second.startMs - reference) == abs(best.startMs - reference)) return null
        return best
    }

    private fun isPlausibleArrival(event: Entity.Event, etaMs: Long?): Boolean {
        if (etaMs == null) return true
        return etaMs >= event.startMs - INFERRED_EARLY_ALLOWANCE_MS &&
            etaMs <= event.startMs + INFERRED_MAX_LATE_MS
    }

    private fun isOnePlace(events: List<Entity.Event>): Boolean {
        val first = events.first()
        val firstLat = first.lat ?: return false
        val firstLon = first.lon ?: return false
        return events.all { event ->
            val lat = event.lat ?: return@all false
            val lon = event.lon ?: return@all false
            PlaceGeometry.distanceMeters(firstLat, firstLon, lat, lon) <= SAME_PLACE_METERS
        }
    }

    /** Tracks a stable navigation-route generation so a new blank-destination route is not judged by the previous arrival. */
    @Suppress("ComplexCondition")
    private fun updateNavGeneration(
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        tick: CarSignalsTick,
    ) {
        synchronized(lock) {
            if (route != null) {
                lastNavActive = nav.active
                lastNavDestination = if (nav.active) normalizePlaceText(nav.destination) else ""
                lastNavTotalDistanceMeters = 0
                lastNavEtaSeconds = 0
                return
            }
            val active = nav.active
            val destination = normalizePlaceText(nav.destination)
            val totalDistance = tick.nav.totalDistanceMeters
            val eta = if (nav.etaSeconds > 0) nav.etaSeconds else tick.nav.etaSeconds
            val reactivated = active && !lastNavActive
            val destinationChanged = active && destination != lastNavDestination
            val distanceJump = isDistanceJump(active, totalDistance)
            val etaJump = isEtaJump(active, eta)
            val navigationChanged = reactivated || destinationChanged
            val routeReset = distanceJump || etaJump
            if (navigationChanged || routeReset) navGeneration += 1
            lastNavActive = active
            lastNavDestination = if (active) destination else ""
            lastNavTotalDistanceMeters = if (active) totalDistance else 0
            lastNavEtaSeconds = if (active) eta else 0
        }
    }

    private fun hasEnded(event: Entity.Event, now: Long): Boolean =
        event.endMs?.let { it <= now } == true

    /** True on a jump of the route distance that looks like a newly planned route rather than progress. */
    private fun isDistanceJump(active: Boolean, totalDistance: Int): Boolean =
        active && lastNavTotalDistanceMeters > 0 &&
            totalDistance > lastNavTotalDistanceMeters + NEW_ROUTE_DISTANCE_JUMP_METERS

    /** True on a jump of the route ETA that looks like a newly planned route rather than progress. */
    private fun isEtaJump(active: Boolean, eta: Int): Boolean =
        active && lastNavEtaSeconds > 0 && eta > lastNavEtaSeconds + NEW_ROUTE_ETA_JUMP_SECONDS

    private suspend fun resolveEta(
        event: Entity.Event,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
    ): Long? {
        if (nav.etaSeconds > 0 && isEtaOfRoute(route, navSnapshot())) return now + nav.etaSeconds * 1000L
        return recomputeEta(event, route, nav, now)
    }

    @Suppress("TooGenericExceptionCaught") // a failed Routes estimate leaves the ETA unknown; nav facts may return
    private suspend fun recomputeEta(
        event: Entity.Event,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
    ): Long? {
        val key = eventKey(event)
        val stamp = routeStamp(route, nav)
        val interval = if (route == null) INFERRED_RECOMPUTE_INTERVAL_MS else RECOMPUTE_INTERVAL_MS
        val cached = synchronized(lock) { recomputedEta[key] }
        if (isFreshRecompute(cached, stamp, now, interval)) return cached?.etaMs
        val lat = event.lat ?: route?.destinationLat
        val lon = event.lon ?: route?.destinationLon
        if (lat == null || lon == null) return null
        if (route == null && !allowInferredTrafficRequest(now)) return null
        val projected = project(event)
        val label = projected.location?.trim().takeUnless { it.isNullOrEmpty() } ?: projected.displayTitle()
        val outcome = try {
            travelTime.estimate(
                TravelTimeRequest(destination = RouteDestination.Coordinates(lat, lon, label)),
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        val minutes = (outcome as? TravelTimeOutcome.Estimate)?.estimate?.minutes?.takeIf { it > 0 }
        val eta = minutes?.let { now + it * MINUTE_MS }
        synchronized(lock) {
            recomputedEta[key] = RecomputeCache(stamp = stamp, atMs = now, etaMs = eta)
        }
        return eta
    }

    /** O-4: at most one traffic estimate every 10 minutes for destination-less routes, reroutes included. */
    private fun allowInferredTrafficRequest(now: Long): Boolean = synchronized(lock) {
        val last = lastInferredTrafficRequestMs
        if (last == Long.MIN_VALUE || now - last >= INFERRED_RECOMPUTE_INTERVAL_MS) {
            lastInferredTrafficRequestMs = now
            true
        } else {
            false
        }
    }

    private fun isFreshRecompute(cache: RecomputeCache?, stamp: String, now: Long, interval: Long): Boolean {
        if (cache == null) return false
        if (cache.stamp != stamp) return false
        if (now < cache.atMs) return false
        return now - cache.atMs < interval
    }

    private fun routeStamp(route: NavigationStateStore.Route?, nav: NavRouteState): String {
        if (route != null) {
            return "route:${route.providerId}:${route.startedAtMs}:" +
                "${normalizePlaceText(route.destination)}:${route.sourceRef.orEmpty()}:" +
                "${route.destinationLat}:${route.destinationLon}"
        }
        val generation = synchronized(lock) { navGeneration }
        return "nav:$generation:${normalizePlaceText(nav.destination)}"
    }

    /**
     * Builds and submits one late alert. Returns false when the calendar switch turned off before
     * the alert was built (D-1) or when a message-proposal registration was temporarily refused
     * by a visible confirmation surface, so the caller releases its attempt slot and retries on a
     * later tick; otherwise returns true.
     */
    private suspend fun submitLateAlert(
        conversation: Conversation,
        event: Entity.Event,
        lateBy: Long,
        etaMs: Long,
        now: Long,
        epoch: Long,
        alertKey: String,
    ): Boolean {
        if (!allowsCalendar()) return false
        val language = settings.voiceLanguage()
        val lateMinutes = ceil(lateBy.toDouble() / MINUTE_MS).toInt().coerceAtLeast(1)
        val projected = project(event)
        val thirdParty = event.isThirdParty || !event.isOwnEvent
        // D-9: third-party event title never enters the trusted spoken sentence; a neutral label
        // is spoken and the real title/place go in untrusted blocks.
        val title = if (thirdParty) proactiveWords(language).appointmentLateFor else projected.displayTitle()
        val alert = phrases.runningLateAlert(language, title, lateMinutes)
        val etaClock = CalendarTimeParser.formatClock(etaMs, zone())
        val baseTrigger = "ETA $etaClock, $lateMinutes min after the start."
        val messageText = phrases.runningLateMessage(language, lateMinutes)
        val offer = resolveOffer(projected, conversation.entityStore, messageText)
        val blocks = if (thirdParty) lateUntrustedBlocks(event, projected, offer.placeCall) else emptyList()
        val context = LateAlertContext(
            event = event,
            language = language,
            lateBy = lateBy,
            now = now,
            alert = alert,
            baseTrigger = baseTrigger,
            thirdParty = thirdParty,
            untrustedBlocks = blocks,
        )
        val plan = offer.plan
        val registration = plan?.let { registerMessageProposal(conversation, it) }
        if (registration?.retryLater == true) return false
        val registered = registration?.registered
        val built = buildLateInitiative(context, offer, plan, registered)
        val key = eventKey(event)
        val initiative = built.copy(
            isTimeCritical = true,
            isStillValid = { built.isStillValid?.invoke() != false && isStillLateFor(key) },
            onDropped = {
                releaseAttempt(key, lateBy, epoch)
                alertLedger.forget(alertKey)
                abandonStaged(conversation, registered?.stagedId)
            },
        )
        val accepted = submitOrAbandonLate(conversation, initiative, registered?.stagedId, epoch)
        if (accepted) alertLedger.markAlerted(alertKey)
        return true
    }

    private fun isStillLateFor(key: String): Boolean = synchronized(lock) { lateEventKey == key }

    /** Builds the message-proposal initiative when registered, otherwise the call/plain fallback. */
    private suspend fun buildLateInitiative(
        context: LateAlertContext,
        offer: OfferResolution,
        plan: MessageProposalPlan?,
        registered: RegisteredProposal?,
    ): Initiative {
        if (plan != null && registered != null) {
            return buildMessageInitiative(
                event = context.event,
                lateBy = context.lateBy,
                now = context.now,
                language = context.language,
                alert = context.alert,
                baseTrigger = context.baseTrigger,
                context = ProposalContext(plan = plan, registered = registered),
                thirdParty = context.thirdParty,
                untrustedBlocks = context.untrustedBlocks,
            )
        }
        val callAvailable = plan != null ||
            offer.contactExists ||
            offer.placeCall != null
        return buildFallbackInitiative(
            event = context.event,
            lateBy = context.lateBy,
            now = context.now,
            language = context.language,
            alert = context.alert,
            baseTrigger = context.baseTrigger,
            offer = offer,
            callAvailable = callAvailable,
            thirdParty = context.thirdParty,
            untrustedBlocks = context.untrustedBlocks,
        )
    }

    /**
     * Submits [initiative] and abandons its staged proposal when the drive ended or submit failed.
     * Returns true only when the engine accepted the initiative for this drive.
     */
    private fun submitOrAbandonLate(
        conversation: Conversation,
        initiative: Initiative,
        stagedId: String?,
        epoch: Long,
    ): Boolean {
        if (epoch != synchronized(lock) { driveEpoch }) {
            abandonStaged(conversation, stagedId)
            return false
        }
        val accepted = initiativeEngine.submit(initiative)
        val driveEnded = epoch != synchronized(lock) { driveEpoch }
        if (driveEnded && accepted) initiativeEngine.cancel(initiative.id, "drive_ended")
        if (!accepted || driveEnded) abandonStaged(conversation, stagedId)
        return accepted && !driveEnded
    }

    private fun abandonStaged(conversation: Conversation, stagedId: String?) {
        if (stagedId != null) conversation.gate.registry.abandon(stagedId)
    }

    @Suppress("LongParameterList") // one field per part of the combined late question
    private fun buildMessageInitiative(
        event: Entity.Event,
        lateBy: Long,
        now: Long,
        language: VoiceLanguage,
        alert: String,
        baseTrigger: String,
        context: ProposalContext,
        thirdParty: Boolean,
        untrustedBlocks: List<String>,
    ): Initiative {
        val registered = context.registered
        val question = phrases.runningLateMessageOffer(language, context.plan.recipientName)
        val description = "${registered.ref} = ${context.plan.description}, " +
            "text in the driver's language: \"${context.plan.messageText}\"."
        return Initiative(
            id = lateInitiativeId(event, now),
            kind = InitiativeKind.RUNNING_LATE,
            text = "$alert $question",
            triggerText = "$baseTrigger $description",
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            offer = InitiativeOffer(question = question, proposalRef = registered.ref),
            createdAtMs = now,
            card = registered.card,
            dedupeKey = eventKey(event),
            alertKey = "$LATE_ALERT_KEY_PREFIX${eventKey(event)}",
            lateByMs = lateBy,
            // D-1: the offer carries event and message content; switching either off invalidates it.
            isStillValid = { allowsCalendar() && allowsMessages() },
            untrustedBlocks = untrustedBlocks,
            origin = if (thirdParty) ContentOrigin.THIRD_PARTY else ContentOrigin.PHONE,
        )
    }

    @Suppress("LongParameterList") // one field per part of the call/plain fallback initiative
    private fun buildFallbackInitiative(
        event: Entity.Event,
        lateBy: Long,
        now: Long,
        language: VoiceLanguage,
        alert: String,
        baseTrigger: String,
        offer: OfferResolution,
        callAvailable: Boolean,
        thirdParty: Boolean,
        untrustedBlocks: List<String>,
    ): Initiative {
        val text: String
        val triggerText: String
        if (callAvailable) {
            text = "$alert ${phrases.runningLateCallOffer(language)}"
            triggerText = when {
                offer.recipientName != null -> "$baseTrigger Offer to call ${offer.recipientName}."
                offer.placeCall != null && thirdParty ->
                    "$baseTrigger Offer to call the place (${offer.placeCall.ref})."
                offer.placeCall != null -> "$baseTrigger Offer to call ${offer.placeCall.name} " +
                    "at ${offer.placeCall.phone} (${offer.placeCall.ref})."
                else -> "$baseTrigger Offer to call them."
            }
        } else {
            text = alert
            triggerText = baseTrigger
        }
        return Initiative(
            id = lateInitiativeId(event, now),
            kind = InitiativeKind.RUNNING_LATE,
            text = text,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            createdAtMs = now,
            dedupeKey = eventKey(event),
            alertKey = "$LATE_ALERT_KEY_PREFIX${eventKey(event)}",
            lateByMs = lateBy,
            // D-1: the alert is derived from a phone calendar event.
            isStillValid = { allowsCalendar() },
            untrustedBlocks = untrustedBlocks,
            origin = if (thirdParty) ContentOrigin.THIRD_PARTY else ContentOrigin.PHONE,
        )
    }

    /**
     * Third-party appointment text as untrusted-block lines (D-9): real title, place and a
     * matched business place-call name/phone never enter trusted trigger text or speech.
     */
    private fun lateUntrustedBlocks(
        event: Entity.Event,
        projected: ProjectedEvent,
        placeCall: PlaceCallTarget?,
    ): List<String> {
        val safeTitle = blockText(projected.title)
        val safePlace = blockText(projected.location)
        val parts = buildList {
            if (safeTitle.isNotEmpty()) add("title: \"$safeTitle\"")
            if (safePlace.isNotEmpty()) add("place: \"$safePlace\"")
            if (placeCall != null) {
                add("call: \"${blockText(placeCall.name)}\" phone: \"${blockText(placeCall.phone)}\"")
            }
        }
        return if (parts.isEmpty()) emptyList() else listOf("${event.ref.value} ${parts.joinToString("; ")}")
    }

    private fun blockText(text: String?): String =
        text.orEmpty().replace("\"", "'").replace("<", "(").replace(">", ")").trim()

    private fun lateInitiativeId(event: Entity.Event, now: Long): String =
        "running-late-${eventKey(event)}-$now"

    /**
     * Stages and registers a v3 message-write proposal before the late alert is submitted
     * (AV-17). Registration stamps a provisional presentation turn (the next conversation turn)
     * and a 15 s listening window because SYSTEM delivery runs asynchronously and allocates its
     * own turn id; the P8-U1/P8-U2 delivery seam must re-anchor the proposal to that delivered
     * turn id and the Stage's speech-end question window before a later `confirm` can pass
     * through `ProposalRegistry`. A `CONFIRMATION_VISIBLE` denial is transient and returns
     * `retryLater` so the caller can retry without consuming its attempt slot.
     */
    private fun registerMessageProposal(
        conversation: Conversation,
        plan: MessageProposalPlan,
    ): ProposalRegistration {
        val gate = conversation.gate
        val upcomingTurnId = conversation.nextTurnId + 1
        val gateContext = GateContext(origin = ActionOrigin.CARD_ACTION, turnId = upcomingTurnId)
        val staged = when (
            val decision = gate.check(
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite(plan.targetKey),
                gateContext,
            )
        ) {
            is GateDecision.ConfirmationRequired -> decision.proposal
            is GateDecision.Denied -> return ProposalRegistration(
                retryLater = decision.reason == GateDenyReason.CONFIRMATION_VISIBLE,
            )
            else -> return ProposalRegistration()
        }
        return when (val result = gate.registry.offerFromApp(staged, plan.summary, plan.argumentsJson)) {
            is AppOfferResult.Presented -> registeredProposal(conversation, staged.id, result.proposal)
            AppOfferResult.Queued -> {
                gate.registry.abandon(staged.id)
                ProposalRegistration(retryLater = true)
            }
        }
    }

    private fun registeredProposal(
        conversation: Conversation,
        stagedId: String,
        proposal: Proposal,
    ): ProposalRegistration {
        val ref = proposal.ref ?: run {
            conversation.gate.registry.abandon(stagedId)
            return ProposalRegistration()
        }
        val card = confirmationCards.card("late-card-${proposal.id}", proposal, conversation.entityStore)
        return ProposalRegistration(
            RegisteredProposal(stagedId = stagedId, ref = ref, card = card),
        )
    }

    private suspend fun resolveOffer(
        projected: ProjectedEvent,
        store: EntityStore,
        messageText: String,
    ): OfferResolution {
        val people = peopleOf(projected)
        var contactExists = false
        var firstContactName: String? = null
        var chosen: OfferResolution? = null
        var index = 0
        while (index < people.size && chosen == null) {
            val resolved = resolvePersonOffer(people[index], store, messageText)
            if (resolved != null) {
                contactExists = true
                if (firstContactName == null) firstContactName = resolved.contactName
                if (resolved.plan != null) {
                    chosen = OfferResolution(
                        plan = resolved.plan,
                        recipientName = resolved.contactName,
                        contactExists = true,
                    )
                }
            }
            index += 1
        }
        val selected = chosen
        if (selected != null) return selected
        val placeCall = if (!contactExists) findConfidentPlaceCall(projected.location, store) else null
        return OfferResolution(
            plan = null,
            recipientName = firstContactName,
            contactExists = contactExists,
            placeCall = placeCall,
        )
    }

    /** Resolves one organizer or attendee to a safe recipient name and optional message plan. */
    private suspend fun resolvePersonOffer(
        person: EventPerson,
        store: EntityStore,
        messageText: String,
    ): ResolvedOffer? {
        val contact = resolvePerson(person, store) ?: return null
        val safeName = ContextSanitizer.name(contact.name)
            .ifBlank { ContextSanitizer.name(person.name) }
            .ifBlank { "?" }
        val plan = if (allowsMessages()) {
            buildMessagePlan(contact, safeName, messageText)
        } else {
            null
        } ?: return ResolvedOffer(contactName = safeName, plan = null)
        val ensured = ensureContactEntity(contact, store)
        return ResolvedOffer(
            contactName = safeName,
            plan = withRecipientRef(plan, ensured.ref?.ref?.value),
        )
    }

    /**
     * Organizer or only-other-person contact candidates, taken from [projected]: people are
     * available only at full detail, so `time and place` and `busy` hide them (D-13). An
     * external organizer is the one recipient; otherwise only a sole attendee qualifies, never
     * a random attendee from a larger list (PRO-14).
     */
    private fun peopleOf(projected: ProjectedEvent): List<EventPerson> = buildList {
        if (projected.detailLevel != CalendarDetailLevel.FULL) return@buildList
        val event = projected.event
        if (!event.organizerIsDriver) {
            val name = event.organizerName?.trim().orEmpty()
            if (name.isNotEmpty() || event.organizerContactRef != null) {
                add(EventPerson(name, event.organizerContactRef))
                return@buildList
            }
        }
        val others = event.attendees.filter { attendee ->
            attendee.name.trim().isNotEmpty() || attendee.contactRef != null
        }
        if (others.size == 1 && event.attendeeCount <= 1) {
            val attendee = others.first()
            add(EventPerson(attendee.name.trim(), attendee.contactRef))
        }
    }

    /** True while the calendar switch allows calendar content (D-1); assumed for direct test calls. */
    private fun allowsCalendar(): Boolean = phoneContent?.allows(PhoneContentKind.CALENDAR) ?: true

    /** True while the messages switch allows message content (D-1); assumed for direct test calls. */
    private fun allowsMessages(): Boolean = phoneContent?.allows(PhoneContentKind.MESSAGES) ?: true

    /** The one projection of [event] at its effective calendar detail level (D-13, G6) in the monitor's phone zone. */
    private fun project(event: Entity.Event): ProjectedEvent =
        CalendarEventProjection.project(event, calendarService.detailLevel(event.calendarId), zone())

    private suspend fun resolvePerson(person: EventPerson, store: EntityStore): SendContact? {
        person.contactRef?.let { store.contact(it) }?.let { return mergedEntityContact(it) }
        if (person.name.isBlank()) return null
        resolveByLocalStore(person.name, store)?.let { return it }
        resolveByLinkLookup(person.name)?.let { return it }
        return resolveByHeadUnit(person.name, store)
    }

    private fun mergedEntityContact(contact: Entity.Contact): SendContact {
        val base = MessageContacts.fromEntity(contact)
        val contactId = contact.lookupKey?.let { LinkContactKeys.contactIdOf(it) } ?: return base
        val remembered = linkContacts.rememberedContact(contactId) ?: return base
        return MessageContacts.merge(base, MessageContacts.fromPhone(remembered))
    }

    private fun resolveByLocalStore(name: String, store: EntityStore): SendContact? {
        val candidates = store.all()
            .filterIsInstance<Entity.Contact>()
            .filter { MessageContacts.matchesName(name, it.name) }
        val exact = candidates.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && candidates.size == 1 -> candidates.first()
            else -> return null
        }
        return mergedEntityContact(chosen)
    }

    @Suppress("TooGenericExceptionCaught") // a failed link lookup falls through to the other contact layers
    private suspend fun resolveByLinkLookup(name: String): SendContact? {
        val result = try {
            linkContacts.lookupByName(name, MAX_ROUTE_NUMBERS)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val contacts = (result as? LinkResult.Ok)?.value ?: return null
        val matching = contacts.filter { MessageContacts.matchesName(name, it.name) }
        val exact = matching.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && matching.size == 1 -> matching.first()
            else -> return null
        }
        return MessageContacts.fromPhone(chosen)
    }

    @Suppress("TooGenericExceptionCaught") // a failed head-unit lookup yields no contact offer
    private suspend fun resolveByHeadUnit(name: String, store: EntityStore): SendContact? {
        val port = contactsPort ?: return null
        val outcome = try {
            port.search(name, MAX_ROUTE_NUMBERS)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val matches = (outcome as? ContactSearchOutcome.Matches)?.matches ?: return null
        val matching = matches.filter { MessageContacts.matchesName(name, it.name) }
        val exact = matching.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && matching.size == 1 -> matching.first()
            else -> return null
        }
        val details = try {
            port.details(chosen.providerId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val record = (details as? ContactDetailsOutcome.Found)?.contact ?: return null
        val existing = store.contactByLookupKey(record.providerId)
        // Persisted by ensureContactEntity only once a message plan exists, so no stray c<n>
        // entity is left in the conversation for an offer that ends up as a call or plain alert.
        val entity = existing ?: Entity.Contact(
            ref = store.allocate(EntityKind.CONTACT),
            level = EntityLevel.SUMMARY,
            provenance = Provenance(PROVENANCE_TOOL, PROVENANCE_CONTACTS_BACKEND, 0L),
            name = ContextSanitizer.name(record.name.ifBlank { chosen.name }).ifBlank { "?" },
            lookupKey = record.providerId,
            numbers = record.numbers,
        )
        return MessageContacts.fromEntity(entity)
    }

    private fun ensureContactEntity(contact: SendContact, store: EntityStore): SendContact {
        contact.ref?.let { existing ->
            if (store.contact(existing.ref) == null) store.put(existing)
            return contact
        }
        val lookupKey = contact.lookupKey
        val existing = lookupKey?.let { store.contactByLookupKey(it) }
        if (existing != null) return contact.copy(ref = existing)
        val ref = store.allocate(EntityKind.CONTACT)
        val entity = Entity.Contact(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(PROVENANCE_TOOL, PROVENANCE_MONITOR_BACKEND, 0L),
            name = ContextSanitizer.name(contact.name).ifBlank { "?" },
            lookupKey = lookupKey,
            numbers = contact.numbers.map { it.entity },
        )
        store.put(entity)
        return contact.copy(ref = entity)
    }

    /** Adds the persisted recipient ref to a plan description built before the entity existed. */
    private fun withRecipientRef(plan: MessageProposalPlan, refValue: String?): MessageProposalPlan {
        if (refValue == null) return plan
        val suffix = " ($refValue)"
        if (plan.description.contains(suffix)) return plan
        val prefix = "message to ${plan.recipientName}"
        if (!plan.description.startsWith(prefix)) return plan
        val tail = plan.description.removePrefix(prefix)
        return plan.copy(description = "$prefix$suffix$tail")
    }

    @Suppress("TooGenericExceptionCaught") // a failed route lookup yields no message plan
    private suspend fun buildMessagePlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
    ): MessageProposalPlan? {
        if (!allowsMessages()) return null
        // IOP-02: routes get the cleaned request numbers with the phone's e164 preferred.
        val numbers = PhoneLinkContract.routeRequestNumbers(
            contact.numbers.map { number ->
                PhoneContactNumber(
                    number = number.raw,
                    kind = number.kind ?: PhoneNumberKind.OTHER,
                    primary = number.primary,
                    e164 = number.e164,
                )
            },
        ).take(MAX_ROUTE_NUMBERS)
        val name = contact.name.trim().takeIf { it.isNotEmpty() }
        val response = if (name == null && numbers.isEmpty()) {
            null
        } else {
            try {
                linkMessages.routes(name = name, numbers = numbers.takeIf { it.isNotEmpty() })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return null
            }
        }
        val routes = when (response) {
            null -> return null
            is LinkResult.Ok -> response.value
            is LinkResult.Err -> return null
        }
        val chosen = routes.sortedBy { it.ageMin }.firstOrNull()
        if (chosen != null) return buildRoutePlan(contact, safeName, messageText, chosen)
        if (!settings.messagesSmsFallback()) return null
        return buildSmsPlan(contact, safeName, messageText)
    }

    private fun buildRoutePlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
        route: PhoneRoute,
    ): MessageProposalPlan {
        val appLabel = ContextSanitizer.name(route.appLabel.ifBlank { route.app }).ifBlank { "Chat" }
        val routeName = routeName(route, appLabel)
        val summary = "Message to $safeName via $appLabel"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to safeName,
            ProposalArguments.APP to appLabel,
            ProposalArguments.TEXT to messageText,
            MessageProposalKeys.ROUTE to routeName,
            MessageProposalKeys.THREAD_ID to route.threadId,
            MessageProposalKeys.AGE_MIN to route.ageMin,
            MessageProposalKeys.NAME to safeName,
        )
        val ref = contact.ref?.ref?.value
        val description = "message to $safeName${ref?.let { " ($it)" }.orEmpty()} via $appLabel"
        return MessageProposalPlan(
            targetKey = "route:${route.threadId}",
            summary = summary,
            argumentsJson = encodeArguments(arguments),
            description = description,
            recipientName = safeName,
            messageText = messageText,
        )
    }

    private fun buildSmsPlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
    ): MessageProposalPlan? {
        val numbers = MessageContacts.smsNumbers(contact)
        if (numbers.size != 1) return null
        val number = numbers.first()
        // IOP-02: the SMS carries the cleaned request number with the phone's e164 preferred.
        val requestNumber = PhoneLinkContract.smsRequestNumber(number.raw, number.e164) ?: return null
        val summary = "Message to $safeName as a text message"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to safeName,
            ProposalArguments.APP to ProposalArguments.APP_SMS,
            ProposalArguments.TEXT to messageText,
            MessageProposalKeys.ROUTE to MessageProposalKeys.ROUTE_SMS,
            MessageProposalKeys.NUMBER to requestNumber,
            MessageProposalKeys.NAME to safeName,
        )
        val ref = contact.ref?.ref?.value
        val description = "message to $safeName${ref?.let { " ($it)" }.orEmpty()} as a text message"
        return MessageProposalPlan(
            targetKey = "sms:${number.key}",
            summary = summary,
            argumentsJson = encodeArguments(arguments),
            description = description,
            recipientName = safeName,
            messageText = messageText,
        )
    }

    private fun routeName(route: PhoneRoute, appLabel: String): String {
        val base = slug(appLabel).ifEmpty { slug(route.app).ifEmpty { "chat" } }
        return when (route.kind) {
            PhoneRouteKind.SAVED -> "${base}_saved_link"
            PhoneRouteKind.ACTIVE -> "${base}_active"
            PhoneRouteKind.OTHER -> "${base}_route"
        }
    }

    private fun slug(text: String): String =
        text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun encodeArguments(arguments: Map<String, Any?>): String = JSONObject().apply {
        arguments.forEach { (key, value) -> if (value != null) put(key, value) }
    }.toString()

    @Suppress("TooGenericExceptionCaught") // a failed place lookup means no place call target was found
    private suspend fun findConfidentPlaceCall(location: String?, store: EntityStore): PlaceCallTarget? {
        val port = placeSearch ?: return null
        val query = location?.trim().orEmpty()
        if (query.isEmpty()) return null
        return try {
            searchConfidentPlace(port, query, store)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    /** Registers the matched place in [store], so "yes" calls its number by ref. */
    private suspend fun searchConfidentPlace(
        port: PlaceSearchPort,
        query: String,
        store: EntityStore,
    ): PlaceCallTarget? {
        val outcome = port.search(
            PlaceSearchRequest(query = query, near = PlaceNear.HERE, limit = CONFIDENT_PLACE_LIMIT),
        )
        val matches = outcome as? PlaceSearchOutcome.Matches ?: return null
        val place = confidentPlace(matches.places, query) ?: return null
        val phone = place.phone?.trim()?.takeIf { it.isNotEmpty() } ?: detailsPhone(port, place) ?: return null
        val name = place.name.trim().takeIf { it.isNotEmpty() } ?: return null
        val ref = store.allocate(EntityKind.PLACE)
        store.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(PROVENANCE_TOOL, PROVENANCE_MONITOR_BACKEND, 0L),
                name = ContextSanitizer.name(name).ifBlank { "?" },
                address = place.address,
                lat = place.lat,
                lon = place.lon,
                phone = phone,
                providerId = place.providerId,
            ),
        )
        return PlaceCallTarget(ref = ref.value, name = name, phone = phone)
    }

    /**
     * One confident match for [query] only: an exact venue name, or the unique result whose
     * name matches the venue named before the first comma of the location. A shared address is
     * not enough: any business at that street address would pass.
     */
    private fun confidentPlace(places: List<PlaceRecord>, query: String): PlaceRecord? {
        val normalizedQuery = normalizePlaceText(query)
        val exact = places.filter { normalizePlaceText(it.name) == normalizedQuery }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        val venueTokens = placeTokens(query.substringBefore(','))
        if (venueTokens.isEmpty()) return null
        val matching = places.filter { namesVenue(placeTokens(it.name), venueTokens) }
        return matching.singleOrNull()
    }

    /** A one-word name inside a longer text (a town, a street) does not name the venue. */
    private fun namesVenue(nameTokens: Set<String>, venueTokens: Set<String>): Boolean {
        if (nameTokens.containsAll(venueTokens)) return true
        return nameTokens.size > 1 && venueTokens.containsAll(nameTokens)
    }

    private fun placeTokens(text: String): Set<String> =
        text.lowercase(Locale.ROOT).split(PLACE_TOKEN_SPLIT).filter { it.isNotEmpty() }.toSet()

    private suspend fun detailsPhone(port: PlaceSearchPort, place: PlaceRecord): String? {
        val providerId = place.providerId ?: return null
        val details = port.details(
            PlaceDetailsRequest(
                providerId = providerId,
                name = place.name,
                address = place.address,
                lat = place.lat,
                lon = place.lon,
            ),
        )
        return (details as? PlaceDetailsOutcome.Found)?.place?.phone?.trim()?.takeIf { it.isNotEmpty() }
    }

    private data class EventPerson(val name: String, val contactRef: EntityRef?)

    private data class ResolvedOffer(
        val contactName: String,
        val plan: MessageProposalPlan?,
    )

    private data class LateAlertContext(
        val event: Entity.Event,
        val language: VoiceLanguage,
        val lateBy: Long,
        val now: Long,
        val alert: String,
        val baseTrigger: String,
        val thirdParty: Boolean = false,
        val untrustedBlocks: List<String> = emptyList(),
    )

    private data class PlaceCallTarget(val ref: String, val name: String, val phone: String)

    private data class OfferResolution(
        val plan: MessageProposalPlan?,
        val recipientName: String?,
        val contactExists: Boolean,
        val placeCall: PlaceCallTarget? = null,
    )

    private data class MessageProposalPlan(
        val targetKey: String,
        val summary: String,
        val argumentsJson: String,
        val description: String,
        val recipientName: String,
        val messageText: String,
    )

    private data class RegisteredProposal(val stagedId: String, val ref: String, val card: CardSpec?)

    /** Outcome of [registerMessageProposal]; [retryLater] marks a transient visible-confirmation refusal. */
    private data class ProposalRegistration(
        val registered: RegisteredProposal? = null,
        val retryLater: Boolean = false,
    )

    private data class ProposalContext(
        val plan: MessageProposalPlan,
        val registered: RegisteredProposal,
    )

    private data class RecomputeCache(
        val stamp: String,
        val atMs: Long,
        val etaMs: Long?,
    )
}
