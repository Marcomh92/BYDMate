package com.bydmate.app.media

import android.content.Context
import android.media.AudioManager
import com.bydmate.app.voice.AudioCapture
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** One audio stream of the car: its [level] within [min]..[max]. A muted stream reads level 0. */
data class ChannelVolume(
    val stream: Int,
    val level: Int,
    val min: Int,
    val max: Int,
    val isMuted: Boolean,
)

/** The car's stream volumes. Both calls block on the audio service and never throw. */
interface ChannelVolumes {

    /** Returns [stream] as it is now, or null when the car has no such stream or refuses to tell. */
    fun read(stream: Int): ChannelVolume?

    /**
     * Asks the car to set [stream] to [level], without the system volume panel. The car may refuse
     * or change the value without saying so; [read] it back to know.
     */
    fun write(stream: Int, level: Int)
}

/**
 * [ChannelVolumes] over [AudioManager]. The media stream is written through [audioCapture], so a
 * live duck or paused-media hold restores the level chosen here.
 */
class AndroidChannelVolumes @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioCapture: AudioCapture? = null,
) : ChannelVolumes {

    private val audio by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    override fun read(stream: Int): ChannelVolume? = runCatching {
        val max = audio.getStreamMaxVolume(stream)
        if (max <= 0) return@runCatching null
        // The platform only tells the minimum of its public streams and throws for the car's own.
        val min = runCatching { audio.getStreamMinVolume(stream) }.getOrDefault(0)
        ChannelVolume(
            stream = stream,
            level = audio.getStreamVolume(stream),
            min = min.coerceIn(0, max),
            max = max,
            isMuted = runCatching { audio.isStreamMute(stream) }.getOrDefault(false),
        )
    }.getOrNull()

    override fun write(stream: Int, level: Int) {
        // Ring and notification throw SecurityException under Do Not Disturb.
        runCatching {
            val capture = audioCapture.takeIf { stream == AudioManager.STREAM_MUSIC }
            if (capture != null) capture.applyExplicitVolume(level) else audio.setStreamVolume(stream, level, 0)
        }
    }
}
