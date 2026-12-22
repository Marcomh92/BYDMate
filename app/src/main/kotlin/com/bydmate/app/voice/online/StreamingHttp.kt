package com.bydmate.app.voice.online

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Timeout budget of the online speech path. Streaming requests are bounded per read and per
 * first chunk, never by a whole-message wall clock: a healthy multi-second answer must not be
 * cut (the defect this replaces was one 18 s `withTimeout` around the entire stream).
 */
object TtsTimeouts {
    /** TCP/TLS connect budget; also bounds a stalled reconnect attempt. */
    const val CONNECT_MS = 15_000L

    /** How long one streaming attempt may wait for its first audio chunk before the router
     *  retries it. */
    const val FIRST_CHUNK_MS = 10_000L

    /** Maximum silence between two chunks of one stream (OkHttp `readTimeout`). */
    const val PER_CHUNK_IDLE_MS = 15_000L

    /** Whole-call budget for unary synthesis only; also the first-chunk deadline for unary
     *  binds and for backends whose single chunk is a whole message
     *  ([StreamCapabilities.wholeMessagePerChunk]). Streaming clients carry no `callTimeout`,
     *  so a long stream is never cut. Note: this equals the offline engine's stream stall
     *  bound (`SherpaTtsEngine.STREAM_STALL_MS`, 60 s), so for a whole-message-per-chunk bind
     *  the pump's stall rescue and the router's first-chunk deadline expire at the same budget;
     *  the router treats a pump-stall return like a first-chunk timeout. */
    const val UNARY_MS = 60_000L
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
