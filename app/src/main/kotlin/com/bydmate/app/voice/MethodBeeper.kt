package com.bydmate.app.voice

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.diagnostics.AudioMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays the earcons of a confirmed [AssistantOutputMethod] as generated PCM with the attributes,
 * communication mode, audio focus and voice mode speech uses on it, which a [ToneGenerator] cannot
 * do.
 */
class MethodBeeper(
    private val method: () -> AssistantOutputMethod?,
    private val gain: () -> Float,
    private val communicationMode: CommunicationSpeechMode,
    private val autoVoiceDuck: AutoVoiceDuck,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val speechFocus: SpeechAudioFocus? = null,
) {
    /**
     * Starts the [ToneGenerator] tone [tone] of [ms] through the current method without blocking.
     * Null when there is no confirmed method or its track cannot be built.
     */
    fun play(tone: Int, ms: Int): EarconPlayback? {
        val current = method() ?: return null
        val track = openTrack(current, tone, ms) ?: return null
        // The message chime takes no audio focus: it would stop the radio for far longer than it sounds.
        val isFocusTone = tone != ToneGenerator.TONE_PROP_PROMPT
        // Undispatched: without the voice mode the tone starts before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { sound(current, track, ms, isFocusTone) }
        return EarconPlayback(stream = VoiceAudioPrefs.streamTypeForCandidate(current.candidate), started = true)
    }

    /** Plays the confirmation tone through [method] to its end; false when it could not be played. */
    suspend fun playThrough(method: AssistantOutputMethod): Boolean {
        val track = openTrack(method, ToneGenerator.TONE_PROP_ACK, CHECK_TONE_MS) ?: return false
        return sound(method, track, CHECK_TONE_MS, isFocusTone = true)
    }

    private fun openTrack(method: AssistantOutputMethod, tone: Int, ms: Int): AudioTrack? = runCatching {
        val samples = toneSamples(tone, ms)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setSampleRate(SAMPLE_RATE)
            .build()
        val track = AudioTrack(
            method.candidate.toAudioAttributes(),
            format,
            samples.size * Short.SIZE_BYTES,
            AudioTrack.MODE_STATIC,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        track.write(samples, 0, samples.size)
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        track.setVolume(gain().coerceIn(0f, 1f))
        track
    }.onFailure {
        AudioMonitor.event("beep", "not-built") {
            listOf("method" to method.prefValue, "error" to errorText(it))
        }
        Log.w(TAG, "beep track not built: ${method.prefValue}", it)
    }.getOrNull()

    // False when the track refused to start.
    private suspend fun sound(
        method: AssistantOutputMethod,
        track: AudioTrack,
        ms: Int,
        isFocusTone: Boolean,
    ): Boolean {
        var lease: AutoVoiceDuck.Lease? = null
        try {
            if (method.usesVoiceMode) lease = autoVoiceDuck.activateForTone()
            val endsAtMs = SystemClock.elapsedRealtime() + ms + TAIL_MS
            val isSounding = { SystemClock.elapsedRealtime() < endsAtMs }
            if (method.usesCommunicationMode) communicationMode.sync(isSounding)
            if (isFocusTone) speechFocus?.sync(method, isSounding)
            val started = runCatching { track.play() }.onFailure { Log.w(TAG, "beep not played", it) }
            delay((ms + TAIL_MS).toLong())
            AudioMonitor.event("beep", "method") {
                listOf(
                    "method" to method.prefValue, "ms" to ms, "started" to started.isSuccess,
                    "voice_mode" to autoVoiceDuck.isActive(), "frames" to track.bufferSizeInFrames,
                    "played" to track.playbackHeadPosition, "device" to deviceLabel(track.routedDevice),
                )
            }
            return started.isSuccess
        } finally {
            runCatching { track.release() }
            lease?.let(autoVoiceDuck::deactivate)
        }
    }

    private companion object {
        const val TAG = "MethodBeeper"
        const val SAMPLE_RATE = 22_050
        // Output latency before a static track is done sounding.
        const val TAIL_MS = 150
        const val CHECK_TONE_MS = 250
        const val AMPLITUDE = 0.5
        const val FADE_SAMPLES = 110

        // The ToneGenerator earcons as equal-length parts in Hz; 0 is silence.
        fun toneParts(tone: Int): List<Int> = when (tone) {
            ToneGenerator.TONE_PROP_ACK -> listOf(1200, 0, 1200)
            ToneGenerator.TONE_PROP_NACK -> listOf(400, 300)
            ToneGenerator.TONE_PROP_BEEP2 -> listOf(1000, 0, 1000)
            ToneGenerator.TONE_PROP_PROMPT -> listOf(880, 1175)
            else -> listOf(1000)
        }

        fun toneSamples(tone: Int, ms: Int): ShortArray {
            val parts = toneParts(tone)
            val partSize = SAMPLE_RATE * ms / 1000 / parts.size
            return ShortArray(partSize * parts.size) { index ->
                val frequency = parts[index / partSize]
                val offset = index % partSize
                // Fades keep the start and end of each part from clicking.
                val fade = minOf(offset, partSize - offset, FADE_SAMPLES).toDouble() / FADE_SAMPLES
                (sin(2 * PI * frequency * offset / SAMPLE_RATE) * fade * AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
            }
        }
    }
}
