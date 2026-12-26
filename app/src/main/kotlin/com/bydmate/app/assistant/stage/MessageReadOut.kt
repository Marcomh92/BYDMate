package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.voice.VoiceRecording

/** One part of a [MessageReadOut], played in order as one message of the speech batch. */
sealed interface ReadOutPart {
    /** Text spoken with the read-out voice, as one speech request. */
    class Speech(val text: String) : ReadOutPart {
        override fun toString(): String = "Speech(redacted)"
    }

    /** A voice message, played as it is. It is never sent to a speech provider. */
    class Recording(val recording: VoiceRecording) : ReadOutPart {
        override fun toString(): String = "Recording(redacted)"
    }
}

/**
 * A message read-out for [Stage.startMessageReadOut].
 *
 * @property parts What is heard, in order; blank speech parts are skipped.
 * @property displayed The transcript line, without message text, e.g. `Anna · WhatsApp`.
 * @property card A new message card to show with the first audio, replacing any card on screen;
 *   null leaves the screen as it is, as for the next part of a message already on its card.
 * @property listeningHint The listening window to plan once everything was played.
 */
class MessageReadOut(
    val parts: List<ReadOutPart>,
    val displayed: String,
    val card: MessageCardContent? = null,
    val listeningHint: ListeningHint? = null,
    /** Runs at the first audio, outside the Stage lock; never when nothing was heard. */
    val onStarted: (() -> Unit)? = null,
) {
    override fun toString(): String = "MessageReadOut(parts=${parts.size})"
}

/** What [Stage.startMessageReadOut] did. */
data class MessageReadOutTicket(
    val start: MessageReadOutStart,
    /** Id of the card created for this read-out; null when none was asked for or cards are off. */
    val cardId: String? = null,
)

/** How a queued message read-out ended. */
enum class MessageReadOutResult {
    /** Every part was heard. */
    FINISHED,

    /** The driver, other speech, the session's end or a clearing stopped it. */
    INTERRUPTED_BY_SPEECH,

    /** A phone call stopped it. */
    INTERRUPTED_BY_CALL,

    /** The speech queue ran out without any audio: the message was not heard. */
    NOT_SPOKEN,

    /** The queue ran to its end, but a voice message could not be played, or not to its end. */
    UNPLAYABLE,
}
