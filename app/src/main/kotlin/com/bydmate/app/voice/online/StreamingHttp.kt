package com.bydmate.app.voice.online

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Timeout budget of the online speech path. Streaming requests are bounded per read, never by a
 * whole-call wall clock: a healthy multi-second answer must not be cut (the defect this replaces
 * was one 18 s `withTimeout` around the entire stream).
 */
object TtsTimeouts {
    /** TCP/TLS connect budget; also bounds a stalled reconnect attempt. */
    const val CONNECT_MS = 15_000L

    /** How long the router waits for the first audio chunk of a clause before retrying it. */
    const val FIRST_CHUNK_MS = 3_500L

    /** First-chunk wait for backends whose chunk is a whole synthesized clause
     *  ([StreamCapabilities.wholeClausePerChunk]); must stay below [UNARY_MS]. */
    const val WHOLE_CLAUSE_FIRST_CHUNK_MS = 10_000L

    /** Maximum silence between two chunks of one stream (OkHttp `readTimeout`). */
    const val PER_CHUNK_IDLE_MS = 6_000L

    /** Whole-call budget for unary synthesis only; streaming clients carry no `callTimeout`. */
    const val UNARY_MS = 35_000L
}

/** Streaming client: bounded connect and per-read idle, no whole-call cap. */
internal fun OkHttpClient.forStreaming(): OkHttpClient = newBuilder()
    .connectTimeout(TtsTimeouts.CONNECT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(TtsTimeouts.PER_CHUNK_IDLE_MS, TimeUnit.MILLISECONDS)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .build()

/** Unary client: one bounded whole-call budget; readTimeout is raised to the same cap so the
 *  shared base client's shorter idle timeout cannot cut a slow unary render early. */
internal fun OkHttpClient.forUnary(): OkHttpClient = newBuilder()
    .connectTimeout(TtsTimeouts.CONNECT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(TtsTimeouts.UNARY_MS, TimeUnit.MILLISECONDS)
    .callTimeout(TtsTimeouts.UNARY_MS, TimeUnit.MILLISECONDS)
    .build()

/**
 * Streaming PCM16LE mono decoder: converts byte chunks into float samples and keeps a trailing
 * odd byte for the next chunk, because providers may split a 16-bit sample across two events.
 */
internal class Pcm16StreamDecoder(private val sampleRate: Int) {
    private var carry = ByteArray(0)

    /** Bytes still waiting for their pair when the stream ended; must be zero or it was truncated. */
    val carriedBytes: Int get() = carry.size

    /** Returns samples for the even part of the input, or null when no full sample is available. */
    fun feed(bytes: ByteArray): FloatArray? {
        val all = if (carry.isEmpty()) bytes else carry + bytes
        val even = all.size - all.size % 2
        carry = all.copyOfRange(even, all.size)
        if (even == 0) return null
        return WavCodec.decodePcm16(all.copyOf(even), sampleRate).samples
    }
}
