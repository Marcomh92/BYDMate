package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.voice.VoiceRecording

/**
 * Role of one spoken message the Stage queues (Section 4.10, AV-14). [APP_PHRASE] is an app
 * utterance outside a turn, such as an initiative question (Section 4.8.5).
 */
internal enum class SpeechRole { REPLY, FAILURE, CALL_ANNOUNCEMENT, WAIT_CUE, SPOKEN_LIST, BUTTON_CONFIRMATION, APP_PHRASE }

/**
 * One message queued to speech: [spoken] goes to TTS, [displayed] appears in the transcript at
 * audio start (blank adds no line). With a [recording] that is played instead and [spoken] is
 * blank.
 */
internal data class SpokenMessage(
    val role: SpeechRole,
    val spoken: String,
    val displayed: String,
    val recording: VoiceRecording? = null,
    /** What the model is told was said; a copy that renames the chat keeps the original. */
    val modelText: String = spoken,
    /** The line in the session transcript; a copy that names the chat keeps the original. */
    val transcriptText: String = displayed,
)

/** What one speech queue belongs to. */
internal enum class BatchRole {
    /** The wait cue of a turn still waiting for its output. */
    WAIT_CUE,

    /** A turn output's speech. */
    TURN,

    /** An app phrase outside a turn: a button confirmation or a call announcement. */
    APP_PHRASE,
}

/** One speech queue the Stage started; its message ids index [messages]. */
internal class SpeechBatch(
    val role: BatchRole,
    val turn: TurnTimeline?,
    val messages: List<SpokenMessage>,
) {
    val started = BooleanArray(messages.size)
    val ended = BooleanArray(messages.size)

    /** Recordings that could not be played, or not to their end. */
    val failed = BooleanArray(messages.size)
    var drained: Boolean = false

    /** True when the batch was stopped rather than drained by its queue. */
    var wasStopped: Boolean = false

    /** True when a phone call, not speech or the driver, stopped this batch. */
    var cutByCall: Boolean = false

    /** The message card still to be shown at the batch's first audio. */
    var messageCard: MessageCard? = null

    /** Runs once, at the first audio of the batch. */
    var onStarted: (() -> Unit)? = null

    /** The exchange of [messageCard] was released before the card was shown: it isn't held. */
    var isMessageCardReleased: Boolean = false

    /** When the batch was queued for speech, on the Stage's monotonic clock. */
    var queuedAtMs: Long = 0L

    /** True for a word-for-word message read-out batch (Section 4.6.4); see [readOut]. */
    var readOut: Boolean = false

    /** True for the phrase of a terminal button result: the normal close rules apply once it drained. */
    var endsInteraction: Boolean = false

    /**
     * Listening hint an app-phrase batch opens once its audio drained (Section 4.8.5): a
     * [ListeningHint.QUESTION] phrase opens a [ListeningMode.QUESTION] window of
     * `QUESTION_LISTEN_MS`. Turn batches carry their hint on the turn timeline instead.
     */
    var listeningHint: ListeningHint? = null

    /**
     * Callback run once this batch drained (or, for an app phrase displayed without speech, once
     * it was shown), outside the Stage lock. Used by the ringing-call announcement to open its
     * answer window only after the announcement finished playing (plan CLL-01).
     */
    var onDrained: (() -> Unit)? = null

    /**
     * Set for an app phrase the app itself must not cut (contract C5): when other speech or a
     * call takes its place before it drained, the phrase is held and spoken again later.
     */
    var protectedPhrase: HeldPhrase? = null

    /** How a message read-out whose queue ran to its end turned out. */
    fun drainedReadOutResult(): MessageReadOutResult {
        val hasUnplayed = messages.indices.any { failed[it] || (messages[it].recording != null && !started[it]) }
        return when {
            failed.any { it } -> MessageReadOutResult.UNPLAYABLE
            started.none { it } -> MessageReadOutResult.NOT_SPOKEN
            hasUnplayed -> MessageReadOutResult.UNPLAYABLE
            else -> MessageReadOutResult.FINISHED
        }
    }
}

