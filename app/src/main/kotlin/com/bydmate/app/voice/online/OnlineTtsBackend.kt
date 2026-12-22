package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import java.io.IOException

/** Result of one online synthesis: mono PCM float samples and their sample rate. */
data class TtsPcm(val samples: FloatArray, val sampleRate: Int)

/**
 * A cloud TTS provider descriptor in [OnlineProviderCatalog].
 *
 * ## Whole-message contract
 *
 * One output message is synthesized in ONE request from its full sanitized text: there is no
 * clause splitting, no cross-request prosody context and no word alignment. A reply message is
 * never cut into fragments for TTS, because a complete grammatical sentence reduces fragment
 * hallucination and keeps intonation continuous.
 *
 * Every reply (or single `speak` / preview) first calls [bind] ONCE for the selected gender.
 * [bind] resolves everything a speech needs - transport, connection, voice, model, language,
 * voice identity and stream capabilities - and returns a [BoundSpeech]. The router uses that
 * bound speech for the phrase-cache key and TTFA identity ([BoundSpeech.identity]), the
 * synthesis request, and the first-chunk deadline ([BoundSpeech.firstChunkDeadlineMs]).
 * Resolving the transport at bind time (not per request) is what keeps a multi-message reply
 * from mixing two transports under one voice identity.
 *
 * ## What a backend must implement
 *
 * - [id], [configured] and [prewarm] stay on the backend descriptor.
 * - [bind] returns a [BoundSpeech] carrying the resolved transport, connection, voice, model,
 *   language and identity, plus the capabilities of that exact choice:
 *   - a streaming transport reports [StreamCapabilities] with its chunk rate and
 *     `wholeMessagePerChunk = false`, and implements [BoundSpeech.synthesizeStream] to deliver
 *     chunks as they arrive (full text in one request, no fragment requests);
 *   - a unary transport that answers in a single request/response call reports
 *     `capabilities = null` (the router then calls [BoundSpeech.synthesize] once and plays the
 *     result through `playPcm` + `awaitPlaybackDrained`);
 *   - a unary transport may instead report `StreamCapabilities(rate, wholeMessagePerChunk =
 *     true)` (Chirp) and rely on the default [BoundSpeech.synthesizeStream], which delivers its
 *     single whole-message response as one chunk; that keeps the longer
 *     [TtsTimeouts.UNARY_MS] first-chunk budget;
 *   - [BoundSpeech.identity] is a stable key of everything besides the text that decides the
 *     audio (transport, model, voice, locale, output format), or null when the backend cannot
 *     describe it (such phrases stay in memory only).
 * - [BoundSpeech.synthesize] and [BoundSpeech.synthesizeStream] throw [IOException] on any
 *   failure (network, HTTP status, API error, truncated stream, empty audio). A Google 401/403
 *   project/key rejection becomes a [GoogleSetupException] through
 *   [GoogleSetupReason.fromErrorBody] in both paths; error messages never carry the API key.
 *
 * ## What the router must implement (the bound-session flow)
 *
 * 1. `val bound = backend.bind(gender)` once per reply or single speech. A bind failure is a
 *    failure of the whole speech (no audio heard yet).
 * 2. Phrase-cache key: `v<format>|<bound.backendId>|<gender>|<bound.identity ?: "-">|<text>`;
 *    TTFA identity: `bound.identity ?: "${bound.backendId}|-"`.
 * 3. Unary (`bound.capabilities == null`): `bound.synthesize(text)` bounded by
 *    [TtsTimeouts.UNARY_MS] (`bound.firstChunkDeadlineMs`) -> `playPcm(samples, rate,
 *    onAudioStarted)` -> `awaitPlaybackDrained()`.
 * 4. Streaming: create a [PcmChunkQueue] for the message and launch the session job
 *    `queue.produce(onChunk = { chunk -> /* record first-chunk arrival, chunk.sampleRate,
 *    chunk.messageId */ }) { sink -> bound.synthesizeStream(SpeechRequest(text, messageId),
 *    sink) }`. [PcmChunkQueue.produce] always ends the queue with END_OF_STREAM on success,
 *    error or cancellation, and `onChunk` sees every [SpeechChunk] (messageId + sampleRate)
 *    before its samples are queued. The playback loop calls
 *    `playPcmStream(queue.chunks, sessionRate, progress)` ONCE for the whole message, with
 *    `sessionRate` taken from the first chunk (falling back to
 *    `bound.capabilities.sampleRate`). Whenever `playPcmStream` returns -- true, false,
 *    stall, short write, superseded pump, or an exception -- the router MUST cancel both the
 *    session job and the queue: `try { playPcmStream(...) } finally { sessionJob.cancel();
 *    queue.cancel() }`. The queue cannot observe the pump, so a pump that returns early
 *    leaves the producer blocked in [PcmChunkQueue.offer] or in its HTTP read until the
 *    session job is cancelled; cancelling the queue drops buffered chunks so nothing plays
 *    after playback ended.
 * 5. Deadlines: one attempt waits at most `bound.firstChunkDeadlineMs` for its first chunk
 *    (per attempt, not per message). That is [TtsTimeouts.UNARY_MS] for unary binds
 *    (`capabilities == null`) and for whole-message-per-chunk binds, and
 *    [TtsTimeouts.FIRST_CHUNK_MS] per streaming attempt otherwise. After the first chunk the
 *    stream is bounded only by the per-chunk idle timeout, never by a whole-message wall
 *    clock.
 * 6. Outcomes: a failure before any audio was heard is retried/fall back to the local voice; a
 *    failure after audio was heard aborts the remainder (cancel the queue AND the session job
 *    as soon as the failure is observed, so buffered chunks do not keep playing), keeps the
 *    rest silent, and is reported ONCE as [OnlineTtsFailureOutcome.PARTIAL]. A backend error
 *    alone only `finish`es the queue (buffered chunks drain); the router owns the abort
 *    `cancel()`. Cancellation (barge-in/stop/supersession) cancels the session job and the
 *    queue; nothing further plays.
 */
interface OnlineTtsBackend {
    /** Stable id matched against the `tts_source` preference and [OnlineProviderCatalog.ALL]. */
    val id: String

    /** True when this backend's API key/config is present and usable. */
    suspend fun configured(): Boolean

    /** Fire-and-forget: opens the connection to the synthesis host ahead of the first speech. */
    suspend fun prewarm() {}

    /**
     * Binds this backend for one reply or single speech: resolves transport, connection, voice,
     * model, language, identity and stream capabilities ONCE for [gender] and returns them as a
     * [BoundSpeech]. Every synthesis call of that speech goes through the returned object, so
     * identity and audio can never come from different transports or settings.
     *
     * Throws [IOException] when the backend has no usable connection.
     */
    suspend fun bind(gender: TtsGender): BoundSpeech
}

/**
 * One reply's (or single speech's) bound view of an [OnlineTtsBackend]: the transport,
 * connection, voice, model, language, identity and capabilities resolved at
 * [OnlineTtsBackend.bind]. See [OnlineTtsBackend] for the whole-message contract and the
 * session flow the router drives.
 */
interface BoundSpeech {
    /** Backend id of the bound transport; same value as [OnlineTtsBackend.id]. */
    val backendId: String

    /** Everything besides the text that decides the audio for this speech (transport, model,
     *  voice, locale, output format), or null when the backend cannot describe it -- its
     *  phrases are then cached in memory only, never persisted across restarts. */
    val identity: String?

    /** What the bound transport can deliver for this speech, or null when it cannot stream and
     *  the router must use [synthesize]. */
    val capabilities: StreamCapabilities?

    /** Deadline for the first audio of ONE attempt of this speech: [TtsTimeouts.UNARY_MS] for a
     *  unary bind ([capabilities] is null, the whole-call budget of [synthesize]) and for a
     *  whole-message-per-chunk bind ([StreamCapabilities.wholeMessagePerChunk]), otherwise the
     *  per-attempt [TtsTimeouts.FIRST_CHUNK_MS]. There is no whole-message wall-clock cap
     *  after the first chunk. */
    val firstChunkDeadlineMs: Long
        get() {
            val caps = capabilities
            return if (caps == null || caps.wholeMessagePerChunk) {
                TtsTimeouts.UNARY_MS
            } else {
                TtsTimeouts.FIRST_CHUNK_MS
            }
        }

    /** Synthesizes [text] as one whole-message unary request. Throws [IOException] on any
     *  failure (network, API error, empty audio, ...). The router uses it when [capabilities]
     *  is null. */
    suspend fun synthesize(text: String): TtsPcm

    /**
     * Streams the whole message [SpeechRequest.text] in ONE request, delivering mono PCM chunks
     * tagged with [SpeechRequest.messageId] and their sample rate as they arrive (never an
     * empty chunk). Every chunk of one stream carries the same sample rate; the first chunk's
     * rate is the playback rate for the message.
     *
     * Throws [IOException] on any failure, including a stream that ends without its protocol
     * terminator (truncated) and a stream that ends without audio. Default: one whole-message
     * chunk from [synthesize]. A backend whose chunks stream progressively
     * (`capabilities?.wholeMessagePerChunk == false`) must override this with its real stream;
     * a `wholeMessagePerChunk = true` backend may rely on this default.
     */
    suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        val pcm = synthesize(request.text)
        if (pcm.samples.isEmpty()) throw IOException("$backendId TTS: empty audio")
        sink.onChunk(SpeechChunk(request.messageId, 0, pcm.samples, pcm.sampleRate))
    }
}
