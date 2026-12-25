package com.bydmate.app.phonelink

import com.bydmate.app.diagnostics.LinkLog
import java.util.ArrayDeque

/** Direction of a traced link event. */
enum class LinkTraceDirection(val wire: String) {
    /** Car to phone. */
    OUT("out"),

    /** Phone to car. */
    IN("in"),

    /** Local lifecycle event (connect, handshake, pairing, disconnect). */
    LOCAL("local"),
}

/**
 * One content-free link diagnostic (plan section 4.16).
 *
 * [op] is a contract operation, push or local event name; [bytes] a frame size; [latencyMs] the
 * request round trip; [errorCode] a contract error code, close reason or local failure name. It
 * never carries message text, names, numbers or keys (LP.12).
 */
data class LinkTraceEntry(
    val atMs: Long,
    val op: String,
    val direction: LinkTraceDirection,
    val bytes: Int,
    val latencyMs: Long? = null,
    val errorCode: String? = null,
)

/**
 * In-memory ring of the last [CAPACITY] link diagnostics (plan section 4.16).
 *
 * Safe to call from any thread. Entries are content-free: only operation names, sizes, timings
 * and error codes are recorded. Every entry is also offered to [LinkLog], the release-build
 * link log the voice journal, diagnostic export and Phone link page read (plan LNK-8).
 */
class LinkTrace(private val wallClock: () -> Long = System::currentTimeMillis) {

    private val entries = ArrayDeque<LinkTraceEntry>(CAPACITY)
    private val lock = Any()

    /** Records one diagnostic; the oldest entry is dropped when the ring is full. */
    fun record(
        op: String,
        direction: LinkTraceDirection,
        bytes: Int = 0,
        latencyMs: Long? = null,
        errorCode: String? = null,
    ) {
        val entry = LinkTraceEntry(wallClock(), op, direction, bytes, latencyMs, errorCode)
        synchronized(lock) {
            if (entries.size == CAPACITY) entries.removeFirst()
            entries.addLast(entry)
        }
        LinkLog.record(LinkLog.Entry(entry.atMs, entry.op, entry.direction.wire, entry.bytes, entry.latencyMs, entry.errorCode))
    }

    /** The recorded entries, oldest first. */
    fun snapshot(): List<LinkTraceEntry> = synchronized(lock) { entries.toList() }

    /** Drops every entry. */
    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    companion object {
        /** Ring capacity from plan section 4.16. */
        const val CAPACITY = 500
    }
}
