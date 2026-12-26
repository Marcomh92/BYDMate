package com.bydmate.app.phonelink

/**
 * The outcome of fetching a message's media ([LinkMessagesSource.media]).
 *
 * The bytes are phone content: keep them in memory only, never store or log them (LP.12).
 */
sealed interface PhoneMediaResult {
    /** The complete media: an image of at most 1 MiB or a recording of at most 4 MiB. */
    class Content(
        val bytes: ByteArray,
        val mime: String,
        val kind: PhoneMediaKind,
        val durationMs: Long? = null,
    ) : PhoneMediaResult

    /** The phone app is too old to send media (`messages` capability version 1). */
    data object Unsupported : PhoneMediaResult

    /**
     * The messaging app hasn't stored the media yet. Ask again after [retryAfterMs] (null: the
     * phone named no delay), for at most 20 s in total (LP.9).
     */
    data class Pending(val retryAfterMs: Long?) : PhoneMediaResult

    /** The phone no longer knows the media, or can't tell which recording belongs to the message. */
    data object NotFound : PhoneMediaResult

    /** The driver hasn't given the phone app access to the messaging app's voice notes. */
    data object VoiceNotesPermissionMissing : PhoneMediaResult

    /** The media exceeds the size limit of the contract. */
    data object TooLarge : PhoneMediaResult

    /** The phone can't read the media, or sent parts that don't fit together. */
    data object Unreadable : PhoneMediaResult

    /** The media couldn't be fetched for a reason on the link or the phone; see [failure]. */
    data class LinkProblem(val failure: LinkFailure) : PhoneMediaResult
}
