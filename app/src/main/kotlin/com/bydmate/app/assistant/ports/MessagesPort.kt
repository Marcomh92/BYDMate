package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.voice.VoiceLanguage

/** The facts `send_message` needs to reply in an existing thread (Section 4.6.6). */
data class ReplyTarget(
    val ref: EntityRef,
    val threadId: String,
    val sender: String,
    val app: String,
    val appLabel: String,
    val group: Boolean,
    val groupTitle: String?,
    val canReply: Boolean,
)

/** One message of a thread in model-facing form (`messages{text}`); [text] is already code-masked. */
data class ThreadMessageLine(val from: String, val atMs: Long, val text: String)

/**
 * The inbox reads and actions the messages capability uses (Section 4.6). Implemented by
 * `MessagesService`, which owns the in-memory inbox and its read-out state.
 */
interface MessagesPort {
    /** Lists the inbox threads newest first; every thread is put into [entities] for ref resolution. */
    fun list(entities: EntityStore, turnId: Long): List<Entity.Thread>

    /** Returns the current snapshot of [ref], puts it into [entities], or null when it isn't in the inbox. */
    fun resolve(ref: EntityRef, entities: EntityStore, turnId: Long): Entity.Thread?

    /** Model-facing masked message texts of thread [ref] (`messages{text}`), or null when absent. */
    fun textMessages(ref: EntityRef, language: VoiceLanguage, maskCodes: Boolean): List<ThreadMessageLine>?

    /** The facts needed to build a reply proposal for thread [ref], or null when it isn't in the inbox. */
    fun replyTarget(ref: EntityRef): ReplyTarget?

    /** Speaks thread [ref] aloud and marks it played; false when nothing was spoken. */
    fun readAloud(ref: EntityRef): Boolean

    /** Dismisses thread [ref] from the screen and unread list; false when [ref] isn't in the inbox. */
    fun dismiss(ref: EntityRef): Boolean

    /** Marks thread [ref] replied after a successful `messages.reply`; false when absent. */
    fun markReplied(ref: EntityRef): Boolean
}
