package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.stage.ListeningOutput
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One list-card choice the voice layer resolved against the visible list card (Sections 4.10,
 * 4.11). [option] is the row's 1-based ordinal; for a row rendered from an entity [ref] is that
 * entity's ref and [label] its name, while an option row carries only its [label] text.
 */
data class VoicePick(
    val cardId: String,
    val option: Int,
    val label: String,
    val ref: EntityRef? = null,
)

/**
 * Card-anchor geometry of the assistant overlay in absolute pixels: the pill and dialog bounds
 * the card window anchors below. Mirrors the voice overlay's geometry so the assistant layer
 * does not depend on the UI package.
 */
data class CardAnchor(
    val x: Int,
    val pillBottomY: Int,
    val dialogBottomY: Int,
    val screenHeightPx: Int,
)

/** Receives the current card-anchor geometry; called on the voice layer's thread. */
fun interface CardAnchorSink {
    /** Publishes [anchor], or null while the assistant overlay is hidden. */
    fun onAnchor(anchor: CardAnchor?)
}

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

    /** List-card choices the voice layer resolved against the visible list card. */
    val picks: SharedFlow<VoicePick>

    /** Emits when the voice session ends (silence auto-stop, PTT off, fatal capture error). */
    val sessionEnded: SharedFlow<Unit>

    /**
     * Emits when the driver presses push-to-talk while the assistant is speaking or thinking
     * (barge-in, Section 4.10): the bridge interrupts speech and cancels the running turn.
     */
    val bargeIns: SharedFlow<Unit>

    /** True while ASR reports the driver speaking; pauses the visible card's countdown ring. */
    val driverSpeaking: StateFlow<Boolean>

    /** Current card-anchor geometry of the voice overlay, or null while it is hidden. */
    val cardAnchor: StateFlow<CardAnchor?>

    /**
     * Applies the Stage's microphone guidance (Section 4.10): [ListeningOutput.Listen] keeps
     * the session listening for the window in the given mode; [ListeningOutput.Close] closes
     * the microphone and the voice session. The bridge de-duplicates closes (a call closes the
     * session once), so the port may treat [ListeningOutput.Close] as idempotent.
     */
    fun applyListening(output: ListeningOutput)

    /**
     * The driver tapped a card while another tap was still in flight (Section 4.11: a second
     * tap is ignored with an earcon). The bridge calls this on the tap's thread without
     * blocking; the default is a no-op until the voice layer wires its busy earcon (P4-U2).
     */
    fun onTapIgnored() {}
}
