package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialRequest

/**
 * Driver-facing transcript of the voice dialog (Section 4.10): the last user line plus the
 * current reply (at most three lines); the full history stays in the voice journal.
 *
 * Called from the Stage's thread while the Stage holds its lock: must not block and must not call
 * back into the Stage.
 */
interface TranscriptSink {
    /** The driver's utterance line appears at ASR final. */
    fun onUserLine(text: String)

    /** A spoken message appears at its own audio start, or at display time with TTS off or a typed turn. */
    fun onReplyLine(text: String)

    companion object {
        /** Sink that shows nothing. */
        val None: TranscriptSink = object : TranscriptSink {
            override fun onUserLine(text: String) = Unit

            override fun onReplyLine(text: String) = Unit
        }
    }
}

/** Why the microphone stays open after a turn's speech drained (Section 4.10). */
enum class ListeningMode {
    /** A list or confirmation card is visible: listen until it closes. */
    CARD,

    /** A question was asked: listen until a list or confirmation closes, or 15 s without a card. */
    QUESTION,

    /** The "Follow-up listening" setting after a statement. */
    FOLLOW_UP,
}

/** Microphone guidance the Stage reports once a turn's speech drained (Section 4.10). */
sealed interface ListeningOutput {
    /**
     * Keep listening for the driver; [windowMs] is the Stage's window from now, capped at the
     * 30 s mic auto-stop. The Stage closes early when the card holding it open closes.
     * [canOpenSession] is false for a typed turn: it never opens a voice session, so the voice
     * layer applies the window only to a session that is already open.
     */
    data class Listen(
        val mode: ListeningMode,
        val windowMs: Long,
        val canOpenSession: Boolean = true,
    ) : ListeningOutput

    /** Close the microphone and the voice session now. */
    data object Close : ListeningOutput

    /**
     * Drop the current listening window without closing the microphone or the voice session:
     * a new turn, a pick, a confirmation, a speech start or a barge-in replaced the window
     * before its time ran out. The next [Listen] opens a fresh window; the session stays as it
     * is. Sent only when a window was open.
     */
    data object Cancel : ListeningOutput
}

/**
 * Sink of the Stage's microphone guidance; P2-U4 maps it onto the voice session. Called from the
 * Stage's thread while the Stage holds its lock: must not block and must not call back into the
 * Stage.
 */
interface ListeningOutputSink {
    /** Called when a listening window opens or closes. */
    fun onListeningOutput(output: ListeningOutput)

    companion object {
        /** Sink that ignores the guidance. */
        val None: ListeningOutputSink = object : ListeningOutputSink {
            override fun onListeningOutput(output: ListeningOutput) = Unit
        }
    }
}

/** Canned confirmation of a harness entity-card button that succeeded (Section 4.11). */
sealed interface ButtonConfirmation {
    /**
     * True when the button's result ends the interaction (a route started or a stop was added):
     * the Stage then closes the session once the phrase drained (after the reading dwell when
     * nothing was spoken), whatever the follow-up setting, instead of leaving the tap's
     * retained window open.
     */
    val isTerminal: Boolean
        get() = this is RouteStarted || this === StopAdded

    /** A Navigate button started a route; [minutes] is the computed ETA when the result carried `eta_min`. */
    data class RouteStarted(val minutes: Int? = null) : ButtonConfirmation

    /** An Add stop button added a stop to the active route. */
    data object StopAdded : ButtonConfirmation

    /** A Navigate button result was `multiple`: several destinations matched, so no route started. */
    data object MultipleMatches : ButtonConfirmation

    /** A Navigate button result was `preview_shown`: the route is shown on the map without guidance. */
    data object PreviewShown : ButtonConfirmation
}

/**
 * Places a call the Stage announced (Section 4.9). P2-U4 implements [dial] with
 * `DialerPort.dial(request.number)` in its scope and reports the outcome through
 * [Stage.onDialOutcome]; the Stage calls it once per call, when the announcement ended or within
 * the 3 s deadline.
 */
fun interface CallDialer {
    /** Places [request]; must not block the Stage's thread. */
    fun dial(request: DialRequest)

    companion object {
        /** Dialer that places nothing. */
        val None: CallDialer = CallDialer { }
    }
}

/**
 * Outcome of [Stage.interrupt] (Section 4.10).
 *
 * @property interrupted True when a live turn or any speech (a turn's speech or an app phrase) was
 *   cut. Only when the model's timeline was cut (a live turn, or a turn's own speech) does the
 *   Stage queue `your reply was interrupted after: "<heardText>"` for the next turn; stopping a
 *   pure app phrase (a button confirmation, a card-button call announcement) queues no reply line.
 * @property heardText The final-reply text the driver actually heard before the interruption, or
 *   empty.
 */
data class InterruptResult(val interrupted: Boolean, val heardText: String)
