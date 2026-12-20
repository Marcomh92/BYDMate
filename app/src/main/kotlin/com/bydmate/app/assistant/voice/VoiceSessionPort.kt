package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The voice-layer session contract [AssistantVoiceBridge] maps onto the assistant engine and
 * Stage (Section 4.10).
 *
 * P4-U2 implements this interface in `VoiceController`; P2-T1 drives the bridge with a fake.
 * The port owns the microphone, ASR and the voice overlay; the bridge owns turns, Stage
 * updates and sensitive-action proposals — so every stream here is one-way from the voice
 * layer into the bridge and [applyListening] is the only call back into the voice layer.
 */
interface VoiceSessionPort {
    /** Final ASR transcripts of driver utterances, in recognition order. */
    val utterances: SharedFlow<String>

    /** Emits when the voice session ends (silence auto-stop, PTT off, fatal capture error). */
    val sessionEnded: SharedFlow<Unit>

    /**
     * Emits when the driver presses push-to-talk while the assistant is speaking or thinking
     * (barge-in, Section 4.10): the bridge interrupts speech and cancels the running turn. The
     * voice layer also resets its own listening window on the barge-in; the bridge cancels the
     * Stage's open window and reports [ListeningOutput.Cancel].
     */
    val bargeIns: SharedFlow<Unit>

    /**
     * Emits when an utterance was claimed by an offline command inside the voice layer and so
     * never reached [utterances]: the Stage drops its listening window, which the command's
     * follow-up replaces. Empty by default for ports without offline commands.
     */
    val localUtterances: Flow<Unit>
        get() = emptyFlow()

    /**
     * True while the voice session (microphone) is open. A port that cannot tell reports true, so
     * [applyListening] is always forwarded to it.
     */
    val isSessionOpen: Boolean
        get() = true

    /**
     * True while ASR reports the driver speaking; pauses the visible card's countdown ring and
     * the Stage's listening-window timer, which restarts when the driver stops speaking.
     */
    val driverSpeaking: StateFlow<Boolean>

    /**
     * Applies the Stage's microphone guidance (Section 4.10): [ListeningOutput.Listen] keeps
     * the session listening for the window in the given mode; [ListeningOutput.Close] closes
     * the microphone and the voice session; [ListeningOutput.Cancel] resets the session's
     * listening window (its timer and mode) without closing the session or the microphone, so
     * the controller's old window timer cannot end a session that new speech or a new turn is
     * using — the next [ListeningOutput.Listen] starts a fresh window. The bridge de-duplicates
     * closes (a call closes the session once), so the port may treat [ListeningOutput.Close] as
     * idempotent.
     */
    fun applyListening(output: ListeningOutput)

    /**
     * Opens a voice session that starts with a listening window of [windowMs] in [mode]: a card
     * tap after the session closed asked the driver something, so the spoken answer must be
     * heard (the bridge calls this only while [isSessionOpen] is false). Returns whether a
     * session was started; false (the default) when voice is off, a session is starting or the
     * recognizer is not ready. True can also mean a warm-up was started instead: the session
     * may then never open (for example when voice is disabled by the time the warm-up ends), and
     * [isSessionOpen] stays false meanwhile.
     */
    fun openSession(mode: ListeningMode, windowMs: Long): Boolean = false

    /**
     * The driver tapped a card while another tap was still in flight (Section 4.11: a second
     * tap is ignored with an earcon). The bridge calls this on the tap's thread without
     * blocking; the default is a no-op until the voice layer wires its busy earcon (P4-U2).
     */
    fun onTapIgnored() {}
}
