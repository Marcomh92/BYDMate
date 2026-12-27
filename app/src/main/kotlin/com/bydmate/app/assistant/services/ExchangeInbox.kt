package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.phonelink.PhoneMedia

/**
 * What the message queue's execution needs from the inbox. Calls never re-enter the queue, so
 * they may be made while it holds its lock; [onMuteChosen] is the exception.
 */
internal interface ExchangeInbox {
    /** The chat with thread ref [chatKey], or null when it is gone or messages are off. */
    fun chat(chatKey: String): ChatSnapshot?

    /** A strip with these messages was shown. */
    fun onAnnounced(chatKey: String, messageIds: Set<String>)

    /**
     * The driver muted this chat or everyone on its strip (M-6). Calls back into the queue, so
     * never call it while holding the queue's lock.
     */
    fun onMuteChosen(chatKey: String, scope: MuteScope, duration: MuteDuration)

    /** A read-out of these messages started. */
    fun onPresented(chatKey: String, messageIds: Set<String>)

    /** Marks [playedIds] played and records that [readIds] were heard. */
    fun onReadOut(chatKey: String, readIds: Set<String>, playedIds: Set<String>)

    /** Marks the chat read on the phone when the setting allows it and nothing is unplayed. */
    fun markReadOnPhone(chatKey: String)

    /** The driver declined the rest of these partly read messages: they count as played. */
    fun onDeclined(chatKey: String, messageIds: Set<String>)

    /** The driver said no to the offer. */
    fun onRefused(chatKey: String)

    /** The floor moved to [chatKey] (null: nobody has it); releases what waited for that. */
    fun onFloorChanged(chatKey: String?)

    /** The time of day of [atMs] as shown on a strip, or null. */
    fun formatTime(atMs: Long): String?
}

/** The state of one chat at one moment. */
internal data class ChatSnapshot(
    val ref: EntityRef,
    /** Display name: the sender, or the group title of a group. */
    val sender: String,
    val appLabel: String,
    val isGroup: Boolean,
    val title: String,
    val canReply: Boolean,
    val senderName: String?,
    val senderNumber: String?,
    val senderE164: String?,
    val isSilentGroup: Boolean,
    val messages: List<ChatMessage>,
    /** A mute in force covers this chat: it is read only when the driver asks (M-1). */
    val isMuted: Boolean = false,
) {
    val unplayedIds: List<String> get() = messages.filter { !it.isPlayed }.map { it.id }

    override fun toString(): String = "ChatSnapshot(${ref.value}, ${messages.size})"
}

/** One message; [id] is opaque and says nothing about the content. */
internal data class ChatMessage(
    val id: String,
    val from: String,
    val text: String,
    val atMs: Long,
    val isTruncated: Boolean,
    val media: PhoneMedia?,
    val isPlayed: Boolean,
) {
    override fun toString(): String = "ChatMessage($id, redacted)"
}
