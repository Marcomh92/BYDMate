package com.bydmate.app.assistant.stage

/**
 * A turn's model reply that reached the driver (Sections 4.8 and 4.10): its audio started, or the
 * turn was displayed only (TTS off or a typed turn). The Stage reports it through
 * `Stage(onReplyPresented = ...)` so the voice bridge can record the turn's spoken presentations
 * in `PresentationLog` (AV-04).
 *
 * [turnToken] is the token [Stage.onTurnStarted] returned for the turn, [turnId] is the live
 * conversation turn id the output carried (null for a detached turn), and [text] is the reply
 * text the driver actually got: the spoken text (after Brief or moving trimming) when the audio
 * started, the displayed text for a displayed-only turn.
 */
data class ReplyPresentation(
    val turnToken: Long,
    val turnId: Long?,
    val text: String,
)
