package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.phonelink.protocol.Limits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * In-memory calendar cache for the next [HORIZON_MS] (36 hours): the phone's calendars and its
 * events (plan section 4.3.5; cache rules in section 4.4.6).
 *
 * Refresh triggers:
 * - on connect: step 4 of [LinkFirstExchange] calls [refresh] so the first exchange keeps its order;
 * - every [REFRESH_INTERVAL_MS] (15 minutes) while a session is connected;
 * - on a `calendar.changed` push, throttled: at most one refresh starts per [THROTTLE_MS] (10 s)
 *   and never more than one runs at a time.
 *
 * The cache is phone content kept in memory only: it registers with [LinkContentGate] and clears
 * per AV-16 (ignition off, 10 minutes down, items older than 2 hours, unpairing). Its exposed
 * flows are guarded by the gate, so their age is judged on elapsed real time before content is
 * read (plan LNK-10).
 *
 * While the driver switches the phone calendar off (D-1, SET-02) nothing is fetched or held:
 * the ticker, `calendar.changed` pushes and UI refresh requests are gated on the calendar
 * permission, and a refresh that was already in flight discards its result instead of writing
 * after the switch-off clear.
 */
@Suppress("LongParameterList", "TooManyFunctions") // one cache: refresh, throttle ticker, content gate and their helpers
class LinkCalendarCache internal constructor(
    private val source: LinkCalendarSource,
    private val pushBus: LinkPushBus,
    private val clockSync: LinkClockSync,
    private val contentGate: LinkContentGate,
    private val scope: CoroutineScope,
    private val linkState: StateFlow<LinkState>,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val phoneContent: PhoneContentAccess? = null,
) : LinkContentHolder {

    private val _calendars = MutableStateFlow<List<PhoneCalendar>>(emptyList())

    /** The phone's calendars from the last refresh; guarded by the gate (plan LNK-10). */
    val calendars: StateFlow<List<PhoneCalendar>> = contentGate.guarded(_calendars.asStateFlow())

    private val _events = MutableStateFlow<List<PhoneEvent>>(emptyList())

    /** The next [HORIZON_MS] of events from the last refresh; guarded by the gate (plan LNK-10). */
    val events: StateFlow<List<PhoneEvent>> = contentGate.guarded(_events.asStateFlow())

    private val _updatedAtMs = MutableStateFlow(0L)

    /**
     * Wall-clock time of the last successful events refresh, or 0 when empty; guarded by the gate
     * (plan LNK-10).
     */
    val updatedAtMs: StateFlow<Long> = contentGate.guarded(_updatedAtMs.asStateFlow())

    private val refreshMutex = Mutex()
    private val commitLock = Any()
    private val startLock = Any()
    private var started = false
    @Volatile
    private var lastRefreshStartMs = Long.MIN_VALUE
    @Volatile
    private var contentGeneration = 0L
    private var tickerJob: Job? = null
    private var pendingRefreshJob: Job? = null

    init {
        start()
    }

    /**
     * Registers the cache with [LinkContentGate] and starts the push and link-state collectors;
     * idempotent.
     *
     * Hilt providers are lazy: the app entry point calls this so `calendar.changed` pushes and
     * the periodic refresh work from app start, without waiting for Settings to be opened.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this, PhoneContentKind.CALENDAR)
        scope.launch { pushBus.calendarChanged.collect { requestRefreshThrottled() } }
        scope.launch { linkState.collect { onLinkState(it) } }
        phoneContent?.let { access ->
            scope.launch {
                var wasAllowed: Boolean? = null
                access.permissions.collect { permissions ->
                    val allowed = permissions.allows(PhoneContentKind.CALENDAR)
                    if (allowed) {
                        onLinkState(linkState.value)
                        // Switch-on mid-session: refetch at once (throttled), the eviction
                        // cleared what was held while the calendar was off.
                        if (wasAllowed == false && linkState.value is LinkState.Connected) {
                            requestRefreshThrottled()
                        }
                    } else {
                        stopTicker()
                        // Re-clear after the switch-off is published: a refresh that raced the
                        // eviction cannot leave its result behind.
                        clearLinkContent()
                    }
                    wasAllowed = allowed
                }
            }
        }
    }

    /**
     * Fetches calendars and the next 36 hours of events and replaces the cache on success.
     *
     * Returns true when both requests succeeded and the result was kept. Nothing is requested
     * while the phone calendar is switched off, and a result that arrives after the switch-off
     * clear (or another clear) is discarded instead of written (D-1, SET-02).
     *
     * Events are requested from the phone's clock (`phoneNowMs`), in the phone's time zone once
     * it is known.
     */
    suspend fun refresh(): Boolean = refreshMutex.withLock {
        if (!allowsCalendar()) return@withLock false
        lastRefreshStartMs = monotonicMs()
        val generation = contentGeneration
        val now = clockSync.phoneNowMs()
        val calendarsResult = source.calendars()
        val eventsResult = source.events(
            fromMs = now,
            toMs = now + HORIZON_MS,
            tz = clockSync.phoneTz(),
            limit = Limits.CALENDAR_EVENTS_LIMIT_MAX,
        )
        commitRefresh(generation, calendarsResult, eventsResult)
    }

    private fun commitRefresh(
        generation: Long,
        calendarsResult: LinkResult<List<PhoneCalendar>>,
        eventsResult: LinkResult<PhoneEventsPage>,
    ): Boolean = synchronized(commitLock) {
        if (generation != contentGeneration || !allowsCalendar()) return false
        var ok = true
        when (calendarsResult) {
            is LinkResult.Ok -> _calendars.value = calendarsResult.value
            is LinkResult.Err -> ok = false
        }
        when (eventsResult) {
            is LinkResult.Ok -> {
                _events.value = eventsResult.value.events
                _updatedAtMs.value = wallClock()
            }
            is LinkResult.Err -> ok = false
        }
        ok
    }

    override fun clearLinkContent() {
        synchronized(commitLock) {
            contentGeneration++
            _calendars.value = emptyList()
            _events.value = emptyList()
            _updatedAtMs.value = 0L
        }
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        val fetchedAt = _updatedAtMs.value
        if (fetchedAt != 0L && nowWallMs - fetchedAt > maxAgeMs) clearLinkContent()
    }

    private fun allowsCalendar(): Boolean = phoneContent?.allows(PhoneContentKind.CALENDAR) ?: true

    private fun onLinkState(state: LinkState) {
        if (state is LinkState.Connected && allowsCalendar()) startTicker() else stopTicker()
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (true) {
                delay(REFRESH_INTERVAL_MS)
                // A switch-off stops the ticker; the permissions collector restarts it on
                // switch-on while the link is still Connected.
                if (!allowsCalendar()) return@launch
                requestRefreshThrottled()
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    /** Requests a throttled refresh (see [requestRefreshThrottled]). */
    fun requestRefresh() {
        requestRefreshThrottled()
    }

    /**
     * Requests a refresh at most once per [THROTTLE_MS]: triggers arriving while a request waits
     * out the throttle coalesce into it; a trigger arriving while [refresh] is running schedules
     * a follow-up refresh (itself throttled), so a change during the run is not lost.
     */
    private fun requestRefreshThrottled() {
        if (!allowsCalendar()) return
        synchronized(startLock) {
            if (pendingRefreshJob?.isActive == true) return
            pendingRefreshJob = scope.launch { refreshAfterThrottle() }
        }
    }

    private suspend fun refreshAfterThrottle() {
        waitForThrottle()
        // Free the slot before the run starts, so triggers during refresh() schedule a
        // follow-up; stamp the start time first so that follow-up respects the throttle.
        synchronized(startLock) {
            lastRefreshStartMs = monotonicMs()
            pendingRefreshJob = null
        }
        refresh()
    }

    private suspend fun waitForThrottle() {
        while (true) {
            val last = lastRefreshStartMs
            val elapsed = if (last == Long.MIN_VALUE) THROTTLE_MS else monotonicMs() - last
            if (elapsed >= THROTTLE_MS) return
            delay(THROTTLE_MS - elapsed)
        }
    }

    companion object {
        /** How far ahead the cache fills events: 36 hours. */
        const val HORIZON_MS = 36 * 60 * 60_000L

        /** Periodic refresh interval while connected: 15 minutes. */
        const val REFRESH_INTERVAL_MS = 15 * 60_000L

        /** Minimum gap between two refresh starts: 10 seconds. */
        const val THROTTLE_MS = 10_000L
    }
}
