package com.bydmate.app.voice.online

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil

/**
 * App-scoped ring of the last [MAX_ENTRIES_PER_IDENTITY] online reply TTFA measurements per
 * voice identity: T0 is the first clause enqueued, T3 the first chunk received and T4
 * the first audio written. At most [MAX_IDENTITIES] identities are retained (the oldest is
 * evicted). Only numbers and the identity are stored — the identity carries no key material.
 * [DiagnosticDumpWriter][com.bydmate.app.ui.settings.DiagnosticDumpWriter] prints count, p50
 * and p90 of both values per identity for comparing models and transports.
 */
@Singleton
class TtsLatencyStats @Inject constructor() {

    /** One reply's TTFA pair in milliseconds. */
    data class Sample(val firstChunkMs: Long, val replyTtfaMs: Long)

    private val lock = Any()
    private val byIdentity = LinkedHashMap<String, ArrayDeque<Sample>>()

    /** Appends one reply for [identity], dropping the oldest sample past the ring bound. */
    fun record(identity: String, firstChunkMs: Long, replyTtfaMs: Long) {
        synchronized(lock) {
            if (identity !in byIdentity && byIdentity.size >= MAX_IDENTITIES) {
                val oldest = byIdentity.keys.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
            val samples = byIdentity.getOrPut(identity) { ArrayDeque() }
            samples.addLast(Sample(firstChunkMs, replyTtfaMs))
            while (samples.size > MAX_ENTRIES_PER_IDENTITY) samples.removeFirst()
        }
    }

    /** Number of stored replies for [identity]. */
    fun count(identity: String): Int = synchronized(lock) { byIdentity[identity]?.size ?: 0 }

    /** Stored replies for [identity], oldest first. */
    fun samples(identity: String): List<Sample> =
        synchronized(lock) { byIdentity[identity]?.toList().orEmpty() }

    /**
     * One line per identity with a non-empty ring:
     * `ttfa identity=<id> count=<n> first_chunk_ms_p50=<x> first_chunk_ms_p90=<y> reply_ttfa_ms_p50=<x> reply_ttfa_ms_p90=<y>`.
     */
    fun dumpLines(): List<String> = synchronized(lock) {
        byIdentity.map { (identity, samples) ->
            val firstChunk = samples.map { it.firstChunkMs }
            val replyTtfa = samples.map { it.replyTtfaMs }
            "ttfa identity=$identity count=${samples.size} " +
                "first_chunk_ms_p50=${percentile(firstChunk, 50)} " +
                "first_chunk_ms_p90=${percentile(firstChunk, 90)} " +
                "reply_ttfa_ms_p50=${percentile(replyTtfa, 50)} " +
                "reply_ttfa_ms_p90=${percentile(replyTtfa, 90)}"
        }
    }

    companion object {
        /** Replies kept per identity; older samples fall out of the ring. */
        const val MAX_ENTRIES_PER_IDENTITY = 50

        /** Identities retained; the oldest is evicted when a new one arrives. */
        const val MAX_IDENTITIES = 64

        /** Nearest-rank percentile over [values], or 0 when empty. */
        internal fun percentile(values: List<Long>, percentile: Int): Long {
            if (values.isEmpty()) return 0L
            val sorted = values.sorted()
            val rank = ceil(percentile / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }
    }
}
