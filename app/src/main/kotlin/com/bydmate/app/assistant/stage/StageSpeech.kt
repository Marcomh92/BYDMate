package com.bydmate.app.assistant.stage

import com.bydmate.app.voice.VoiceRecording

/**
 * Message-level audio events of one speech queue the Stage started, mirroring the P2-U1
 * `TtsEngine.SpeechQueue.MessageListener` contract: message ids start at 0 and advance by one at
 * every message boundary ([SpeechQueueHandle.endMessage]); no event arrives after a stop or a
 * superseding queue start. The Stage installs a fresh listener per queue and ignores events of a
 * queue it already superseded.
 *
 * Callbacks may arrive on any thread from [StageSpeech.start] on, including synchronously from
 * inside [SpeechQueueHandle.enqueue] or [SpeechQueueHandle.finish] (a virtual-time or look-ahead
 * double): the Stage binds everything a callback reads, the turn timeline and a pending call
 * included, before it calls [StageSpeech.start]. The listener takes only the Stage's reentrant
 * lock and must not block; a [StageSpeech] implementation must not hold its own lock while it
 * invokes the listener.
 */
interface SpeechEventListener {
    /** Audio of message [id] started (first audible write, INV-410). */
    fun onMessageAudioStart(id: Int)

    /** Audio of message [id] finished. */
    fun onMessageAudioEnd(id: Int)

    /** The recording of message [id] could not be played, or not to its end. */
    fun onMessageAudioFailed(id: Int) {}

    /** Every queued message was played; the queue released the speaker. */
    fun onDrained()
}

/** Control of the speech queue a [StageSpeech] started; the Stage enqueues one message per spoken message. */
interface SpeechQueueHandle {
    /** Appends [text] to the current message; returns false when the text was blank or the queue was superseded. */
    fun enqueue(text: String): Boolean

    /**
     * Makes [recording] the whole of the current message; returns false when the queue was
     * superseded or cannot play recordings.
     */
    fun enqueueRecording(recording: VoiceRecording): Boolean = false

    /** Closes the current message: the next [enqueue] starts message id + 1 (INV-409 pause between messages). */
    fun endMessage()

    /** Signals that no more messages follow; the queue drains asynchronously and calls [SpeechEventListener.onDrained]. */
    fun finish()
}

/**
 * The Stage's path to the speech output (Section 4.10).
 *
 * P2-U4 implements this over the voice stack: [start] begins a fresh `TtsEngine.SpeechQueue`
 * that supersedes current speech, with a `SpeechQueue.MessageListener` forwarding to [listener],
 * and [stop] stops playback (`TtsEngine.stop()`). P2-T1 fakes it over `FakeSpeechSink`.
 */
interface StageSpeech {
    /**
     * Starts a new queue that supersedes current speech, installing [listener] before the first
     * message is enqueued. Returns null when no audio can be produced (TTS off, voice engine not
     * ready); the Stage then treats the turn as displayed (Section 4.10).
     */
    fun start(listener: SpeechEventListener): SpeechQueueHandle?

    /**
     * Starts a queue for a word-for-word message read-out (Section 4.6.4), with [local] true
     * forcing the local voice; the read-out bypasses the phrase cache. Defaults to [start].
     */
    fun startReadOut(listener: SpeechEventListener, local: Boolean = false): SpeechQueueHandle? =
        start(listener)

    /** Stops current playback immediately (interruption); no further events reach the old listener. */
    fun stop()
}
