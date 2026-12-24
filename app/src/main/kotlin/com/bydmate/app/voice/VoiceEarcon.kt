package com.bydmate.app.voice

import android.media.AudioManager
import android.media.ToneGenerator
import kotlin.math.roundToInt

/**
 * Short non-spoken confirmation/failure beeps. TTS responses are Spec 2.
 *
 * @param volumePercent base ToneGenerator volume (0..100), scaled by [gain] so earcons follow the
 * assistant's configured loudness.
 * @param gain assistant output gain (0f..1f), read per beep so a settings change applies at once.
 * @param stream stream type for the tones, aligned with the assistant's output route.
 */
class VoiceEarcon(
    private val volumePercent: () -> Int = { DEFAULT_EARCON_VOLUME_PERCENT },
    private val gain: () -> Float = { 1f },
    private val stream: () -> Int = { SherpaTtsEngine.BYD_STREAM_BTTS },
) {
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
    fun chime() = beep(ToneGenerator.TONE_PROP_PROMPT, CHIME_MS)
    private fun beep(tone: Int, ms: Int) {
        runCatching {
            val tg = toneGenerator()
            tg.startTone(tone, ms)
            Thread { Thread.sleep((ms + 50).toLong()); tg.release() }.start()
        }
    }

    // BYD "Voice" stream (17), same route as agent TTS: beeps stay audible while a session
    // ducks STREAM_MUSIC to near-zero -- on the music stream every earcon was swallowed by
    // the session's own duck (field report APK 340). Fall back to the music stream if the
    // firmware rejects the custom stream type.
    private fun toneGenerator(): ToneGenerator {
        val rawGain = gain()
        val safeGain = if (rawGain.isFinite()) rawGain.coerceIn(0f, 1f) else 1f
        val volume = (volumePercent() * safeGain).roundToInt().coerceIn(0, 100)
        return runCatching { ToneGenerator(stream(), volume) }
            .getOrElse { ToneGenerator(AudioManager.STREAM_MUSIC, volume) }
    }
}

private const val DEFAULT_EARCON_VOLUME_PERCENT = 70
private const val CHIME_MS = 220