/** An app phrase spoken or waiting to be spoken, with the listening window it asks for. */
internal class HeldPhrase(val text: String, val listeningHint: ListeningHint?, var heldAtMs: Long)

/** One surface request of a turn, staged until its anchor fires. */
internal sealed interface StagedSurface {
    val anchor: SurfaceAnchor

    /** Request order within the turn. */
    val order: Int

    data class Show(
        val card: CardSpec,
        override val anchor: SurfaceAnchor,
        val isDefault: Boolean,
        override val order: Int,
    ) : StagedSurface

    data class Close(override val anchor: SurfaceAnchor, override val order: Int) : StagedSurface
}

/**
 * The timeline state of one turn between `Stage.onTurnStarted` and its speech drain (or
 * cancellation); [token] is the value `onTurnStarted` returns and `onTurnOutput` accepts to bind
 * an output to this turn.
 */
internal class TurnTimeline(val token: Long) {
    var awaitingOutput: Boolean = true
    var waitCuePlayed: Boolean = false
    var waitCueTimer: StageTimer? = null
    var stallTimer: StageTimer? = null
    var turnId: Long? = null
    var trace: TurnTrace? = null
    var replyMessageIndex: Int? = null
    var listeningHint: ListeningHint? = null
    var closeAfterSpeech: Boolean = false

    /** True for a typed turn (debug chat, Settings agent test): its window never opens a microphone session. */
    var isTyped: Boolean = false
    var done: Boolean = false

    /**
     * True for a turn the driver started: a confirmation card's countdown stands still until the
     * turn's output arrives, so an answer given in time is not lost to model latency.
     */
    var holdsCardClock: Boolean = false
    val staged = mutableListOf<StagedSurface>()
}

/**
 * The confirmed visible card plus its countdown ring (Section 4.10); [token] is the show attempt
 * that attached it.
 */
internal class VisibleEntry(
    /** Replaced only by a newer version of the same card (a message card gaining content). */
    var card: CardSpec,
    val visible: VisibleCard,
    val trace: TurnTrace?,
    val ttl: CardTtl,
    val token: Long,
)

/**
 * A card the Stage asked the surface to show and has not seen attached yet (Section 4.10).
 * [token] identifies the show attempt so surface callbacks of a superseded attempt are ignored.
 */
internal class PendingShow(
    val token: Long,
    /** Replaced only by a newer version of the same card (a message card gaining content). */
    var card: CardSpec,
    val trace: TurnTrace?,
    val turnId: Long?,
    val ttl: CardTtl,
    val isDefault: Boolean,
)

/** A call the Stage has to announce and dial (Section 4.9). */
internal class PendingCall(val request: DialRequest, val announcement: CallAnnouncement?) {
    var batch: SpeechBatch? = null
    var announcementIndex: Int? = null
    var announcementStarted: Boolean = false
    var dialed: Boolean = false
    var enqueueDeadline: StageTimer? = null
    var audioDeadline: StageTimer? = null

    /** Cancels both announcement deadlines; the dial is placed or abandoned. */
    fun cancelTimers() {
        enqueueDeadline?.cancel()
        enqueueDeadline = null
        audioDeadline?.cancel()
        audioDeadline = null
    }
}

/**
 * The listening window that is currently open (Section 4.10). [windowMs] is its full length;
 * [timer] is cleared while the driver speaks and re-armed for the full window afterwards.
 * A [closeOnly] window never opened the microphone: it only delays the session close of a
 * displayed reply, so the voice layer is not told when it is cancelled.
 */
internal class ListeningWindow(val mode: ListeningMode, val windowMs: Long, val closeOnly: Boolean = false) {
    var timer: StageTimer? = null

    /** [Stage]'s clock instant no restart carries a question window past; null without a cap. */
    var deadlineMs: Long? = null

    /** Ends a question window at [deadlineMs], also while driver speech holds [timer]. */
    var capTimer: StageTimer? = null

    fun cancelTimers() {
        timer?.cancel()
        timer = null
        capTimer?.cancel()
        capTimer = null
    }
}
