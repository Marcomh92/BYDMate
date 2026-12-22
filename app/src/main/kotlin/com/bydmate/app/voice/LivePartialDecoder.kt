package com.bydmate.app.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Interim ("live") transcription for one utterance by re-decoding the speech collected so far.
 *
 * The sherpa-onnx offline recognizer has no partial-result API, so this uses the official
 * simulate-streaming shape instead: keep a bounded app-owned copy of the phrase's PCM and run a
 * fresh whole-buffer decode on a background coroutine every [CADENCE_MS] of speech, with at most
 * one decode in flight. Except for the decode launched on [scope], every method is called from
 * the collector coroutine: [start] on a phrase's first in-speech frame, [add] on every following
 * in-speech frame, [drain] to pick up the newest improved text and emit it on its own
 * `FlowCollector` (partials are never emitted from the decode coroutine), and [reset] when the
 * phrase ends.
 *
 * Decode work is bounded by [MAX_BUFFER_MS] (the buffer stops growing past the cap, so a long
 * phrase stops producing partials until the final decode) and by the single in-flight rule. A
 * decode that finishes after [reset] (a segment was drained or the flow was cancelled) is
 * discarded by the generation counter. The phrase buffer starts at the first in-speech frame, so
 * the VAD pre-roll prefix that the final segment may include is not part of interim decodes: an
 * interim can briefly miss a clipped onset syllable the final transcript shows.
 *
 * Contracts the injected [decode] must honour:
 * - It runs on a coroutine of [scope] and may be a blocking, non-suspending JNI call: [reset] and
 *   cancellation only cancel it logically and cannot interrupt the call, so the caller's
 *   structured scope waits for an in-flight decode to return (at most one, bounded by
 *   [MAX_BUFFER_MS] of audio).
 * - It runs concurrently with the caller's own final decode of the phrase on the same recognizer
 *   (an in-flight partial is not interrupted when the phrase ends); the recognizer must be safe
 *   for concurrent decodes on fresh per-call streams.
 * - A failure is swallowed (the final decode and its `DecodeFailed` path stay the only error
 *   channel); cancellation is rethrown.
 */
internal class LivePartialDecoder(
    private val scope: CoroutineScope,
    private val sampleRate: Int,
    private val decode: suspend (FloatArray) -> String,
    private val firstDelayMs: Long = FIRST_DELAY_MS,
    private val cadenceMs: Long = CADENCE_MS,
    private val maxBufferMs: Long = MAX_BUFFER_MS,
) {
    private val maxSamples = (sampleRate * maxBufferMs / 1000L).toInt()
    private val frames = ArrayList<FloatArray>()
    private val results = Channel<String>(Channel.CONFLATED)
    private val generation = AtomicInteger(0)
    private var job: Job? = null
    private var totalSamples = 0
    private var speechMs = 0L
    private var nextDecodeAtMs = firstDelayMs
    private var lastEmitted: String? = null

    /** Starts a new phrase with its first in-speech [frame], dropping any previous phrase state. */
    fun start(frame: FloatArray) {
        reset()
        add(frame)
    }

    /** Appends an in-speech [frame] and launches a background re-decode once the cadence allows. */
    fun add(frame: FloatArray) {
        if (frame.isEmpty() || totalSamples >= maxSamples) return
        val room = maxSamples - totalSamples
        val accepted = if (frame.size <= room) frame else frame.copyOf(room)
        frames.add(accepted)
        totalSamples += accepted.size
        speechMs = totalSamples * 1000L / sampleRate
        if (speechMs < nextDecodeAtMs || job?.isActive == true) return
        launchDecode()
    }

    /**
     * Returns the newest interim text to show, or null when there is nothing new: a decode has
     * not finished, the text is blank, unchanged, or shorter than the last returned text (a
     * flickering tail is not worth a visible jump backwards). Must be called from the collector
     * coroutine.
     */
    fun drain(): String? {
        var latest: String? = null
        var received = false
        while (true) {
            val text = results.tryReceive().getOrNull() ?: break
            received = true
            latest = text
        }
        if (!received) return null
        // The decode finished at the current speech position: count the next cadence from here so
        // a decode that overran the cadence spaces the next one out instead of doubling CPU load.
        nextDecodeAtMs = maxOf(nextDecodeAtMs, speechMs + cadenceMs)
        val text = latest?.trim().orEmpty()
        val previous = lastEmitted
        if (text.isEmpty() || text == previous) return null
        if (previous != null && text.length < previous.length) return null
        lastEmitted = text
        return text
    }

    /** Cancels an in-flight decode and clears the phrase buffer, cadence and pending result. */
    fun reset() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
        frames.clear()
        totalSamples = 0
        speechMs = 0L
        nextDecodeAtMs = firstDelayMs
        lastEmitted = null
        while (results.tryReceive().isSuccess) {
            // drop a result the cancelled phrase never emitted
        }
    }

    private fun launchDecode() {
        val snapshot = FloatArray(totalSamples)
        var offset = 0
        for (frame in frames) {
            frame.copyInto(snapshot, offset)
            offset += frame.size
        }
        val requestedGeneration = generation.get()
        nextDecodeAtMs = speechMs + cadenceMs
        job = scope.launch {
            // A failed interim decode must never tear down the session; the final decode and its
            // DecodeFailed path stay the only error channel. Cancellation still propagates.
            val text = runCatching { decode(snapshot) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return@launch
            if (generation.get() == requestedGeneration) results.trySend(text)
        }
    }

    internal companion object {
        /** Speech needed before the first partial decode; short commands finish without one. */
        const val FIRST_DELAY_MS = 1_000L

        /** New in-speech audio between partial decodes (before the overrun adaptation). */
        const val CADENCE_MS = 1_200L

        /** Cap on buffered speech; bounds the O(n²) re-decode work for a long phrase. */
        const val MAX_BUFFER_MS = 8_000L
    }
}
