@file:Suppress("TooManyFunctions") // one reporting helper per kind of event of the voice package

package com.bydmate.app.voice

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaController
import com.bydmate.app.diagnostics.AudioMonitor

/*
 * What the voice classes tell the audio monitor. Everything here reports only: it never changes what
 * the audio code does. Codes, counts, measurements and package names only, never words or names.
 */

/** The type and id of [device], or null. The product name is left out: it can name a phone. */
internal fun deviceLabel(device: AudioDeviceInfo?): String? = device?.let { "type${it.type}/id${it.id}" }

/**
 * Reports an event of [area] only when its fields differ from the last report, so a state that is
 * read over and over writes one line per change. Field values must compare by value, so no arrays.
 * Forgets while the monitor is off. Thread-safe.
 */
internal class ReportOnChange(private val area: String, private val what: String) {
    private var last: List<Pair<String, Any?>>? = null

    @Synchronized
    fun report(fields: () -> List<Pair<String, Any?>>) {
        if (!AudioMonitor.isOn) {
            last = null
            return
        }
        val current = runCatching(fields).getOrNull() ?: return
        if (current == last) return
        last = current
        AudioMonitor.event(area, what) { current }
    }

    /** Makes the next report count as a change. */
    @Synchronized
    fun forget() {
        last = null
    }
}

/** Every session as `package:playbackState`. */
private fun sessionStates(sessions: List<MediaController>): List<String> =
    sessions.map { "${it.packageName}:${runCatching { it.playbackState?.state }.getOrNull()}" }

/** Reports how a [MediaSessionPauser.pause] ended and returns [isPaused]. */
internal fun reportPause(isPaused: Boolean, why: String, pkg: String?, sessions: List<MediaController>): Boolean {
    AudioMonitor.event("media", "pause") {
        listOf("ok" to isPaused, "why" to why, "pkg" to pkg, "sessions" to sessionStates(sessions))
    }
    return isPaused
}

/** Reports one step of a [MediaSessionPauser.resume]; [step] is `attempt` or how it ended. */
internal fun reportResume(pkg: String?, step: String, attempt: Int, sessions: List<MediaController>) {
    AudioMonitor.event("media", "resume") {
        listOf("step" to step, "pkg" to pkg, "attempt" to attempt, "sessions" to sessionStates(sessions))
    }
}

/**
 * The class of [error] and, when the platform's audio code threw it, its message cut to 120
 * characters. Other messages are left out: they can quote what was being said.
 */
internal fun errorText(error: Throwable): String {
    val name = error.javaClass.simpleName
    val isPlatformAudio = error.stackTrace.take(PLATFORM_FRAMES).any { it.className.startsWith("android.media.") }
    val message = error.message?.takeIf { isPlatformAudio } ?: return name
    return "$name:${message.take(ERROR_MESSAGE_CHARS)}"
}

private const val PLATFORM_FRAMES = 6
private const val ERROR_MESSAGE_CHARS = 120

/** Reports speech that ended in an exception and asks for the system side of it. */
internal fun reportSpeechFailure(path: String, error: Throwable) {
    AudioMonitor.event("tts", "failed") { listOf("path" to path, "error" to errorText(error)) }
    AudioMonitor.requestSystemDump("speech-failed")
}

/** The volume, maximum and mute state of [stream]; unknown values when they cannot be read. */
internal fun streamFields(audio: AudioManager?, stream: Int?): List<Pair<String, Any?>> = listOf(
    "volume_stream" to stream,
    "volume" to stream?.let { runCatching { audio?.getStreamVolume(it) }.getOrNull() },
    "volume_max" to stream?.let { runCatching { audio?.getStreamMaxVolume(it) }.getOrNull() },
    "muted" to stream?.let { runCatching { audio?.isStreamMute(it) }.getOrNull() },
)

/**
 * Asks for the system-side dumps while speech plays, since speech nobody hears can look right from
 * the app: for the first utterance after a call, after the monitor was switched on, after a change
 * of audio mode, output method or routed device, and otherwise at most every ten minutes.
 */
internal object SpeechSnapshot {
    private const val INTERVAL_MS = 10 * 60_000L

    // Null: the next speech is asked for whatever the time.
    @Volatile private var requestedAtMs: Long? = null
    private var mode: Int? = null
    private var method: String? = null
    private var device: String? = null

    /** A call, or a moment with the monitor off: the next speech is asked for again. */
    fun expire() {
        requestedAtMs = null
    }

