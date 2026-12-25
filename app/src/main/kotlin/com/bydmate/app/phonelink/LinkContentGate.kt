package com.bydmate.app.phonelink

import android.os.SystemClock
import com.bydmate.app.assistant.core.PhoneContentKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/** An in-memory cache of phone content that must clear itself per AV-16. */
interface LinkContentHolder {
    /** Drops every phone-content item the holder keeps in memory. */
    fun clearLinkContent()

    /**
     * Drops every phone-content item and any state derived from it. [LinkContentGate.clearAll]
     * calls this (ignition off, link down for 10 minutes, unpairing); switching one phone content
     * kind off calls [clearLinkContent] instead.
     */
    fun resetLinkContent() = clearLinkContent()

    /**
     * Drops items that were received or observed more than [maxAgeMs] ago.
     *
     * Called periodically; the default does nothing.
     */
    fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) = Unit
}

/**
 * Enforces the AV-16 clearing rules for in-memory link content:
 *
 * - when the ignition goes off ([powered] falls from true to false);
 * - when the link has been down for 10 minutes;
 * - when an item is older than 2 hours (periodic prune, judged on elapsed real time so a
 *   deep-sleep wake prunes before content is used again, LNK-10);
 * - on unpairing (an explicit [clearAll] call from the connection manager).
 *
 * Holders registered with a [PhoneContentKind] are also cleared on their own when the driver
 * switches that phone content off (D-1, [clearKind]).
 *
 * [wallClock] must be the phone-aligned clock when the phone timestamps are compared with it
 * (D-4, LNK-7); [elapsedClock] is monotonic elapsed time that includes deep sleep.
 */
