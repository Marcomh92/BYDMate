package com.bydmate.app.agent.place

import java.util.LinkedHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Small TTL cache for place details and travel estimates: asking about the same place twice within
 * the lookup TTL (180 s), or the same trip within the travel TTL (60 s), must not spend another
 * paid lookup or Routes call on the head unit's link.
 *
 * Entries are bounded LRU and time-bounded; keys are SHA-256 hashes built by the callers, so no
 * place name, address or coordinate ever sits in the map key.
 */
@Singleton
class PlaceDetailsCache @Inject constructor() {

    private class LookupEntry(val atMs: Long, val value: List<PlaceDetails>)
    private class TravelEntry(val atMs: Long, val value: TravelEstimate)

    private val lookups = object : LinkedHashMap<String, LookupEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LookupEntry>?) =
            size > MAX_ENTRIES
    }
    private val travels = object : LinkedHashMap<String, TravelEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TravelEntry>?) =
            size > MAX_ENTRIES
    }

    /** Cached lookup list for [key], or null when missing or older than [LOOKUP_TTL_MS]. */
    @Synchronized
    internal fun getLookup(key: String, nowMs: Long): List<PlaceDetails>? {
        val entry = lookups[key] ?: return null
        if (nowMs - entry.atMs > LOOKUP_TTL_MS) {
            lookups.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    internal fun putLookup(key: String, nowMs: Long, value: List<PlaceDetails>) {
        lookups[key] = LookupEntry(nowMs, value)
    }

    /** Cached travel estimate for [key], or null when missing or older than [TRAVEL_TTL_MS]. */
    @Synchronized
    internal fun getTravel(key: String, nowMs: Long): TravelEstimate? {
        val entry = travels[key] ?: return null
        if (nowMs - entry.atMs > TRAVEL_TTL_MS) {
            travels.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    internal fun putTravel(key: String, nowMs: Long, value: TravelEstimate) {
        travels[key] = TravelEntry(nowMs, value)
    }

    /** Clears both maps; test seam. */
    @Synchronized
    internal fun clear() {
        lookups.clear()
        travels.clear()
    }

    private companion object {
        const val MAX_ENTRIES = 32
        const val LOOKUP_TTL_MS = 180_000L
        const val TRAVEL_TTL_MS = 60_000L
    }
}
