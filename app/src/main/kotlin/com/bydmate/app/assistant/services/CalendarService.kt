package com.bydmate.app.assistant.services

import android.content.SharedPreferences
import android.util.Log
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteLabels
import com.bydmate.app.assistant.capabilities.calendar.EventPlace
import com.bydmate.app.assistant.capabilities.calendar.LeaveOutcome
import com.bydmate.app.assistant.capabilities.calendar.effectiveCalendarDetailLevel
import com.bydmate.app.assistant.capabilities.calendar.effectiveVisibleCalendarIds
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.CalendarTimeRules
import com.bydmate.app.assistant.ports.EventReadOutcome
import com.bydmate.app.assistant.ports.LeaveNotice
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.ReadEvent
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The head unit's calendar service (Section 4.4): reads from the phone through [CalendarPort],
 * cached-window queries over [LinkCalendarCache], leave-by enrichment through
 * [CalendarLeaveByResolver], and the `<context next>` snapshot for [UpcomingEventsSource].
 *
 * The snapshot covers the next [CONTEXT_WINDOW_MS] from the cache and is rebuilt when the cache
 * changes (link connect, 15-minute refresh, `calendar.changed`), with the leave-by of the next
 * [MAX_MONITORED_EVENTS] located events refreshed every [LEAVE_BY_REFRESH_MS] while the car is
 * powered ([powered] when wired; without it the ticker runs while the app runs). Paid travel
 * estimates are refreshed only while a consumer ([leaveByWanted]: leave alerts, running-late
 * offers, the briefing agenda or `<context next>`) will use them, and a failed attempt counts
 * as an attempt so it is not repeated on every rebuild or refresh tick: a forced refresh
 * retries a retryable failure only after [FAILED_RETRY_BACKOFF_MS] and a rejected HTTP 4xx
 * answer not until the event, its location or its inputs change (CAL-14, PRO-16). Snapshot
 * events are registered in the conversation's [EntityStore] by [upcoming] so the ref shown in
 * `<context next>` is the store's own ref and resolves identically through `calendar`,
 * `calendar_change`, `navigate`, `travel_time` and `show_card`. The snapshot is content from the
 * phone and is cleared with the rest of the link content on AV-16 ([clearLinkContent]).
 *
 * A rebuild publishes the event list first and the leave-by estimates afterwards, so consumers
 * can use the events without waiting for travel lookups; [rebuiltFromMs] says which cache state
 * the published list came from.
 *
 * Reads bound their enrichment to [AGENDA_ENRICH_BUDGET_MS], and to what is left of
 * [AGENDA_READ_DEADLINE_MS] since the read started, so a slow phone read, address lookup or
 * travel estimate cannot lose the agenda: events always come back, with leave-by only for what
 * was resolved in time or already held in the snapshot (CAL-13). All-day events get no leave-by
 * and use no lookup budget (CAL-12).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class CalendarService internal constructor(
    private val port: CalendarPort,
    private val cache: LinkCalendarCache,
    private val settings: AssistantSettings,
    private val phoneTime: PhoneTimeSource,
    private val contentGate: LinkContentGate,
    private val leaveBy: CalendarLeaveByResolver,
    private val powered: StateFlow<Boolean>? = null,
    private val scope: CoroutineScope? = null,
    /**
     * Off-switch policy (D-1): when the calendar permission is off the service skips phone
     * refresh and reads and clears its held snapshot. Null treats calendar as allowed for
     * direct test calls; Hilt always injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
) : CalendarReadPort, UpcomingEventsSource, LinkContentHolder {

    private val snapshotLock = Any()
    private val snapshotMutex = Mutex()
    private val startLock = Any()

    @Volatile
    private var started = false

    @Volatile
    private var contextSnapshot: List<SnapshotEvent> = emptyList()

    @Volatile
    private var snapshotLeave: Map<String, SnapshotLeave> = emptyMap()

    @Volatile
    private var snapshotBuiltAtMs: Long = 0L

    /** Counts snapshot clears, so a rebuild that was in flight during one publishes nothing. */
    private var clearGeneration = 0L

    private val mutableRebuiltFromMs = MutableStateFlow<Long?>(null)

    /**
     * The [LinkCalendarCache.updatedAtMs] the snapshot returned by [upcoming] was built from;
     * null before the first build and after a clear. It is set when the event list is published;
     * leave-by estimates for those events may still be on their way.
     */
    val rebuiltFromMs: StateFlow<Long?> = mutableRebuiltFromMs.asStateFlow()

    private val mutableLeaveTimesReadyFromMs = MutableStateFlow<Long?>(null)

    /**
     * The [LinkCalendarCache.updatedAtMs] whose snapshot has its leave-by estimates published,
     * failed lookups included; also set when no leave-by is wanted or no event has a place. Null
     * before the first build and after a clear.
     */
    val leaveTimesReadyFromMs: StateFlow<Long?> = mutableLeaveTimesReadyFromMs.asStateFlow()

    /**
     * Starts the snapshot collectors and registers with [LinkContentGate] for AV-16 clearing.
     * Idempotent; without a [scope] only the clearing registration is made.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this, PhoneContentKind.CALENDAR)
        val backgroundScope = scope ?: return
        settings.registerPhoneContentListener(visibilityListener)
        backgroundScope.launch {
            combine(cache.events, cache.calendars, cache.updatedAtMs) { _, _, updatedAt -> updatedAt }
                .collect { updatedAt ->
                    safely {
                        if (updatedAt == 0L || !allowsCalendar()) {
                            clearSnapshot()
                        } else {
                            rebuildSnapshot(forceTravel = false)
                        }
                    }
                }
        }
        backgroundScope.launch {
            while (isActive) {
                delay(LEAVE_BY_REFRESH_MS)
                if (isPowered() && cache.updatedAtMs.value != 0L && leaveByWanted()) {
                    safely { rebuildSnapshot(forceTravel = true) }
                }
            }
        }
    }

    /** True while the driver allows phone calendar content (D-1); assumed for direct constructions. */
    private fun allowsCalendar(): Boolean = phoneContent?.allows(PhoneContentKind.CALENDAR) ?: true

    /**
     * True while some consumer will use the computed leave-by (CAL-14, PRO-16): leave alerts,
     * running-late offers, the drive-start briefing's agenda or `<context next>`. Unreadable
     * settings return false so they never trigger paid requests.
     */
    @Suppress("TooGenericExceptionCaught") // unreadable settings never trigger paid requests
    private fun leaveByWanted(): Boolean = try {
        settings.calendarContextNext() ||
            settings.proactiveLeave() ||
            settings.proactiveLate() ||
            (settings.proactiveBriefing() != ProactiveBriefing.OFF &&
                BriefingItem.AGENDA in settings.proactiveBriefingItems())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "calendar settings read failed: ${error.javaClass.simpleName}")
        false
    }

    /**
     * Rebuilds the snapshot when the visible calendars change so hiding a calendar removes its
     * events from `<context next>` at once (SET-19); the read-time filter in [upcoming] already
     * hides it before this rebuild lands.
     */
    private val visibilityListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AssistantSettings.KEY_CALENDAR_VISIBLE_IDS) {
            scope?.launch {
                safely {
                    if (allowsCalendar()) rebuildSnapshot(forceTravel = false) else clearSnapshot()
                }
            }
        }
    }

    /** True while the car is powered; assumed while no ignition flow is wired. */
    private fun isPowered(): Boolean = powered?.value ?: true

    /** The phone's calendar zone from [PhoneTimeSource] (D-4, CAL-16). */
    override fun phoneZone(): ZoneId = phoneTime.calendarZone()

    /**
     * The effective detail level of [calendarId] (D-13, G6): a stored level wins; an unconfigured
     * id on a restricted account starts as busy (see [effectiveCalendarDetailLevel]).
     */
    override fun detailLevel(calendarId: String?): CalendarDetailLevel =
        effectiveCalendarDetailLevel(settings, calendarId, cache.calendars.value)

    /**
     * The phone's calendars, with writability and visibility flags. With the calendar switch off
     * (D-1) the port is not called and the list is empty.
     */
    override suspend fun calendars(): LinkResult<List<PhoneCalendar>> =
        if (allowsCalendar()) port.calendars() else LinkResult.Ok(emptyList())

    /** The cached phone calendars used for read-side detail levels and labels without a port read. */
    override fun cachedCalendars(): List<PhoneCalendar> = cache.calendars.value

    /** The visible calendars the phone still has (empty: all of them); see [effectiveVisibleCalendarIds]. */
    internal fun visibleCalendarIds(): Set<String> =
        effectiveVisibleCalendarIds(settings.calendarVisibleIds(), cache.calendars.value)

    /** The distinct label of a cached calendar (CAL-08), or null when the cache does not list it. */
    fun calendarName(calendarId: String): String? =
        CalendarWriteLabels.labelFor(cache.calendars.value, calendarId)

    /**
     * The snapshot events registered in [store] for `<context next>`: each snapshot event is
     * mapped into the conversation's [EntityStore] (reusing its stored ref for the same event
     * instance), so the ref the assembler renders is the ref every other tool resolves. Requests
     * a throttled cache refresh when nothing is cached yet.
     */
    override fun upcoming(nowMs: Long, store: EntityStore): List<Entity.Event> {
        if (!allowsCalendar()) return emptyList()
        val visible = visibleCalendarIds()
        val snapshot = contextSnapshot.filter { visible.isEmpty() || it.phone.calendarId in visible }
        if (snapshot.isEmpty()) {
            if (cache.updatedAtMs.value == 0L) cache.requestRefresh()
            return emptyList()
        }
        val leaves = snapshotLeave
        return snapshot.map { entry -> snapshotEvent(entry, leaves, store) }
    }

    /**
     * Without a conversation [EntityStore] the snapshot events are not returned: their refs
     * cannot be allocated outside a conversation, and fabricated refs would collide with it.
     * The assembler passes the store through [upcoming] whenever a conversation exists.
     */
    override fun upcoming(nowMs: Long): List<Entity.Event> {
        if (!allowsCalendar()) return emptyList()
        if (contextSnapshot.isEmpty() && cache.updatedAtMs.value == 0L) cache.requestRefresh()
        return emptyList()
    }

    private fun snapshotEvent(
        entry: SnapshotEvent,
        leaves: Map<String, SnapshotLeave>,
        store: EntityStore,
    ): Entity.Event {
        val base = CalendarEventMapper.map(
            phone = entry.phone,
            calendarName = entry.calendarName,
            store = store,
            turnId = 0L,
        )
        val leave = eventInstanceKey(base)?.let(leaves::get)
            ?.takeIf { it.startMs == base.startMs && it.location == base.location }
        val event = if (leave == null) {
            base
        } else {
            base.copy(lat = leave.lat, lon = leave.lon, leaveByMs = leave.leaveByMs, travelMin = leave.travelMin)
        }
        store.put(event)
        return event
    }

    /** Refreshes the cache from the phone now and rebuilds the snapshot; true when it answered. */
    suspend fun refreshNow(): Boolean {
        if (!allowsCalendar()) return false
        val refreshed = cache.refresh()
        safely { rebuildSnapshot(forceTravel = false) }
        return refreshed
    }

    /**
     * Reads the agenda in `[fromMs, toMs]`: events visible in the settings, excluding declined,
     * cancelled and non-calendar items, filtered by [query], sorted by day with all-day events
     * first within a day (CAL-18) and matched to the window per LP.8 (CAL-01). The first
     * [limit] events are registered in [store] and enriched with their place and leave-by
     * until the enrichment deadline; whatever did not finish in time still returns, with the
     * snapshot's leave-by when it has one (CAL-13). Per read, at most [AGENDA_LIVE_TRAVEL_LIMIT] live travel estimates
     * (attempts count, not only successes) and at most [AGENDA_GEOCODE_LIMIT] geocode lookups
     * are made, and events already started are not resolved. All-day events are never resolved
     * and spend no lookup budget (CAL-12). [total] is the number of matching events.
     */
    @Suppress("LongParameterList") // the window, filter, cap, entity context and turn are distinct inputs
    override suspend fun readAgenda(
        fromMs: Long,
        toMs: Long,
        query: String?,
        limit: Int,
        store: EntityStore,
        turnId: Long,
    ): AgendaOutcome {
        if (!allowsCalendar()) return AgendaOutcome.Events(emptyList(), total = 0, notices = emptySet())
        val startedMs = phoneTime.elapsedRealtimeMs()
        val events = when (val result = queryEvents(fromMs, toMs, query)) {
            is LinkResult.Ok -> result.value
            is LinkResult.Err -> return AgendaOutcome.Failure(result.failure)
        }
        val nowMs = phoneTime.phoneNowMs()
        val shown = events.take(limit)
        val mapped = shown.map { phone -> CalendarEventMapper.map(phone, calendarName(phone.calendarId), store, turnId) }
        val enriched = enrichWithinBudget(mapped, nowMs, enrichDeadlineMs(startedMs))
        val notices = LinkedHashSet<LeaveNotice>()
        val out = ArrayList<ReadEvent>(mapped.size)
        for (index in mapped.indices) {
            val entry = enriched[index] ?: fromSnapshot(mapped[index], nowMs)
                ?: Enriched(mapped[index], trafficNow = false, notice = null)
            entry.notice?.let(notices::add)
            store.put(entry.event)
            out.add(ReadEvent(entry.event, entry.trafficNow, entry.notice))
        }
        return AgendaOutcome.Events(out, total = events.size, notices = notices)
    }

    /**
     * The elapsed-realtime instant enrichment must end for a read that started at [startedMs]:
     * [AGENDA_ENRICH_BUDGET_MS] from now, but never past [AGENDA_READ_DEADLINE_MS] after the start.
     */
    private fun enrichDeadlineMs(startedMs: Long): Long =
        minOf(phoneTime.elapsedRealtimeMs() + AGENDA_ENRICH_BUDGET_MS, startedMs + AGENDA_READ_DEADLINE_MS)

    /**
     * Enriches [mapped] until the shared [deadlineMs] (CAL-13), so a hanging address lookup or
     * travel port leaves the later events unenriched instead of cancelling the read. Each entry's
     * index aligns with [mapped]; null means not finished.
     */
    private suspend fun enrichWithinBudget(
        mapped: List<Entity.Event>,
        nowMs: Long,
        deadlineMs: Long,
    ): Array<Enriched?> {
        val out = arrayOfNulls<Enriched>(mapped.size)
        var travelBudget = AGENDA_LIVE_TRAVEL_LIMIT
        var geocodeBudget = AGENDA_GEOCODE_LIMIT
        for (index in mapped.indices) {
            val result = enrichOneWithinBudget(
                base = mapped[index],
                nowMs = nowMs,
                deadlineMs = deadlineMs,
                allowLiveTravel = travelBudget > 0,
                allowGeocode = geocodeBudget > 0,
            ) ?: break
            if (result.travelAttempted) travelBudget -= 1
            if (result.geocoded) geocodeBudget -= 1
            out[index] = result
        }
        return out
    }

    /**
     * Enriches one event under [deadlineMs]; null when the time is spent. A lookup that throws
     * returns the event unenriched and counts against both lookup budgets, so the later events are
     * still enriched.
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList") // a failed lookup never loses the agenda
    private suspend fun enrichOneWithinBudget(
        base: Entity.Event,
        nowMs: Long,
        deadlineMs: Long,
        allowLiveTravel: Boolean,
        allowGeocode: Boolean,
        resolvePast: Boolean = false,
    ): Enriched? {
        val remainingMs = deadlineMs - phoneTime.elapsedRealtimeMs()
        if (remainingMs <= 0L) return null
        return try {
            withTimeoutOrNull(remainingMs) {
                enrich(
                    base = base,
                    nowMs = nowMs,
                    allowLiveTravel = allowLiveTravel,
                    allowGeocode = allowGeocode,
                    resolvePast = resolvePast,
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "calendar enrich failed: ${error.javaClass.simpleName}")
            Enriched(
                event = base,
                trafficNow = false,
                notice = null,
                travelAttempted = allowLiveTravel,
                geocoded = allowGeocode,
            )
        }
    }

    /**
     * Reads one event by [ref] from the phone, keeping the ref, and enriches it with its place
     * and leave-by. [details] asks the phone for the notes; the event is then third-party text
     * too (the caller marks the result untrusted). Returns [EventReadOutcome.None] when the ref
     * is unknown or the phone answers `not_found`.
     */
    override suspend fun readEvent(
        ref: EntityRef,
        store: EntityStore,
        turnId: Long,
        details: Boolean,
    ): EventReadOutcome {
        if (!allowsCalendar()) return EventReadOutcome.None
        val startedMs = phoneTime.elapsedRealtimeMs()
        val base = store.event(ref) ?: return EventReadOutcome.None
        val eventId = base.eventId
            ?: return EventReadOutcome.Found(ReadEvent(base, trafficNow = false, notice = null))
        val phone = when (val result = port.event(eventId, instanceBeginMs = base.instanceBeginMs, notes = details)) {
            is LinkResult.Ok -> result.value
            is LinkResult.Err -> {
                if (result.failure.status == LinkStatus.NOT_FOUND) return EventReadOutcome.None
                return EventReadOutcome.Failure(result.failure)
            }
        }
        val mapped = CalendarEventMapper.map(
            phone = phone,
            calendarName = calendarName(phone.calendarId) ?: base.calendar,
            store = store,
            turnId = turnId,
            existing = ref,
        )
        val nowMs = phoneTime.phoneNowMs()
        val enriched = enrichOneWithinBudget(
            base = mapped,
            nowMs = nowMs,
            deadlineMs = enrichDeadlineMs(startedMs),
            allowLiveTravel = true,
            allowGeocode = true,
            resolvePast = true,
        ) ?: fromSnapshot(mapped, nowMs) ?: Enriched(mapped, trafficNow = false, notice = null)
        store.put(enriched.event)
        return EventReadOutcome.Found(ReadEvent(enriched.event, enriched.trafficNow, enriched.notice))
    }

    override fun clearLinkContent() {
        clearSnapshot()
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        val builtAt = snapshotBuiltAtMs
        if (builtAt != 0L && nowWallMs - builtAt > maxAgeMs) clearSnapshot()
    }

    private suspend fun rebuildSnapshot(forceTravel: Boolean): Unit = snapshotMutex.withLock {
        val generation = synchronized(snapshotLock) { clearGeneration }
        val updatedAtMs = cache.updatedAtMs.value
        if (!allowsCalendar() || updatedAtMs == 0L) {
            clearSnapshot()
            return@withLock
        }
        val zone = phoneZone()
        val nowMs = phoneTime.phoneNowMs()
        val visible = visibleCalendarIds()
        val phones = cache.events.value
            .asSequence()
            .filter { visible.isEmpty() || it.calendarId in visible }
            .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
            .filter { it.kind == PhoneItemKind.EVENT }
            .filter { it.beginMs in nowMs..(nowMs + CONTEXT_WINDOW_MS) }
            .sortedWith(agendaOrder(zone))
            .take(CONTEXT_EVENT_LIMIT)
            .toList()
        val entries = phones.map { phone -> SnapshotEvent(phone, calendarName(phone.calendarId)) }
        val wantsLeave = leaveByWanted()
        val published = publishSnapshot(generation, updatedAtMs, entries, if (wantsLeave) null else emptyMap())
        if (!published || !wantsLeave) return@withLock
        val leaves = buildSnapshotLeave(phones, nowMs, forceTravel, generation)
        publishSnapshot(generation, updatedAtMs, entries, leaves)
    }

    private fun isCleared(generation: Long): Boolean = synchronized(snapshotLock) { generation != clearGeneration }

    /**
     * Publishes [entries] built from the cache state [updatedAtMs], with [leaves], which completes
     * that state's leave times, or, when null, with the estimates already held while the new ones
     * are still on their way. Returns false, publishing nothing, when the snapshot was cleared
     * since [generation] was read.
     */
    private fun publishSnapshot(
        generation: Long,
        updatedAtMs: Long,
        entries: List<SnapshotEvent>,
        leaves: Map<String, SnapshotLeave>?,
    ): Boolean {
        synchronized(snapshotLock) {
            if (generation != clearGeneration) return false
            leaves?.let { snapshotLeave = it }
            contextSnapshot = entries
            snapshotBuiltAtMs = phoneTime.phoneNowMs()
            mutableRebuiltFromMs.value = updatedAtMs
            if (leaves != null) mutableLeaveTimesReadyFromMs.value = updatedAtMs
        }
        return true
    }

    /**
     * Recomputes leave-by for the next [MAX_MONITORED_EVENTS] located timed events (CAL-12)
     * ahead of [nowMs]. Every attempt is stored, failures included, and a rebuild reuses it
     * instead of retrying. A forced refresh keeps a failed entry until its [retryBackoffMs] has
     * passed since the attempt, and keeps a terminal failure (a rejected HTTP 4xx answer) until
     * the event, its location or its inputs change (CAL-14); a successful entry is refreshed. A
     * failed refresh keeps the resolved place and the last leave time. A lookup that throws or
     * times out is a failed attempt. No further lookup is made once the snapshot was cleared since
     * [generation] was read.
     */
    private suspend fun buildSnapshotLeave(
        phones: List<PhoneEvent>,
        nowMs: Long,
        forceTravel: Boolean,
        generation: Long,
    ): Map<String, SnapshotLeave> {
        val out = HashMap<String, SnapshotLeave>()
        val monitored = phones
            .filter { phone -> isLocated(phone) && phone.beginMs > nowMs }
            .take(MAX_MONITORED_EVENTS)
        for (phone in monitored) {
            if (isCleared(generation)) break
            val key = "${phone.eventId}@${phone.beginMs}"
            val location = locationOf(phone)
            val previous = snapshotLeaveFor(key)
                ?.takeIf { it.startMs == phone.beginMs && it.location == location }
            val entry = if (previous != null && keepPreviousLeave(previous, nowMs, forceTravel)) {
                previous
            } else {
                attemptLeave(phone, location, nowMs, previous, generation)
            }
            out[key] = entry
        }
        return out
    }

    /** [computeSnapshotLeave] within its time budget; a lookup that throws or times out is a failed attempt. */
    @Suppress("TooGenericExceptionCaught") // a failed lookup must not keep the leave times from being published
    private suspend fun attemptLeave(
        phone: PhoneEvent,
        location: String?,
        nowMs: Long,
        previous: SnapshotLeave?,
        generation: Long,
    ): SnapshotLeave = try {
        withTimeoutOrNull(AGENDA_ENRICH_BUDGET_MS) {
            computeSnapshotLeave(phone, location, nowMs, previous, generation)
        } ?: attemptedLeave(phone, location, previous, nowMs)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "calendar leave lookup failed: ${error.javaClass.simpleName}")
        attemptedLeave(phone, location, previous, nowMs)
    }

    /**
     * True when [previous] is reused instead of making another paid attempt: on a cache rebuild
     * always, so a recorded failure waits for the event, its location or its inputs to change;
     * on a forced refresh a successful entry is refreshed while a failed one waits for its
     * [retryBackoffMs] since [previous]'s attempt, or for its inputs to change when the failure
     * was terminal (CAL-14).
     */
    private fun keepPreviousLeave(previous: SnapshotLeave, nowMs: Long, forceTravel: Boolean): Boolean {
        if (!forceTravel) return true
        if (!previous.failed) return previous.leaveByMs == null
        return previous.terminal || nowMs - previous.attemptedAtMs < retryBackoffMs(previous)
    }

    /**
     * How long the failed attempt [previous] stands: an unlocated address is retried soon, because
     * one moment without data looks the same as an unknown address; a failed travel estimate
     * waits for [FAILED_RETRY_BACKOFF_MS].
     */
    private fun retryBackoffMs(previous: SnapshotLeave): Long =
        if (previous.notice == LeaveNotice.LOCATION_UNRESOLVED) {
            CalendarLeaveByResolver.UNRESOLVED_CACHE_TTL_MS
        } else {
            FAILED_RETRY_BACKOFF_MS
        }

    /**
     * Records a failed attempt at [nowMs], keeping any previous resolved place and leave time
     * (CAL-14). [terminal] marks a failure that cannot succeed until the event, its location
     * or its inputs change (an HTTP 4xx answer).
     */
    private fun attemptedLeave(
        phone: PhoneEvent,
        location: String?,
        previous: SnapshotLeave?,
        nowMs: Long,
        terminal: Boolean = false,
    ): SnapshotLeave = SnapshotLeave(
        startMs = phone.beginMs,
        location = location,
        lat = previous?.lat,
        lon = previous?.lon,
        leaveByMs = previous?.leaveByMs,
        travelMin = previous?.travelMin,
        trafficNow = previous?.trafficNow ?: false,
        notice = previous?.notice,
        attemptedAtMs = nowMs,
        failed = true,
        terminal = terminal,
    )

    /**
     * Resolves the place and asks for the leave-by travel estimate of one monitored event,
     * keeping any previous resolved place and leave time; every way out that yields no usable
     * leave-by stores a failed attempt, terminal for an online or placeless event and for an
     * HTTP 4xx travel failure (CAL-14).
     */
    private suspend fun computeSnapshotLeave(
        phone: PhoneEvent,
        location: String?,
        nowMs: Long,
        previous: SnapshotLeave?,
        generation: Long,
    ): SnapshotLeave {
        val cachedPlace = previous?.let { prev ->
            if (prev.location == location && prev.lat != null && prev.lon != null) {
                EventPlace.Resolved(prev.lat, prev.lon, location.orEmpty())
            } else {
                null
            }
        }
        val place = cachedPlace ?: when (val resolution = leaveBy.resolvePlace(location, phone.online)) {
            is EventPlace.Resolved -> resolution
            EventPlace.Unresolved -> return attemptedLeave(phone, location, previous, nowMs).copy(
                notice = LeaveNotice.LOCATION_UNRESOLVED,
            )
            EventPlace.Online, EventPlace.NoLocation ->
                return attemptedLeave(phone, location, previous, nowMs, terminal = true)
        }
        val cachedEvent = attemptedLeave(phone, location, previous, nowMs)
            .copy(lat = place.lat, lon = place.lon)
        if (isCleared(generation)) return cachedEvent
        return when (val outcome = leaveBy.leaveBy(phone.beginMs, place, nowMs)) {
            is LeaveOutcome.Computed -> cachedEvent.copy(
                leaveByMs = outcome.leaveByMs,
                travelMin = outcome.travelMin,
                trafficNow = outcome.trafficNow,
                notice = null,
                failed = false,
                terminal = false,
            )
            LeaveOutcome.NoMapsKey -> cachedEvent.copy(notice = LeaveNotice.NO_MAPS_KEY)
            LeaveOutcome.Unavailable -> cachedEvent.copy(notice = null)
            LeaveOutcome.ClientError -> cachedEvent.copy(notice = null, terminal = true)
        }
    }

    private suspend fun queryEvents(fromMs: Long, toMs: Long, query: String?): LinkResult<List<PhoneEvent>> {
        val zone = phoneTime.calendarZone()
        val endMs = minOf(toMs, fromMs + AssistantContract.CALENDAR_WINDOW_MAX_MS)
        val visible = visibleCalendarIds()
        val raw: List<PhoneEvent> = if (cacheCovers(fromMs, endMs)) {
            cache.events.value
        } else {
            val result = port.events(
                CalendarEventsQuery(
                    fromMs = fromMs,
                    toMs = endMs,
                    tz = zone.id,
                    calendarIds = visible.takeIf { it.isNotEmpty() }?.toList(),
                    limit = AssistantContract.CALENDAR_EVENTS_LIMIT_MAX,
                ),
            )
            when (result) {
                is LinkResult.Ok -> result.value.events
                is LinkResult.Err -> return LinkResult.Err(result.failure)
            }
        }
        val tokens = query?.trim()?.lowercase(Locale.ROOT)?.split(TOKEN_SPLIT)
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val filtered = raw
            .filter { visible.isEmpty() || it.calendarId in visible }
            .filter { CalendarTimeRules.matchesWindow(it.beginMs, it.endMs, it.allDay, fromMs, endMs, zone) }
            .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
            .filter { it.kind != PhoneItemKind.OTHER }
            .filter { matchesQuery(it, tokens, zone) }
            .sortedWith(agendaOrder(zone))
        return LinkResult.Ok(filtered)
    }

    private fun cacheCovers(fromMs: Long, toMs: Long): Boolean {
        val updatedAt = cache.updatedAtMs.value
        if (updatedAt == 0L) return false
        val nowMs = phoneTime.phoneNowMs()
        val ageMs = (nowMs - updatedAt).coerceAtLeast(0L)
        val cacheStartMs = nowMs - ageMs
        return fromMs >= cacheStartMs && toMs <= cacheStartMs + LinkCalendarCache.HORIZON_MS
    }

    /**
     * True when every token of the query matches the event's projected view at its calendar's
     * detail level (D-13): only the title, place and people the projection shows can match, so
     * a `busy` event matches only its generic `Busy` label and a `time and place` event never
     * matches its hidden title.
     */
    private fun matchesQuery(event: PhoneEvent, tokens: List<String>, zone: ZoneId): Boolean {
        if (tokens.isEmpty()) return true
        val projected = CalendarEventMapper.project(event, detailLevel(event.calendarId), zone)
        val haystack = projectedSearchFields(projected).map { it.lowercase(Locale.ROOT) }
        return tokens.all { token -> haystack.any { it.contains(token) } }
    }

    /** Text [projected] shows: `Busy` at `busy`, the title at `full`, the place and, at `full`, people. */
    private fun projectedSearchFields(projected: ProjectedEvent): List<String> = buildList {
        projected.title?.let(::add)
        if (projected.isBusyOnly) add(ProjectedEvent.BUSY_LABEL)
        projected.location?.let(::add)
        projected.organizerName?.let(::add)
        projected.attendees.forEach { attendee -> attendee.name.takeIf { it.isNotBlank() }?.let(::add) }
    }

    private suspend fun enrich(
        base: Entity.Event,
        nowMs: Long,
        allowLiveTravel: Boolean,
        allowGeocode: Boolean,
        resolvePast: Boolean = true,
    ): Enriched {
        if (base.allDay || base.online) return Enriched(base, trafficNow = false, notice = null)
        fromSnapshot(base, nowMs)?.let { return it }
        if (!resolvePast && base.startMs <= nowMs) return Enriched(base, trafficNow = false, notice = null)
        val resolution = leaveBy.resolvePlace(base.location, online = false, allowGeocode = allowGeocode)
        return when (val place = resolution.place) {
            EventPlace.NoLocation -> Enriched(base, trafficNow = false, notice = null)
            EventPlace.Unresolved -> Enriched(
                event = base,
                trafficNow = false,
                notice = if (resolution.deferred) LeaveNotice.LOCATION_DEFERRED else LeaveNotice.LOCATION_UNRESOLVED,
                geocoded = resolution.geocoded,
            )
            EventPlace.Online -> Enriched(base.copy(online = true), trafficNow = false, notice = null)
            is EventPlace.Resolved -> enrichResolved(base, place, nowMs, allowLiveTravel, resolution.geocoded)
        }
    }

    /**
     * [base] enriched from the snapshot's estimate for the same event instance and location, or
     * null when there is none, or only a failure without a leave time whose retry is due.
     */
    private fun fromSnapshot(base: Entity.Event, nowMs: Long): Enriched? {
        val cached = eventInstanceKey(base)?.let(::snapshotLeaveFor)
            ?.takeIf { it.startMs == base.startMs && it.location == base.location }
            ?: return null
        val retryDue = cached.failed && !cached.terminal && cached.leaveByMs == null &&
            nowMs - cached.attemptedAtMs >= retryBackoffMs(cached)
        if (retryDue) return null
        return Enriched(
            event = base.copy(
                lat = cached.lat,
                lon = cached.lon,
                leaveByMs = cached.leaveByMs,
                travelMin = cached.travelMin,
            ),
            trafficNow = cached.trafficNow,
            notice = cached.notice,
        )
    }

    private suspend fun enrichResolved(
        base: Entity.Event,
        place: EventPlace.Resolved,
        nowMs: Long,
        allowLiveTravel: Boolean,
        geocoded: Boolean,
    ): Enriched {
        val located = base.copy(lat = place.lat, lon = place.lon)
        if (!allowLiveTravel || base.startMs <= nowMs) {
            return Enriched(located, trafficNow = false, notice = null, geocoded = geocoded)
        }
        return when (val outcome = leaveBy.leaveBy(base.startMs, place, nowMs)) {
            is LeaveOutcome.Computed -> Enriched(
                event = located.copy(leaveByMs = outcome.leaveByMs, travelMin = outcome.travelMin),
                trafficNow = outcome.trafficNow,
                notice = null,
                travelAttempted = true,
                geocoded = geocoded,
            )
            LeaveOutcome.NoMapsKey ->
                Enriched(located, trafficNow = false, notice = LeaveNotice.NO_MAPS_KEY, geocoded = geocoded)
            LeaveOutcome.Unavailable, LeaveOutcome.ClientError ->
                Enriched(located, trafficNow = false, notice = null, travelAttempted = true, geocoded = geocoded)
        }
    }

    /** The event's location text as [CalendarEventMapper] stores it; leaves are keyed by it (CAL-15). */
    private fun locationOf(phone: PhoneEvent): String? =
        phone.location?.trim()?.takeIf { it.isNotEmpty() }?.let(ContextSanitizer::location)

    /** Located, timed events only: all-day items get no leave-by and no lookup (CAL-12); D-11 online rule. */
    private fun isLocated(phone: PhoneEvent): Boolean =
        !phone.allDay && !phone.location.isNullOrBlank() &&
            !CalendarLeaveByResolver.isOnline(phone.location, phone.online)

    private fun snapshotLeaveFor(key: String): SnapshotLeave? = synchronized(snapshotLock) { snapshotLeave[key] }

    private fun clearSnapshot() {
        synchronized(snapshotLock) {
            clearGeneration += 1
            snapshotLeave = emptyMap()
            contextSnapshot = emptyList()
            snapshotBuiltAtMs = 0L
            mutableLeaveTimesReadyFromMs.value = null
            mutableRebuiltFromMs.value = null
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failed snapshot rebuild is logged; the next tick retries
    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "calendar refresh failed: ${error.javaClass.simpleName}")
        }
    }

    /** One snapshot event: its phone occurrence and the sanitized calendar name. */
    private data class SnapshotEvent(val phone: PhoneEvent, val calendarName: String?)

    /** Leave-by and place of one snapshot event, keyed by the event instance key. */
    private data class SnapshotLeave(
        val startMs: Long,
        /** Location text the attempt was made for; cached coordinates are reused only when it matches (CAL-15). */
        val location: String?,
        val lat: Double?,
        val lon: Double?,
        val leaveByMs: Long?,
        val travelMin: Int?,
        val trafficNow: Boolean,
        /** Why leave-by is missing, when a reason is reportable (unresolved place, no key). */
        val notice: LeaveNotice?,
        /** Phone-clock time of the last attempt, for the failed-refresh backoff (CAL-14). */
        val attemptedAtMs: Long = 0L,
        /** True when the last attempt produced no usable leave-by. */
        val failed: Boolean = false,
        /** True when repeating the attempt cannot succeed until the inputs change (HTTP 4xx, CAL-14). */
        val terminal: Boolean = false,
    )

    /**
     * An enriched read event; [travelAttempted] is true when a live travel estimate was
     * attempted now (successful or not, CAL-14) and [geocoded] when resolving its place called
     * the geocoder.
     */
    private data class Enriched(
        val event: Entity.Event,
        val trafficNow: Boolean,
        val notice: LeaveNotice?,
        val travelAttempted: Boolean = false,
        val geocoded: Boolean = false,
    )

    companion object {
        private const val TAG = "CalendarService"

        /** Window of the `<context next>` snapshot (Section 4.4.3: within 3 hours). */
        const val CONTEXT_WINDOW_MS: Long = 3 * 60 * 60_000L

        /** Most events held in the snapshot (the agenda cap of Section 4.4.3). */
        const val CONTEXT_EVENT_LIMIT: Int = 8

        /** How many upcoming located events get a monitored leave-by (Section 4.4.4). */
        const val MAX_MONITORED_EVENTS: Int = 2

        /** How often the monitored leave-by estimates are refreshed while the car is powered. */
        const val LEAVE_BY_REFRESH_MS: Long = 10 * 60_000L

        /**
         * How long a failed leave-by attempt is kept before a forced refresh retries it
         * (CAL-14): longer than [LEAVE_BY_REFRESH_MS] and the 60-second travel cache, so a
         * failure after a success is not recomputed on every ten-minute tick.
         */
        const val FAILED_RETRY_BACKOFF_MS: Long = 30 * 60_000L

        /**
         * Time one read may spend on place and travel enrichment (CAL-13); the rest of the
         * tool timeout stays for the read itself so the events always come back.
         */
        const val AGENDA_ENRICH_BUDGET_MS: Long = 3_000L

        /**
         * Time after a read started by which enrichment must be over, one second inside the
         * 6-second timeout of the `calendar` tool.
         */
        const val AGENDA_READ_DEADLINE_MS: Long = 5_000L

        /** Live travel estimates one agenda read may attempt beyond the snapshot cache. */
        const val AGENDA_LIVE_TRAVEL_LIMIT: Int = 2

        /** Geocode lookups one agenda read may make (results are cached by [CalendarLeaveByResolver]). */
        const val AGENDA_GEOCODE_LIMIT: Int = 2

        private val TOKEN_SPLIT = Regex("""\s+""")

        /** Events ordered by day in [zone], all-day items first within a day, then by start (CAL-18). */
        private fun agendaOrder(zone: ZoneId): Comparator<PhoneEvent> =
            compareBy<PhoneEvent> { eventDay(it, zone) }
                .thenBy { if (it.allDay) 0 else 1 }
                .thenBy { it.beginMs }

        private fun eventDay(event: PhoneEvent, zone: ZoneId): LocalDate =
            if (event.allDay) {
                CalendarTimeRules.utcDateOf(event.beginMs)
            } else {
                CalendarTimeRules.localDateOf(event.beginMs, zone)
            }
    }
}