@Suppress("TooManyFunctions") // one gate: clearing, pruning, guarded flows and the two watchers
class LinkContentGate(
    private val scope: CoroutineScope,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private data class Entry(val holder: LinkContentHolder, val kind: PhoneContentKind?)

    private val entries = CopyOnWriteArrayList<Entry>()
    private val pruneLock = Any()
    private val _epoch = MutableStateFlow(0L)
    private var lastPrunedElapsedMs = elapsedClock()

    /** Elapsed time the link dropped, null while it is up or once the drop's clear ran. Guarded by [pruneLock]. */
    private var linkDownSinceElapsedMs: Long? = null

    private val _linkConnected = MutableStateFlow(true)

    /** Increments every time [clearAll] runs; observers can refetch when it changes. */
    val epoch: StateFlow<Long> = _epoch.asStateFlow()

    /**
     * Whether the link session is up, as fed to [start]; true until the first value arrives.
     * Consumers that must reset the moment the session is lost collect this instead of waiting
     * for the ten-minute clear (plan LNK-6).
     */
    val linkConnected: StateFlow<Boolean> = _linkConnected.asStateFlow()

    private var started = false

    /** Registers an in-memory content holder; it receives every clear and prune. */
    fun register(holder: LinkContentHolder) {
        register(holder, kind = null)
    }

    /**
     * Registers [holder] for [kind]: besides the global clears and prunes it is cleared when
     * that phone content kind is switched off ([clearKind]).
     */
    fun register(holder: LinkContentHolder, kind: PhoneContentKind?) {
        if (entries.none { it.holder === holder }) entries.add(Entry(holder, kind))
    }

    /**
     * Starts watching [powered] and [linkConnected]; safe to call once at service start.
     *
     * @param powered ignition power flow; a true-to-false edge clears everything.
     * @param linkConnected whether a link session is established; ten minutes down clears everything.
     */
    @Synchronized
    fun start(powered: Flow<Boolean>, linkConnected: Flow<Boolean>) {
        if (started) return
        started = true
        scope.launch { collectPower(powered) }
        scope.launch { collectLink(linkConnected) }
        scope.launch { pruneLoop() }
    }

    /** Drops every holder's phone content (ignition off, 10 minutes down, or unpairing). */
    fun clearAll() {
        _epoch.value = _epoch.value + 1
        entries.forEach { it.holder.resetLinkContent() }
    }

    /**
     * Drops the content of the holders registered for [kind] (D-1: switching that phone
     * capability off clears what is held at once).
     */
    fun clearKind(kind: PhoneContentKind) {
        entries.forEach { entry -> if (entry.kind == kind) entry.holder.clearLinkContent() }
    }

    /** Drops content older than [MAX_ITEM_AGE_MS] in every holder. */
    fun prune() {
        synchronized(pruneLock) {
            val now = wallClock()
            lastPrunedElapsedMs = elapsedClock()
            entries.forEach { it.holder.pruneLinkContent(now, MAX_ITEM_AGE_MS) }
        }
    }

    /**
     * Judges content on elapsed real time before it is used (plan LNK-10): clears everything when
     * the link has been down for [LINK_DOWN_CLEAR_MS], and prunes when [PRUNE_INTERVAL_MS] passed
     * since the last prune. The periodic loop and [guarded] call it, so a deep-sleep wake is
     * handled even though `delay` stood still during the sleep.
     */
    fun pruneIfOverdue() {
        clearIfLinkDownExpired()
        synchronized(pruneLock) {
            if (elapsedClock() - lastPrunedElapsedMs >= PRUNE_INTERVAL_MS) prune()
        }
    }

    private fun clearIfLinkDownExpired() {
        synchronized(pruneLock) {
            val downSince = linkDownSinceElapsedMs ?: return
            if (elapsedClock() - downSince < LINK_DOWN_CLEAR_MS) return
            linkDownSinceElapsedMs = null
            clearAll()
        }
    }

    /**
     * [flow] behind this gate: its value is read only after [pruneIfOverdue] judged the content
     * on elapsed real time, so content a deep-sleep wake made stale is dropped before it is
     * used (plan LNK-10).
     */
    fun <T> guarded(flow: StateFlow<T>): StateFlow<T> = object : StateFlow<T> {
        override val value: T
            get() {
                pruneIfOverdue()
                return flow.value
            }

        override val replayCache: List<T> get() = flow.replayCache

        override suspend fun collect(collector: FlowCollector<T>): Nothing {
            pruneIfOverdue()
            flow.collect(
                object : FlowCollector<T> {
                    override suspend fun emit(value: T) {
                        pruneIfOverdue()
                        collector.emit(value)
                    }
                },
            )
        }
    }

    private suspend fun collectPower(powered: Flow<Boolean>) {
        var previous: Boolean? = null
        powered.collect { value ->
            if (previous == true && !value) clearAll()
            previous = value
        }
    }

    private suspend fun collectLink(connected: Flow<Boolean>) = coroutineScope {
        var downJob: Job? = null
        connected.distinctUntilChanged().collect { up ->
            _linkConnected.value = up
            downJob?.cancel()
            downJob = null
            synchronized(pruneLock) { linkDownSinceElapsedMs = if (up) null else elapsedClock() }
            if (!up) {
                downJob = launch {
                    delay(LINK_DOWN_CLEAR_MS)
                    synchronized(pruneLock) { linkDownSinceElapsedMs = null }
                    clearAll()
                }
            }
        }
    }

    /**
     * Wakes at least every [WAKE_CHECK_INTERVAL_MS]. `delay` counts uptime, which stops while
     * the head unit sleeps, so elapsed real time running ahead of the wait means the unit woke
     * from sleep: age is judged at once then (plan LNK-10).
     */
    private suspend fun pruneLoop() {
        var lastCheckElapsedMs = elapsedClock()
        while (true) {
            delay(WAKE_CHECK_INTERVAL_MS)
            val nowElapsedMs = elapsedClock()
            val sleptMs = nowElapsedMs - lastCheckElapsedMs - WAKE_CHECK_INTERVAL_MS
            lastCheckElapsedMs = nowElapsedMs
            if (sleptMs > WAKE_CHECK_INTERVAL_MS) prune()
            pruneIfOverdue()
        }
    }

    companion object {
        /** AV-16: the link has been down for 10 minutes. */
        const val LINK_DOWN_CLEAR_MS = 10 * 60_000L

        /** AV-16: an item is older than 2 hours. */
        const val MAX_ITEM_AGE_MS = 2 * 60 * 60_000L

        /** How often the 2-hour prune runs. */
        const val PRUNE_INTERVAL_MS = 5 * 60_000L

        /** How often elapsed time is checked; short enough to notice a deep-sleep wake (LNK-10). */
        const val WAKE_CHECK_INTERVAL_MS = 30_000L
    }
}
