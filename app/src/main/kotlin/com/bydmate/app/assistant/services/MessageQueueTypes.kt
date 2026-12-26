package com.bydmate.app.assistant.services

/**
 * One chat with the messages to present.
 *
 * [chatKey] and [messageKeys] are opaque identifiers chosen by the caller; they must not contain
 * message text or names. [isSilentGroup] marks a group set to "silent": no chime and no spoken offer.
 */
data class QueueChat(
    val chatKey: String,
    val messageKeys: List<String>,
    val canReply: Boolean,
    val isSilentGroup: Boolean = false,
)

/** Why the phone or the inbox no longer holds a chat. */
enum class QueueRemovalReason {
    /**
     * Read on the phone. Once the app read the chat itself, the questions of the exchange stay
     * (Q-6); only the removed messages the app has not read leave the queue.
     */
    READ,

    /** Notification left for another reason; treated like [READ]. */
    OTHER,

    /** The notification was dismissed on the phone. */
    DISMISSED,

    /** The chat was answered on the phone. */
    ANSWERED,

    /** The inbox dropped the chat because of its age. */
    EXPIRED,
}

/** What stopped a step that was already delivered. */
enum class QueueInterruption {
    /** The driver spoke over it. */
    BARGE_IN,

    /** A phone call took over. */
    CALL,
}

/** Why a [QueueStep.Read] is wanted; decides how soon the caller may speak it. */
enum class QueueReadTrigger {
    /** Automatic reading. Goes through the initiative engine. */
    AUTOMATIC,

    /** The driver said yes to a question of this exchange. */
    ACCEPTED,

    /** A Play tap: speak as soon as the assistant is free, never over it. */
    PLAY_TAP,

    /** `messages{read}` in the running turn: speak at once, without the initiative engine. */
    DRIVER_REQUEST,
}

/**
 * The single thing [MessageQueue] wants done next.
 *
 * [token] is unique per step for the lifetime of the queue. [announcesSender] is true when the chat
 * differs from the one of the last delivered step (Q-11).
 */
sealed interface QueueStep {
    val token: Long
    val chatKey: String
    val announcesSender: Boolean

    /** Shows the strip, and asks "Shall I read it?" when [asksAloud]. */
    data class Offer(
        override val token: Long,
        override val chatKey: String,
        override val announcesSender: Boolean,
        val messageKeys: List<String>,
        val asksAloud: Boolean,
        val chimes: Boolean,
    ) : QueueStep

    /**
     * Reads [messageKeys] aloud. An empty list means: go on where the chat's last read-out stopped
     * (the caller keeps that position).
     */
    data class Read(
        override val token: Long,
        override val chatKey: String,
        override val announcesSender: Boolean,
        val messageKeys: List<String>,
        val trigger: QueueReadTrigger,
        val chimes: Boolean,
    ) : QueueStep

    /** Asks whether to read the text left over. */
    data class AskContinue(
        override val token: Long,
        override val chatKey: String,
        override val announcesSender: Boolean,
    ) : QueueStep

    /** Asks whether to reply; the answer is a normal conversation. */
    data class AskReply(
        override val token: Long,
        override val chatKey: String,
        override val announcesSender: Boolean,
    ) : QueueStep
}

/**
 * Input of [MessageQueue]. [atMs] is monotonic elapsed time in milliseconds.
 *
 * Events carrying a `token` answer the step with that token; they are ignored when that step was
 * replaced, cancelled or already ended.
 */
sealed interface QueueEvent {
    val atMs: Long

    /** A new message. Not sent for groups set to "ignore". */
    data class MessageArrived(
        override val atMs: Long,
        val chatKey: String,
        val messageKey: String,
        val canReply: Boolean,
        val isSilentGroup: Boolean = false,
    ) : QueueEvent

    /**
     * The phone or the inbox dropped messages of one chat.
     *
     * [messageKeys] are the removed messages; an empty list means the whole chat. Name them whenever
     * they are known: an empty list also drops messages that arrived after the ones the sender of the
     * removal had seen. Only while a [QueueStep.AskReply] is delivered does an empty list spare the
     * newer messages (except for [QueueRemovalReason.EXPIRED]), because the driver's own reply
     * removes the notification.
     */
    data class MessagesRemoved(
        override val atMs: Long,
        val chatKey: String,
        val reason: QueueRemovalReason,
        val messageKeys: List<String> = emptyList(),
    ) : QueueEvent

