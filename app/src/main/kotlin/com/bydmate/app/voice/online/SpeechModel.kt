package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender

/**
 * One resumable piece of an answer: a clause that is synthesized as a single streaming request.
 *
 * Clause boundaries are also the resume boundaries. A dropped stream is re-issued from the first
 * clause whose audio was not fully rendered, which bounds the error to one repeated clause and
 * never skips text.
 *
 * [charStart] (inclusive) and [charEnd] (exclusive) are half-open UTF-16 offsets into the full
 * answer text the segmenter was fed; [sentenceIndex] is zero-based across that stream and grows
 * after a clause that finishes a sentence (terminator or newline). [messageIndex] is zero-based
 * and grows after each output-message boundary marked with [SpeechSegmenter.endMessage]; it is
 * out-of-band (never spoken or sent to a backend) and tells playback where to pause between
 * messages.
 */
data class SpeechClause(
    val id: Int,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val sentenceIndex: Int,
    val messageIndex: Int = 0,
)

/**
 * A chunk of mono PCM float samples produced by a backend for one [SpeechClause].
 *
 * [chunkIndex] is zero-based and strictly increasing per [clauseId] in arrival order. [samples]
 * has [sampleRate] Hz and is compared by content in [equals]/[hashCode]. [wordTimings], when
 * present, belong to the clause text.
 */
data class SpeechChunk(
    val clauseId: Int,
    val chunkIndex: Int,
    val samples: FloatArray,
    val sampleRate: Int,
    val wordTimings: List<WordTiming>? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpeechChunk) return false
        return clauseId == other.clauseId &&
            chunkIndex == other.chunkIndex &&
            sampleRate == other.sampleRate &&
            samples.contentEquals(other.samples) &&
            wordTimings == other.wordTimings
    }

    override fun hashCode(): Int {
        var result = clauseId
        result = 31 * result + chunkIndex
        result = 31 * result + samples.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + (wordTimings?.hashCode() ?: 0)
        return result
    }
}

/**
 * Maps a character offset inside the requested text to its audio position.
 *
 * [charIndex] is relative to the clause text. [startMs] and [endMs] are milliseconds relative to
 * the START of that clause's audio as delivered by the provider (i.e. in the audio the provider
 * synthesizes for the request, after any provider-side speed scaling). Only some providers
 * return this; when present, the router resumes at the exact word instead of repeating a whole
 * clause.
 */
data class WordTiming(val charIndex: Int, val startMs: Long, val endMs: Long)

/** Receives streamed chunks in arrival order; suspending so the producer can apply backpressure. */
fun interface SpeechChunkSink {
    suspend fun onChunk(chunk: SpeechChunk)
}

/**
 * One streaming request. [previousText] carries the preceding clause for providers that use it
 * to keep prosody continuous across clause boundaries. [nextText] is reserved for the same
 * purpose and is currently always null: clauses are streamed left to right, so a clause's
 * successor is not yet known when it is requested.
 *
 * [locale] is currently unused by the backends (the router passes null; each backend speaks its
 * configured assistant language, which is also what its voice identity carries). A blank [model]
 * or [voice] means the backend's configured default for the active provider/gender; [speed] is
 * the playback rate multiplier (1.0 = normal).
 */
data class SpeechRequest(
    val text: String,
    val clauseId: Int,
    val gender: TtsGender,
    val locale: String?,
    val model: String,
    val voice: String,
    val previousText: String? = null,
    val nextText: String? = null,
    val speed: Float = 1.0f,
)

/** What a backend's streaming transport can deliver for the current settings. */
data class StreamCapabilities(
    val sampleRate: Int,
    val wordAlignment: Boolean,
    /** True when each chunk is a whole clause from one request/response call, not an audio
     *  stream: the router then allows [TtsTimeouts.WHOLE_CLAUSE_FIRST_CHUNK_MS] for the first chunk. */
    val wholeClausePerChunk: Boolean = false,
)
