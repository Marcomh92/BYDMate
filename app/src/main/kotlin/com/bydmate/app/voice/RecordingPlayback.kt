package com.bydmate.app.voice

/** How [TtsEngine.playRecording] ended. */
enum class RecordingPlayback {
    /** The whole recording was handed to the speaker and played out. */
    PLAYED,

    /** The data could not be decoded, or the output route took no or only part of the audio. */
    FAILED,

    /** A stop or newer speech took the speaker first. */
    SUPERSEDED,
}