    /** All message content was cleared, or messages were switched off (Q-8). */
    data class ContentCleared(override val atMs: Long) : QueueEvent

    /** Settings and "be quiet". Until the first one: no automatic reading, ask aloud, not quiet. */
    data class PolicyChanged(
        override val atMs: Long,
        val readsAutomatically: Boolean,
        val asksAloud: Boolean,
        val isQuiet: Boolean,
    ) : QueueEvent

    /**
     * Play on a strip: one chat, or all chats of the earlier-messages summary in order (Q-12).
     * A chat listed more than once counts once, at its first place, with all its messages.
     */
    data class PlayTapped(override val atMs: Long, val chats: List<QueueChat>) : QueueEvent

    /** ✕ on a strip or card. */
    data class DismissTapped(override val atMs: Long, val chatKey: String) : QueueEvent

    /** `messages{read}` in a running turn: the chat takes the floor at once (Q-5). */
    data class ReadRequested(override val atMs: Long, val chat: QueueChat) : QueueEvent

    /** The step started to show or speak; from now on it is not replaced by new messages. */
    data class StepDelivered(override val atMs: Long, val token: Long) : QueueEvent

    /**
     * The step was refused, expired or could not be spoken. Its messages stay unread and are not
     * presented again; messages that joined the chat meanwhile are.
     */
    data class StepFailed(override val atMs: Long, val token: Long) : QueueEvent

    /** A delivered step was stopped before its end. */
    data class StepInterrupted(
        override val atMs: Long,
        val token: Long,
        val cause: QueueInterruption,
    ) : QueueEvent

    /** Strip and question window of an [QueueStep.Offer] are both gone without an answer. */
    data class OfferClosed(override val atMs: Long, val token: Long) : QueueEvent

    /** Yes or no to an [QueueStep.Offer] or [QueueStep.AskContinue]; send it before [AssistantIdle]. */
    data class Answered(override val atMs: Long, val token: Long, val isYes: Boolean) : QueueEvent

    /**
     * A [QueueStep.Read] played to its end. [hasLeftover] is true when the chat still has text
     * that was not read, from this or an earlier part.
     */
    data class ReadFinished(override val atMs: Long, val token: Long, val hasLeftover: Boolean) : QueueEvent

    /** The driver started something unrelated to the exchange (Q-6). */
    data class DriverMovedOn(override val atMs: Long) : QueueEvent

    /** The assistant became busy in the sense of Q-2. */
    data class AssistantBusy(override val atMs: Long) : QueueEvent

    /** The assistant became idle again: no session, window, turn, speech or other hold (Q-2). */
    data class AssistantIdle(override val atMs: Long) : QueueEvent

    /** Time passed; send it when [QueueSnapshot.nextDueAtMs] is reached (Q-9). */
    data class ClockAdvanced(override val atMs: Long) : QueueEvent
}

/** Inbox bookkeeping the queue asks for as the result of one event. */
sealed interface QueueEffect {
    val chatKey: String

    /** The driver said no to the offer: dismiss the chat. */
    data class Dismiss(override val chatKey: String) : QueueEffect

    /** The driver said no to continuing: these partly read messages count as played. */
    data class MarkPlayed(override val chatKey: String, val messageKeys: List<String>) : QueueEffect
}

/**
 * State of the queue after one event.
 *
 * [revision] grows with every event, so a caller on several threads can drop an older [step] and
 * [floorChatKey]; [effects] belong to this event only and must always be applied.
 * [nextDueAtMs] is when [QueueEvent.ClockAdvanced] is due, or null when no timeout runs.
 */
data class QueueSnapshot(
    val revision: Long,
    val floorChatKey: String?,
    val step: QueueStep?,
    val nextDueAtMs: Long?,
    val effects: List<QueueEffect>,
)
