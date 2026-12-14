package com.bydmate.app.agent.poi

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Small TTL cache in front of the POI backends: a repeated "fuel on the way" a minute later must not
 * cost another Overpass round-trip on the head unit's link.
 *
 * Bounded LRU ([MAX_ENTRIES]) and time-bounded ([TTL_MS]); keys are built by the client and contain
 * no user text, only the kind and the rounded corridor, so an entry cannot leak a destination into a
 * log or a trace.
 */
@Singleton
class PoiSearchCache @Inject constructor() {

    private class Entry(val atMs: Long, val value: List<PoiCandidate>)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: String, nowMs: Long): List<PoiCandidate>? {
        val entry = entries[key] ?: return null
        if (nowMs - entry.atMs > TTL_MS) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: String, nowMs: Long, value: List<PoiCandidate>) {
        entries[key] = Entry(nowMs, value)
    }

    @Synchronized
    fun clear() = entries.clear()

    private companion object {
        const val MAX_ENTRIES = 32
        const val TTL_MS = 180_000L
    }
}
