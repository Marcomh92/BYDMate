package com.bydmate.app.voice

/**
 * An audio message held in memory: its encoded [bytes] and their [mimeType]. The content is
 * private: it is never written to disk, logged or sent to a speech or AI provider, and
 * [toString] does not reveal it.
 */
class VoiceRecording(val bytes: ByteArray, val mimeType: String) {
    override fun toString(): String = "VoiceRecording(redacted)"
}
