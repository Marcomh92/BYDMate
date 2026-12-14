package com.bydmate.app.voice

/**
 * Progress of one streamed utterance, reported by the engine for a single
 * [TtsEngine.playPcmStream] call. The router uses it to know exactly how much audio was heard
 * when a stream dropped and where to resume synthesis.
 *
 * Frame coordinate: every count is relative to the start of THIS `playPcmStream` call (an
 * utterance-scoped stream). [onFramesWritten] is cumulative over the chunks written in this call;
 * [onPlaybackSettled] is the number of frames of this call actually rendered, clamped to
 * `0..written` — the value a resume decision must use. A controller resuming a clause in an
 * utterance-level ledger adds the frames already settled before this call.
 */
interface StreamProgress {
    /** Cumulative frames written to the track for this stream call so far. */
    fun onFramesWritten(frames: Long)

    /** Frames of this stream call actually rendered when it settled; called exactly once. */
    fun onPlaybackSettled(frames: Long)
}