    /** At the first write of an utterance; [routedDevice] is null while the track has none yet. */
    @Synchronized
    fun onSpeech(nowMs: Long, audioMode: Int?, outputMethod: String, routedDevice: String?) {
        val isChanged = audioMode != mode || outputMethod != method
        mode = audioMode
        method = outputMethod
        onDevice(routedDevice)
        val last = requestedAtMs
        if (!isChanged && last != null && nowMs - last < INTERVAL_MS) return
        requestedAtMs = nowMs
        AudioMonitor.requestSystemDump("speech-playing")
    }

    /** The device a track was routed to; another one than before makes the next speech count. */
    @Synchronized
    fun onDevice(routedDevice: String?) {
        if (routedDevice == null || routedDevice == device) return
        device = routedDevice
        expire()
    }
}

/**
 * What the seat filter made of frame [index]: the energies a verdict is based on, and whether the
 * recognizer got noise instead ([isReplaced], null for a frame focused after it was heard). A later
 * line of the same frame replaces an earlier one.
 */
internal fun reportSeatFocus(index: Int, frame: FocusedFrame, isReplaced: Boolean?) {
    AudioMonitor.event("speaker", "focus") {
        listOf(
            "i" to index,
            "seat" to frame.seat,
            "own" to frame.own.toLong(),
            "other" to frame.other.toLong(),
            "noise" to isReplaced,
        )
    }
}

/**
 * Writes the raw microphone evidence of a session, one `speaker frame` line per 100 ms frame: the
 * frames of every phrase while it is heard, and before it the noise window it is judged against,
 * each frame once. Guarded by the owning [SpeakerClaim].
 */
internal class SeatFrameReport {
    private var nextFrame = 0

    fun report(tape: CabinTape, firstFrame: Int, lastFrame: Int) {
        if (!AudioMonitor.isOn) return
        val from = maxOf(nextFrame, firstFrame - tape.noiseWindowFrames, 0)
        if (from > lastFrame) return
        tape.frames(from, lastFrame, seat = null).forEachIndexed { offset, frame ->
            AudioMonitor.event("speaker", "frame") {
                val evidence = frame.evidence
                listOf(
                    "i" to from + offset,
                    "d" to evidence.driverSide.toLong(),
                    "p" to evidence.passengerSide.toLong(),
                    "x" to LongArray(evidence.cross.size) { evidence.cross[it].toLong() },
                )
            }
        }
        nextFrame = lastFrame + 1
    }
}

/** How [SpeakerClaim] judged one phrase, and everything it judged it from. */
internal data class PhraseDecision(
    val phrase: PhraseTiming,
    val reading: SeatReading?,
    val noise: SeatEvidence?,
    val balance: SeatBalance?,
    val ownerBefore: SpeakerSeat?,
    val openedBy: SpeakerSeat?,
    val seat: SpeakerSeat?,
    val isOpenToAll: Boolean,
    val isOther: Boolean,
)

internal fun reportPhraseDecision(decision: PhraseDecision, ownerAfter: SpeakerSeat?) {
    AudioMonitor.event("speaker", "phrase") {
        val reading = decision.reading
        val noise = decision.noise
        listOf(
            "first" to decision.phrase.firstFrame,
            "last" to decision.phrase.lastFrame,
            "ms" to (decision.phrase.lastFrame - decision.phrase.firstFrame + 1) * AudioCapture.READ_CHUNK_MS,
            "lag" to reading?.lag,
            "level_db" to reading?.levelDb,
            "corr" to reading?.correlation,
            "score" to reading?.score,
            "read_seat" to reading?.seat,
            "own_db" to decision.balance?.whole,
            "best_db" to decision.balance?.best,
            "noise_d" to noise?.driverSide?.toLong(),
            "noise_p" to noise?.passengerSide?.toLong(),
            "noise_x" to noise?.let { LongArray(it.cross.size) { k -> it.cross[k].toLong() } },
            "owner_before" to decision.ownerBefore,
            "opened_by" to decision.openedBy,
            "seat" to decision.seat,
            "open_to_all" to decision.isOpenToAll,
            "ignored" to decision.isOther,
            "owner" to ownerAfter,
        )
    }
}

/** The constants of [SeatLocator], by name. */
internal val SEAT_LOCATOR_CONSTANTS: List<Pair<String, Any?>> = listOf(
    "lag_mid" to SeatLocator.LAG_MIDPOINT,
    "lag_half_span" to SeatLocator.LAG_HALF_SPAN,
    "level_mid_db" to SeatLocator.LEVEL_MIDPOINT_DB,
    "level_half_span_db" to SeatLocator.LEVEL_HALF_SPAN_DB,
    "lag_weight" to SeatLocator.LAG_WEIGHT,
    "min_corr" to SeatLocator.MIN_CORRELATION,
    "min_speech_to_noise" to SeatLocator.MIN_SPEECH_TO_NOISE,
)
