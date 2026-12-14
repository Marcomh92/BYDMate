package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender

/** Result of one online synthesis: mono PCM float samples and their sample rate. */
data class TtsPcm(val samples: FloatArray, val sampleRate: Int)

/** A cloud TTS provider descriptor in [OnlineProviderCatalog]. [TtsRouter] synthesizes through
 *  this; a failed clause is retried/reconnected on the same provider up to the retry bounds and
 *  only then does the rest of the reply switch to the offline engine, with the failure reported
 *  once. */
interface OnlineTtsBackend {
    /** Stable id matched against the `tts_source` preference and [OnlineProviderCatalog.ALL]. */
    val id: String

    /** Synthesizes [text] respecting [gender]. Throws on any failure (network, API error, etc). */
    suspend fun synthesize(text: String, gender: TtsGender): TtsPcm

    /** True when this backend's API key/config is present and usable. */
    suspend fun configured(): Boolean

    /** Everything besides the text that decides the audio for [gender] (transport, model, voice
     *  id, output format), or null when this backend cannot describe it -- its phrases are then
     *  cached in memory only, never persisted across restarts. */
    suspend fun voiceIdentity(gender: TtsGender): String? = null

    /** Fire-and-forget: opens the connection to the synthesis host ahead of the first sentence. */
    suspend fun prewarm() {}

    /** Sample rate of [synthesizeStream]'s chunks, or null when this backend cannot stream with
     *  the current settings -- the router then synthesizes whole clauses. */
    suspend fun streamSampleRate(): Int? = null

    /** Primary streaming contract: what the transport can deliver for the current settings, or
     *  null when it cannot stream (the router then falls back to [synthesize] for the clause).
     *  Default adapts the legacy [streamSampleRate] shape without word alignment. */
    suspend fun streamCapabilities(): StreamCapabilities? =
        streamSampleRate()?.let { StreamCapabilities(it, wordAlignment = false) }

    /** Synthesizes one clause, delivering mono PCM chunks tagged with its clause id as they
     *  arrive (never an empty one). Throws on any failure, like [synthesize]. Default: one
     *  whole-clause chunk from [synthesize], which keeps legacy backends working unchanged. */
    suspend fun synthesizeStream(request: SpeechRequest, sink: SpeechChunkSink) {
        val pcm = synthesize(request.text, request.gender)
        if (pcm.samples.isEmpty()) throw java.io.IOException("${id} TTS: empty audio")
        sink.onChunk(SpeechChunk(request.clauseId, 0, pcm.samples, pcm.sampleRate))
    }

    /** Synthesizes [text] delivering mono PCM chunks to [onChunk] as they arrive (never an empty
     *  one). Throws on any failure, like [synthesize]. Default: the whole text as one chunk. */
    suspend fun synthesizeStream(text: String, gender: TtsGender, onChunk: (FloatArray) -> Unit) {
        val pcm = synthesize(text, gender)
        if (pcm.samples.isEmpty()) throw java.io.IOException("${id} TTS: empty audio")
        onChunk(pcm.samples)
    }
}
