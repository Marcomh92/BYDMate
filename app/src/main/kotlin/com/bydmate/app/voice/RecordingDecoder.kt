package com.bydmate.app.voice

import java.io.Closeable
import java.util.concurrent.BlockingQueue

/** Mono float PCM of one recording, decoded while it is taken from [chunks]. */
interface RecordingStream : Closeable {
    /** Sample rate of every chunk, in Hz. */
    val sampleRate: Int

    /** Bounded queue the decoder fills; an empty array marks the end. */
    val chunks: BlockingQueue<FloatArray>

    /** True when decoding broke off; final once the end marker was taken from [chunks]. */
    val isFailed: Boolean

    /** Stops decoding and releases the codec; safe to call at any time. */
    override fun close()
}

/** Turns a [VoiceRecording] into PCM without touching the disk. */
fun interface RecordingDecoder {
    /**
     * Starts decoding [recording] and blocks until its first audio is available. Returns null
     * when the data yields no audio. Never call it on the main thread.
     */
    fun open(recording: VoiceRecording): RecordingStream?

    /**
     * [open] that also gives up, returning null, soon after [isWanted] turns false during the
     * wait. A decoder without such a wait ignores [isWanted].
     */
    fun open(recording: VoiceRecording, isWanted: () -> Boolean): RecordingStream? = open(recording)
}
