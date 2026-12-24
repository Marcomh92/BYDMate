package com.bydmate.app.phonelink

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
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
 * - when an item is older than 2 hours (periodic prune);
 * - on unpairing (an explicit [clearAll] call from the connection manager).
 */
class LinkContentGate(
    private val scope: CoroutineScope,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val holders = CopyOnWriteArrayList<LinkContentHolder>()
    private val _epoch = MutableStateFlow(0L)

    /** Increments every time [clearAll] runs; observers can refetch when it changes. */
    val epoch: StateFlow<Long> = _epoch.asStateFlow()

    private var started = false

    /** Registers an in-memory content holder; it receives every clear and prune. */
    fun register(holder: LinkContentHolder) {
        if (!holders.contains(holder)) holders.add(holder)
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
        holders.forEach { it.clearLinkContent() }
    }

    /** Drops content older than [MAX_ITEM_AGE_MS] in every holder. */
    fun prune() {
        val now = wallClock()
        holders.forEach { it.pruneLinkContent(now, MAX_ITEM_AGE_MS) }
    }

    private suspend fun collectPower(powered: Flow<Boolean>) {
        var previous: Boolean? = null
        powered.collect { value ->
            if (previous == true && !value) clearAll()
            previous = value
        }
    }

    private suspend fun collectLink(linkConnected: Flow<Boolean>) = coroutineScope {
        var downJob: Job? = null
        linkConnected.distinctUntilChanged().collect { up ->
            downJob?.cancel()
            downJob = null
            if (!up) {
                downJob = launch {
                    delay(LINK_DOWN_CLEAR_MS)
                    clearAll()
                }
            }
        }
    }

    private suspend fun pruneLoop() {
        while (true) {
            delay(PRUNE_INTERVAL_MS)
            prune()
        }
    }

    companion object {
        /** AV-16: the link has been down for 10 minutes. */
        const val LINK_DOWN_CLEAR_MS = 10 * 60_000L

        /** AV-16: an item is older than 2 hours. */
        const val MAX_ITEM_AGE_MS = 2 * 60 * 60_000L

        /** How often the 2-hour prune runs. */
        const val PRUNE_INTERVAL_MS = 5 * 60_000L
    }
}
