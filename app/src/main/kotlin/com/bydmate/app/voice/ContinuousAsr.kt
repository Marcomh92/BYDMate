package com.bydmate.app.voice

import kotlinx.coroutines.flow.Flow

/** Segment-level ASR for the continuous session. Emits one Utterance per
 *  VAD-detected phrase; SilenceTick lets the session loop track auto-stop; Partial carries
 *  interim text re-decoded from the phrase in progress (display only, never routed);
 *  PartialCleared drops that interim text when a phrase ends without an Utterance (display
 *  only, never routed). Events arrive in the order of the audio they describe, but a cloud
 *  recognizer reads ahead while a phrase is being recognised, so an event can arrive long after
 *  its audio. */
sealed interface ContinuousAsrEvent {
    data class Utterance(val text: String) : ContinuousAsrEvent {
        /** Where the phrase sat in the audio; null when the recognizer does not know.
         *  Not part of equality. */
        var timing: PhraseTiming? = null
    }
    object SpeechStart : ContinuousAsrEvent
    data class SilenceTick(val silentMs: Long) : ContinuousAsrEvent
    data class Partial(val text: String) : ContinuousAsrEvent
    object PartialCleared : ContinuousAsrEvent
    data class DecodeFailed(val reason: String) : ContinuousAsrEvent
    /** A phrase the [PhraseGate] refused: it was never recognised. */
    object PhraseIgnored : ContinuousAsrEvent
}

/**
 * Position of one phrase in the audio of its [ContinuousAsr.transcribe] collection: [firstFrame]
 * and [lastFrame] are zero-based indexes into the collected pcm flow (speech detected, segment
 * closed), [closedAtNs] is the [System.nanoTime] at which the segment closed.
 */
class PhraseTiming(val firstFrame: Int, val lastFrame: Int, val closedAtNs: Long)

/**
 * Decides, phrase by phrase, whether the recognizer listens to what it hears. Frame indexes are
 * those of [PhraseTiming]. Called from the frame loop, [onRecognised] possibly from another thread.
 */
interface PhraseGate {
    /**
     * Whether the phrase heard so far, from [firstFrame] to [lastFrame], counts as speech to the
     * assistant. While it does not, it is reported as silence.
     */
    fun isHeard(firstFrame: Int, lastFrame: Int): Boolean

    /** Whether the closed [phrase] is recognised; false drops it before any recognition. */
    fun accepts(phrase: PhraseTiming): Boolean

    /** The sound to recognise the accepted [phrase] from; [segment] is what the recognizer heard. */
    fun audio(phrase: PhraseTiming, segment: FloatArray): FloatArray = segment

    /** The outcome of an accepted [phrase]: whether it held any words. Not called when the
     *  recognition failed. */
    fun onRecognised(phrase: PhraseTiming, hasText: Boolean)

    /** Listens to everything. */
    object Open : PhraseGate {
        override fun isHeard(firstFrame: Int, lastFrame: Int) = true
        override fun accepts(phrase: PhraseTiming) = true
        override fun onRecognised(phrase: PhraseTiming, hasText: Boolean) = Unit
    }
}

interface ContinuousAsr {
    fun isReady(): Boolean
    /** True once everything transcribe() builds before it reads the first frame is built. */
    fun isWarm(): Boolean = isReady()
    /** True when listening must not open before [isWarm] (Android 10 head units): there the
     *  build runs after the start cue and swallows the driver's first words. */
    fun requiresWarmBeforeListening(): Boolean = false
    /** Cold flow: collecting consumes pcm frames (16kHz ShortArray), cancelling stops. */
    fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent>
    /** [transcribe] that also calls [onSpeechActivity] when speech starts (true) and ends (false),
     *  as it is heard: a recognition still pending can hold the events back. Called from the frame
     *  loop's thread. Never called by default, nor by a recognizer whose events are not held back. */
    fun transcribe(
        pcm: Flow<ShortArray>,
        onSpeechActivity: (Boolean) -> Unit,
    ): Flow<ContinuousAsrEvent> = transcribe(pcm)
    /** [transcribe] that listens only to the phrases [gate] lets through. A recognizer that cannot
     *  tell phrases apart ignores the gate, which is what the default does. */
    fun transcribe(
        pcm: Flow<ShortArray>,
        gate: PhraseGate,
        onSpeechActivity: (Boolean) -> Unit,
    ): Flow<ContinuousAsrEvent> = transcribe(pcm, onSpeechActivity)
    /** Pre-build the recognizer ahead of the first PTT so its cold model load doesn't
     *  delay transcribe(). Default no-op so fakes/tests don't need to implement it. */
    fun warmUp() {}
    /** Opens the connection to the online recognizer the current selection uses, so the first
     *  phrase does not pay for it. No request for a local recognizer or without a key. */
    suspend fun prewarmConnection() {}
    /** Release cached native handles (e.g. when switching recognition languages). Default no-op. */
    fun release() {}
}
