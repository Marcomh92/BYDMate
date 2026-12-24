package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.EventPlace
import com.bydmate.app.assistant.capabilities.calendar.LeaveOutcome
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.EventReadOutcome
import com.bydmate.app.assistant.ports.LeaveNotice
import com.bydmate.app.assistant.ports.ReadEvent
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneSelfStatus
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The head unit's calendar service (Section 4.4): reads from the phone through [CalendarPort],
 * cached-window queries over [LinkCalendarCache], leave-by enrichment through
 * [CalendarLeaveByResolver], and the `<context next>` snapshot for [UpcomingEventsSource].
 *
 * The snapshot covers the next [CONTEXT_WINDOW_MS] from the cache and is rebuilt when the cache
 * changes (link connect, 15-minute refresh, `calendar.changed`), with the leave-by of the next
 * [MAX_MONITORED_EVENTS] located events refreshed every [LEAVE_BY_REFRESH_MS] while the car is
 * powered ([powered] when wired; without it the ticker runs while the app runs). Snapshot events
 * are registered in the conversation's [EntityStore] by [upcoming] so the ref shown in
 * `<context next>` is the store's own ref and resolves identically through `calendar`,
 * `calendar_change`, `navigate`, `travel_time` and `show_card`. The snapshot is content from the
 * phone and is cleared with the rest of the link content on AV-16 ([clearLinkContent]).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class CalendarService internal constructor(
    private val port: CalendarPort,
    private val cache: LinkCalendarCache,
    private val settings: AssistantSettings,
    private val clockSync: LinkClockSync,
    private val contentGate: LinkContentGate,
    private val leaveBy: CalendarLeaveByResolver,
    private val powered: StateFlow<Boolean>? = null,
    private val scope: CoroutineScope? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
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

    /**
     * Starts the snapshot collectors and registers with [LinkContentGate] for AV-16 clearing.
     * Idempotent; without a [scope] only the clearing registration is made.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this)
        val backgroundScope = scope ?: return
        backgroundScope.launch {
            combine(cache.events, cache.calendars, cache.updatedAtMs) { _, _, updatedAt -> updatedAt }
                .collect { updatedAt ->
                    safely {
                        if (updatedAt == 0L) clearSnapshot() else rebuildSnapshot(forceTravel = false)
                    }
                }
        }
        backgroundScope.launch {
            while (isActive) {
                delay(LEAVE_BY_REFRESH_MS)
                if (isPowered() && cache.updatedAtMs.value != 0L) safely { rebuildSnapshot(forceTravel = true) }
            }
        }
    }

    /** True while the car is powered; assumed while no ignition flow is wired. */
    private fun isPowered(): Boolean = powered?.value ?: true

    /** The phone's time zone when the link reported one; the car's zone otherwise. */
    override fun phoneZone(): ZoneId =
        clockSync.phoneTz()?.let { tz -> runCatching { ZoneId.of(tz) }.getOrNull() } ?: ZoneId.systemDefault()

    /** The detail level chosen for [calendarId]; full when none is configured. */
    override fun detailLevel(calendarId: String?): CalendarDetailLevel =
        calendarId?.let { settings.calendarDetailLevels()[it] } ?: CalendarDetailLevel.FULL

    /** The phone's calendars, with writability and visibility flags. */
    override suspend fun calendars(): LinkResult<List<PhoneCalendar>> = port.calendars()

    /** The sanitized name of a cached calendar, or null when the cache does not list it. */
    fun calendarName(calendarId: String): String? =
        cache.calendars.value.firstOrNull { it.calendarId == calendarId }?.name?.let(ContextSanitizer::name)

    /**
     * The snapshot events registered in [store] for `<context next>`: each snapshot event is
     * mapped into the conversation's [EntityStore] (reusing its stored ref for the same event
     * instance), so the ref the assembler renders is the ref every other tool resolves. Requests
     * a throttled cache refresh when nothing is cached yet.
     */
    override fun upcoming(nowMs: Long, store: EntityStore): List<Entity.Event> {
        val snapshot = contextSnapshot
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
        val leave = eventInstanceKey(base)?.let(leaves::get)?.takeIf { it.startMs == base.startMs }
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
        val refreshed = cache.refresh()
        safely { rebuildSnapshot(forceTravel = false) }
        return refreshed
    }

    /**
     * Reads the agenda in `[fromMs, toMs]`: events visible in the settings, excluding declined,
     * cancelled and non-calendar items, filtered by [query], sorted by start with all-day first.
     * The first [limit] events are registered in [store] and enriched with their place and
     * leave-by. Per read, at most [AGENDA_LIVE_TRAVEL_LIMIT] live travel estimates and at most
     * [AGENDA_GEOCODE_LIMIT] geocode lookups are made, and events already started are not
     * resolved. [total] is the number of matching events.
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
        val events = when (val result = queryEvents(fromMs, toMs, query)) {
            is LinkResult.Ok -> result.value
            is LinkResult.Err -> return AgendaOutcome.Failure(result.failure)
        }
        val nowMs = clockSync.phoneNowMs()
        val shown = events.take(limit)
        var travelBudget = AGENDA_LIVE_TRAVEL_LIMIT
        var geocodeBudget = AGENDA_GEOCODE_LIMIT
        val notices = LinkedHashSet<LeaveNotice>()
        val out = ArrayList<ReadEvent>(shown.size)
        for (phone in shown) {
            val mapped = CalendarEventMapper.map(phone, calendarName(phone.calendarId), store, turnId)
            val enriched = enrich(
                base = mapped,
                nowMs = nowMs,
                allowLiveTravel = travelBudget > 0,
                allowGeocode = geocodeBudget > 0,
                resolvePast = false,
            )
            if (enriched.liveTravel) travelBudget -= 1
            if (enriched.geocoded) geocodeBudget -= 1
            enriched.notice?.let(notices::add)
            store.put(enriched.event)
            out.add(ReadEvent(enriched.event, enriched.trafficNow, enriched.notice))
        }
        return AgendaOutcome.Events(out, total = events.size, notices = notices)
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
        val enriched = enrich(mapped, clockSync.phoneNowMs(), allowLiveTravel = true, allowGeocode = true)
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

    private suspend fun rebuildSnapshot(forceTravel: Boolean) = snapshotMutex.withLock {
        val nowMs = clockSync.phoneNowMs()
        if (cache.updatedAtMs.value == 0L) {
            clearSnapshot()
            return@withLock
        }
        val visible = settings.calendarVisibleIds()
        val phones = cache.events.value
            .asSequence()
            .filter { visible.isEmpty() || it.calendarId in visible }
            .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
            .filter { it.kind == PhoneItemKind.EVENT }
            .filter { it.beginMs in nowMs..(nowMs + CONTEXT_WINDOW_MS) }
            .sortedWith(AGENDA_ORDER)
            .take(CONTEXT_EVENT_LIMIT)
            .toList()
        val leaves = buildSnapshotLeave(phones, nowMs, forceTravel)
        val entries = phones.map { phone -> SnapshotEvent(phone, calendarName(phone.calendarId)) }
        synchronized(snapshotLock) {
            snapshotLeave = leaves
            contextSnapshot = entries
            snapshotBuiltAtMs = wallClock()
        }
    }

    private suspend fun buildSnapshotLeave(
        phones: List<PhoneEvent>,
        nowMs: Long,
        forceTravel: Boolean,
    ): Map<String, SnapshotLeave> {
        val out = HashMap<String, SnapshotLeave>()
        val monitored = phones
            .filter { phone -> isLocated(phone) && phone.beginMs > nowMs }
            .take(MAX_MONITORED_EVENTS)
        for (phone in monitored) {
            val key = "${phone.eventId}@${phone.beginMs}"
            val previous = if (forceTravel) null else snapshotLeaveFor(key)?.takeIf { it.startMs == phone.beginMs }
            val entry = previous ?: computeSnapshotLeave(phone, nowMs)
            if (entry != null) out[key] = entry
        }
        return out
    }

    private suspend fun computeSnapshotLeave(phone: PhoneEvent, nowMs: Long): SnapshotLeave? {
        val place = leaveBy.resolvePlace(phone.location, phone.online) as? EventPlace.Resolved ?: return null
        val computed = leaveBy.leaveBy(phone.beginMs, place, nowMs) as? LeaveOutcome.Computed ?: return null
        return SnapshotLeave(
            startMs = phone.beginMs,
            lat = place.lat,
            lon = place.lon,
            leaveByMs = computed.leaveByMs,
            travelMin = computed.travelMin,
            trafficNow = computed.trafficNow,
        )
    }

    private suspend fun queryEvents(fromMs: Long, toMs: Long, query: String?): LinkResult<List<PhoneEvent>> {
        val endMs = minOf(toMs, fromMs + AssistantContract.CALENDAR_WINDOW_MAX_MS)
        val visible = settings.calendarVisibleIds()
        val raw: List<PhoneEvent> = if (cacheCovers(fromMs, endMs)) {
            cache.events.value
        } else {
            val result = port.events(
                CalendarEventsQuery(
                    fromMs = fromMs,
                    toMs = endMs,
                    tz = clockSync.phoneTz(),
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
            .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
            .filter { it.kind != PhoneItemKind.OTHER }
            .filter { matchesQuery(it, tokens) }
            .sortedWith(AGENDA_ORDER)
        return LinkResult.Ok(filtered)
    }

    private fun cacheCovers(fromMs: Long, toMs: Long): Boolean {
        val updatedAt = cache.updatedAtMs.value
        if (updatedAt == 0L) return false
        val ageMs = (wallClock() - updatedAt).coerceAtLeast(0L)
        val cacheStartMs = clockSync.phoneNowMs() - ageMs
        return fromMs >= cacheStartMs && toMs <= cacheStartMs + LinkCalendarCache.HORIZON_MS
    }

    private fun matchesQuery(event: PhoneEvent, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        val haystack = buildList {
            add(event.title)
            event.location?.let(::add)
            event.organizer?.name?.let(::add)
            event.attendees.forEach { attendee ->
                attendee.name?.let(::add)
                attendee.contact?.name?.let(::add)
            }
        }.map { it.lowercase(Locale.ROOT) }
        return tokens.all { token -> haystack.any { it.contains(token) } }
    }

    private suspend fun enrich(
        base: Entity.Event,
        nowMs: Long,
        allowLiveTravel: Boolean,
        allowGeocode: Boolean,
        resolvePast: Boolean = true,
    ): Enriched {
        if (base.online) return Enriched(base, trafficNow = false, notice = null)
        val key = eventInstanceKey(base)
        if (key != null) {
            val cached = snapshotLeaveFor(key)?.takeIf { it.startMs == base.startMs }
            if (cached != null) return cachedEnriched(base, cached)
        }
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

    private fun cachedEnriched(base: Entity.Event, cached: SnapshotLeave): Enriched = Enriched(
        event = base.copy(
            lat = cached.lat,
            lon = cached.lon,
            leaveByMs = cached.leaveByMs,
            travelMin = cached.travelMin,
        ),
        trafficNow = cached.trafficNow,
        notice = null,
    )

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
                liveTravel = true,
                geocoded = geocoded,
            )
            LeaveOutcome.NoMapsKey ->
                Enriched(located, trafficNow = false, notice = LeaveNotice.NO_MAPS_KEY, geocoded = geocoded)
            LeaveOutcome.Unavailable -> Enriched(located, trafficNow = false, notice = null, geocoded = geocoded)
        }
    }

    private fun isLocated(phone: PhoneEvent): Boolean =
        !phone.online && !phone.location.isNullOrBlank() && !CalendarLeaveByResolver.isOnlineText(phone.location)

    private fun snapshotLeaveFor(key: String): SnapshotLeave? = synchronized(snapshotLock) { snapshotLeave[key] }

    private fun clearSnapshot() {
        synchronized(snapshotLock) {
            snapshotLeave = emptyMap()
            contextSnapshot = emptyList()
            snapshotBuiltAtMs = 0L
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
        val lat: Double,
        val lon: Double,
        val leaveByMs: Long,
        val travelMin: Int,
        val trafficNow: Boolean,
    )

    /**
     * An enriched read event; [liveTravel] is true when a leave-by estimate was fetched now and
     * [geocoded] when resolving its place called the geocoder.
     */
    private data class Enriched(
        val event: Entity.Event,
        val trafficNow: Boolean,
        val notice: LeaveNotice?,
        val liveTravel: Boolean = false,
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

        /** Live travel estimates one agenda read may fetch beyond the snapshot cache. */
        const val AGENDA_LIVE_TRAVEL_LIMIT: Int = 2

        /** Geocode lookups one agenda read may make (results are cached by [CalendarLeaveByResolver]). */
        const val AGENDA_GEOCODE_LIMIT: Int = 2

        private val TOKEN_SPLIT = Regex("""\s+""")

        private val AGENDA_ORDER: Comparator<PhoneEvent> =
            compareBy({ if (it.allDay) 0 else 1 }, { it.beginMs })
    }
}
