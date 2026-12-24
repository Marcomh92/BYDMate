package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.safety.ProposalRegistry

/**
 * In-memory store of staged calendar writes, keyed by the proposal's `op_key`.
 *
 * A staged write keeps the phone operation behind its proposal between the proposal tool call
 * and the confirmed handler run. Entries expire after [ProposalRegistry.PROPOSAL_TTL_MS] (the
 * proposal life) and the store holds at most [MAX_ENTRIES] writes, dropping the oldest first, so
 * a forgotten proposal never pins memory or phone content.
 */
class CalendarWriteStore internal constructor(
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val entries = LinkedHashMap<String, Stored>()

    /** Stores [write] under [opKey], replacing an entry with the same key; expires old entries. */
    internal fun put(opKey: String, write: PendingCalendarWrite) {
        synchronized(entries) {
            prune()
            entries[opKey] = Stored(write = write, atMs = wallClock())
            while (entries.size > MAX_ENTRIES) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
        }
    }

    /** The staged write for [opKey], or null when unknown or expired. */
    internal fun get(opKey: String): PendingCalendarWrite? = synchronized(entries) {
        val stored = entries[opKey] ?: return null
        if (wallClock() - stored.atMs > TTL_MS) {
            entries.remove(opKey)
            return null
        }
        stored.write
    }

    /** Removes the entry for [opKey] after its write ran (or was abandoned). */
    internal fun remove(opKey: String) {
        synchronized(entries) { entries.remove(opKey) }
    }

    private fun prune() {
        val nowMs = wallClock()
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value.atMs > TTL_MS) iterator.remove()
        }
    }

    private data class Stored(val write: PendingCalendarWrite, val atMs: Long)

    companion object {
        /** How long a staged write waits for its confirmation: the proposal lifetime (5 min). */
        const val TTL_MS: Long = ProposalRegistry.PROPOSAL_TTL_MS

        /** Oldest entries are dropped beyond this many staged proposals. */
        const val MAX_ENTRIES: Int = 64
    }
}
