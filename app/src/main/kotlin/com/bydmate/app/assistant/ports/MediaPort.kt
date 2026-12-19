package com.bydmate.app.assistant.ports

/** One media request; [action] is a `media.action` catalog value (`play`, `play_music`, ...). */
data class MediaRequest(
    val action: String,
    val query: String? = null,
    val level: String? = null,
)

/** Outcome of a media request. */
sealed interface MediaOutcome {
    /** [detail] is a short model-facing fact such as the current track. */
    data class Done(val detail: String? = null) : MediaOutcome

    data class Failure(val reason: PortFailure) : MediaOutcome
}

/** Media transport and playback control (Section 4.7; INV-313/314 unchanged). */
interface MediaPort {
    suspend fun perform(request: MediaRequest): MediaOutcome
}
