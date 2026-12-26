package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.entities.EntityRef

/**
 * The card shown while a message is read aloud (AV-18 reversed by O-4). The app composes it
 * through the Stage; the model never does, and of its content `<context screen>` reports only
 * the sender and [MessageCardContent.ref].
 *
 * [id] is allocated by the Stage as `message-card-<n>`, apart from the model's `k<n>` cards.
 */
data class MessageCard(override val id: String, val content: MessageCardContent) : CardSpec {
    override val kind: VisibleCardKind get() = VisibleCardKind.MESSAGE

    override fun toString(): String = "MessageCard(id=$id)"
}

/**
 * What a [MessageCard] shows. It lives in memory only and [toString] does not reveal it.
 *
 * @property sender Shown as the card title.
 * @property app Label of the messaging app.
 * @property sentAtMs Epoch time of the message; 0 or less shows no time.
 * @property lines The full message texts of the read-out, also the part not read yet.
 * @property group Group name, or null for a one-to-one chat.
 * @property ref The chat's `t<n>` thread ref.
 * @property image The picture of the message, or null when it has none or it could not be loaded.
 */
data class MessageCardContent(
    val sender: String,
    val app: String,
    val sentAtMs: Long,
    val lines: List<MessageCardLine>,
    val group: String? = null,
    val ref: EntityRef? = null,
    val image: MessageImage? = null,
) {
    override fun toString(): String = "MessageCardContent(ref=${ref?.value}, lines=${lines.size})"
}

/** One message text on a [MessageCard]; [sender] names its author where a group mixes several. */
data class MessageCardLine(val text: String, val sender: String? = null) {
    override fun toString(): String = "MessageCardLine(redacted)"
}

/** The image slot of a [MessageCard]. */
sealed interface MessageImage {
    /** Still being fetched: the card shows a placeholder. */
    data object Loading : MessageImage

    /** The fetched JPEG, PNG or WebP bytes; held in memory and never given an `i<n>` ref. */
    class Picture(val bytes: ByteArray, val mimeType: String) : MessageImage {
        override fun toString(): String = "Picture(redacted)"
    }
}
