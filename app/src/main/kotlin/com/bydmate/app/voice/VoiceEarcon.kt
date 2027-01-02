package com.bydmate.app.voice

import android.media.AudioManager
import android.media.ToneGenerator
import com.bydmate.app.diagnostics.AudioMonitor
import kotlin.math.roundToInt

/**
 * Short non-spoken confirmation/failure beeps. TTS responses are Spec 2.
 *
 * @param volumePercent base ToneGenerator volume (0..100), scaled by [gain] so earcons follow the
 * assistant's configured loudness.
 * @param gain assistant output gain (0f..1f), read per beep so a settings change applies at once.
 * @param stream stream type for the tones, aligned with the assistant's output route.
 * @param streamAvailable reports whether the stream from [stream] exists on this device. It is
 * checked before a [ToneGenerator] is constructed on that stream and counts as unavailable when
 * the check throws. The default `{ true }` covers tests and callers without an [AudioManager];
 * the production provider passes an [AudioManager]-backed check ([audioStreamAvailable]). When
 * the stream is absent, [AudioManager.STREAM_MUSIC] is used instead (LIVE-1): creating a
 * `ToneGenerator` on the BYD "Voice" stream 17 where that stream does not exist crashes natively
 * with SIGFPE on Android 14, which `runCatching` cannot catch.
 * @param methodTone plays the tone through the confirmed output method ([MethodBeeper.play]); null
 * means there is none and the [ToneGenerator] path above applies.
 * @param takesFocus true while the confirmed output method takes audio focus for its beeps.
 */
class VoiceEarcon(
    private val volumePercent: () -> Int = { DEFAULT_EARCON_VOLUME_PERCENT },
    private val gain: () -> Float = { 1f },
    private val stream: () -> Int = { SherpaTtsEngine.BYD_STREAM_BTTS },
    private val streamAvailable: (Int) -> Boolean = { true },
    private val methodTone: (tone: Int, ms: Int) -> EarconPlayback? = { _, _ -> null },
    private val takesFocus: () -> Boolean = { false },
) {
    /**
     * True when a beep makes other players stop by itself: play it only after the media handling,
     * or a player stops before it can be paused and then starts again on its own.
     */
    val stopsPlayers: Boolean
        get() = runCatching(takesFocus).getOrDefault(false)

    fun ok() = beep(ToneGenerator.TONE_PROP_ACK, 150)
    fun start() = ok()
    fun fail() = beep(ToneGenerator.TONE_PROP_NACK, 250)
    /** Soft double-beep cue when an utterance is dropped while another turn is still running. */
    fun busy() = beep(ToneGenerator.TONE_PROP_BEEP2, 80)
    /** Session-stop cue: distinct from ok() so switching the agent on and off are
     *  tellable apart by ear. */
    fun off() = beep(ToneGenerator.TONE_PROP_BEEP, 150)
    /**
     * Short notification chime of the message and missed-call strip (Sections 4.6.3, 4.12;
     * ADR-013): a prompt tone on the assistant's output stream and gain, not an audio asset and
     * not the system notification sound. Callers hold it while the assistant speaks or a call is
     * active (`assistant/stage/StripGate.isChimeHeld`).
     */
    fun chime() {
        play(ToneGenerator.TONE_PROP_PROMPT, CHIME_MS)
    }

    /**
     * Plays the chime and reports the stream actually used and whether the tone started (check
     * 19). A tone that fell back to [AudioManager.STREAM_MUSIC] or whose start was rejected
     * reports that instead of hiding behind a Unit [chime] call.
     */
    fun chimePlayback(): EarconPlayback = play(ToneGenerator.TONE_PROP_PROMPT, CHIME_MS)

    private fun beep(tone: Int, ms: Int) {
        play(tone, ms)
    }

    private fun play(tone: Int, ms: Int): EarconPlayback = runCatching {
        methodTone(tone, ms)?.let { return it }
        val (generator, chosen) = toneGenerator()
        val started = generator.startTone(tone, ms)
        Thread { Thread.sleep((ms + 50).toLong()); generator.release() }.start()
        AudioMonitor.event("beep", "tone") {
            listOf("tone" to tone, "ms" to ms, "stream" to chosen, "started" to started)
        }
        EarconPlayback(stream = chosen, started = started)
    }.onFailure {
        AudioMonitor.event("beep", "failed") { listOf("tone" to tone, "error" to errorText(it)) }
    }.getOrDefault(EarconPlayback(stream = null, started = false))

    // BYD "Voice" stream (17), same route as agent TTS: beeps stay audible while a session
    // ducks STREAM_MUSIC to near-zero -- on the music stream every earcon was swallowed by
    // the session's own duck (field report APK 340). Fall back to the music stream when the
    // stream is absent (checked before construction) or the firmware rejects the stream type.
    private fun toneGenerator(): Pair<ToneGenerator, Int> {
        val rawGain = gain()
        val safeGain = if (rawGain.isFinite()) rawGain.coerceIn(0f, 1f) else 1f
        val volume = (volumePercent() * safeGain).roundToInt().coerceIn(0, 100)
        val requested = runCatching { stream() }.getOrDefault(AudioManager.STREAM_MUSIC)
        val chosen = earconStream(requested, streamAvailable)
        return runCatching { ToneGenerator(chosen, volume) to chosen }
            .getOrElse { ToneGenerator(AudioManager.STREAM_MUSIC, volume) to AudioManager.STREAM_MUSIC }
    }
}

/**
 * Result of one [VoiceEarcon] play: [stream] is the stream type the platform accepted (the music
 * stream after a fallback, or null when no [ToneGenerator] was created) and [started] is true
 * only when the platform accepted the start of the tone.
 */
data class EarconPlayback(val stream: Int?, val started: Boolean)

/**
 * Returns [requested] when that stream exists on this device, otherwise
 * [AudioManager.STREAM_MUSIC]. A throwing [available] check counts as unavailable.
 */
internal fun earconStream(requested: Int, available: (Int) -> Boolean): Int {
    if (requested == AudioManager.STREAM_MUSIC) return requested
    val usable = runCatching { available(requested) }.getOrDefault(false)
    return if (usable) requested else AudioManager.STREAM_MUSIC
}

/**
 * Whether [stream] exists for a [ToneGenerator] on this device: the music stream always does, any
 * other stream only when [audioManager] reports a positive max volume for it. A null manager or a
 * throwing query counts as unavailable (LIVE-1).
 */
internal fun audioStreamAvailable(audioManager: AudioManager?, stream: Int): Boolean {
    if (stream == AudioManager.STREAM_MUSIC) return true
    val manager = audioManager ?: return false
    return runCatching { manager.getStreamMaxVolume(stream) > 0 }.getOrDefault(false)
}

private const val DEFAULT_EARCON_VOLUME_PERCENT = 70
private const val CHIME_MS = 220
