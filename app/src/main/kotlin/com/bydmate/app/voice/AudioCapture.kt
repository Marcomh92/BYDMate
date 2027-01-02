package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.diagnostics.AudioMonitor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Microphone capture and the one owner of STREAM_MUSIC writes: the duck stack, the paused-media
 * hold, their crash markers and the transient media focus.
 *
 * While a phone call rings or runs, and shortly after ([carCall]), the stream belongs to the car: no
 * duck, hold or level write starts and no level is read as a baseline. A duck or hold that was open
 * when the call started gives back the level from before it, once. Only [applyExplicitVolume], the
 * user's own command, writes as usual. When such a stack ends during the call the write may not
 * stick, so the level stays owed under its own crash marker until the call is over
 * ([CallAftermath]).
 *
 * The channel volumes dialog of Settings writes the media stream through [applyExplicitVolume] too.
 * Its writes to streams the car couples to media go directly to [AudioManager] and reach this stack
 * like a knob turn.
 */
@Suppress("TooManyFunctions") // one capture/duck stack under one lock: capture, duck, restore, level and focus
class AudioCapture(
    private val audioManager: AudioManager,
    private val prefs: SharedPreferences,
    // Owns the media duck while a firmware voice duck lease is live (#353).
    private val autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
    // Asked at every session start: whether to record both cabin microphones to place the speaker.
    private val useCabinMicrophones: () -> Boolean = { false },
    // Shared with the media coordinator, so both see the same call.
    val carCall: CarCallTracker = CarCallTracker(),
    // Asked at every session start: whether assistant sound holds its own focus ([SpeechAudioFocus]).
    private val isSpeechFocusUsed: () -> Boolean = { false },
) {

    companion object {
        private const val SAMPLE_RATE = 16000
        // 100 ms of mono PCM16 @ 16 kHz. Reading in small fixed chunks (not minBuf/2 ~ 500 ms) gives
        // the recognizer ~10 partials/sec, which is what makes early-fire feel instant.
        private const val READ_CHUNK = 1600
        internal const val READ_CHUNK_MS = READ_CHUNK * 1000L / SAMPLE_RATE
        // Frames spoken while a cloud recognition request runs wait here (trySend drops the
        // newest once it is full): 15 s outlasts the 10 s request cap plus the VAD's closing
        // silence. The default of 64 frames held only 6.4 s.
        internal const val CAPTURE_BUFFER_FRAMES = 150
        // VOICE_RECOGNITION, VOICE_COMMUNICATION, MIC, UNPROCESSED, DEFAULT
        private val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,    // 6
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,  // 7
            MediaRecorder.AudioSource.MIC,                  // 1
            MediaRecorder.AudioSource.UNPROCESSED,          // 9
            MediaRecorder.AudioSource.DEFAULT,              // 0
        )
        private const val MAX_CABIN_MICROPHONE_FAILURES = 3
        internal const val DUCK_VOLUME_INDEX = 1
        private const val TAG = "AudioCapture"
        // Pre-duck media volume survives process death here; restoreStuckDuck() reads it
        // at service start (stuck-quiet media after a crash / APK update mid session).
        internal const val KEY_PRE_DUCK_VOLUME = "pre_duck_volume"
        // Set while a paused-media hold is open: restoreStuckDuck() then restores at any level.
        internal const val KEY_PAUSED_MEDIA_HOLD = "paused_media_hold"
        // The level that hold last wrote and when, on both clocks, to tell an old marker apart.
        internal const val KEY_PAUSED_MEDIA_LEVEL = "paused_media_level"
        internal const val KEY_PAUSED_MEDIA_WALL_MS = "paused_media_wall_ms"
        internal const val KEY_PAUSED_MEDIA_ELAPSED_MS = "paused_media_elapsed_ms"
        // A level still owed after a call, and the level the stack had left on the stream.
        internal const val KEY_CALL_RESTORE_LEVEL = "call_restore_level"
        internal const val KEY_CALL_RESTORE_LEFTOVER = "call_restore_leftover"
        private const val PAUSED_HOLD_FRESH_MS = 10 * 60_000L
        // Both clocks age alike within one boot; a bigger gap means a reboot or a set clock.
        private const val CLOCK_SKEW_MS = 30_000L
        private const val CAR_CALL_POLL_MS = 500L
        // A call number no call ever has.
        private const val NO_CALL = -1
    }

    // Depth of nested active ducks (session-level duck, per-listen-window ducks, speak
    // ducks - strictly LIFO in practice). Non-zero = a live duck in THIS process owns the
    // volume and a restore is still coming. A single boolean cannot model this: the inner
    // window restore would drop ownership while the outer session duck still awaits its
    // restore, so an explicit set landing between them would never register and the
    // teardown would revert it. Resets to 0 on process death - which is exactly the only
    // case where the persisted marker should be acted on by restoreStuckDuck().
    // Guarded by duckLock.
    private var duckDepth = 0

    // The volume the active duck stack will ultimately restore. Seeded by every acting
    // duckMusic(), replaced by applyExplicitVolume() when the user explicitly sets a
    // volume mid-session, read by every restore but cleared only by the OUTERMOST one
    // (depth back to 0) - inner window restores must not rob the session teardown of the
    // user's latest level. Guarded by duckLock.
    private var pendingRestore: Int? = null

    // The STREAM_MUSIC level this stack last wrote, compared against the live stream volume to
    // recognize a driver's hand-set level during a hold. Guarded by duckLock.
    private var lastAppliedLevel: Int? = null

    // The call number when lastAppliedLevel was noted outside a call. Another number since means a
    // call came in between and the live level may be the car's. Guarded by duckLock.
    private var baselineCall = 0

    // The call during which the level from before was already given back. Guarded by duckLock.
    private var givenBackCall = NO_CALL

    // What the last phone call left to make good. Guarded by duckLock.
    private val aftermath = CallAftermath()

    // restoreStuckDuck() ran during a call and waits for its end.
    @Volatile private var isStuckRestoreDeferred = false

    // True while a paused-media hold owns the volume (see claimPausedMedia): ducks write nothing.
    // Guarded by duckLock.
    private var pausedMediaClaimed = false

    // True while the media policy pauses instead of ducking, also while a call keeps it from
    // claiming the hold (see setDuckingBlocked). Guarded by duckLock.
    private var isDuckingBlocked = false

    // True once the open hold wrote a level of its own. Guarded by duckLock.
    private var hasPausedLevel = false

    // Whether a knob turn during that hold is meant for the assistant. Guarded by duckLock.
    private var pausedKnobIsForAssistant = false

    // The driver or a volume command chose the live level during that hold: the hold stops writing
    // it until release. Guarded by duckLock.
    private var pausedLevelOverridden = false

    // The level a paused-media release failed to write back; the next claim takes it as the
    // original. Guarded by duckLock.
    private var owedRestore: Int? = null

    // Dedicated listener identity for the transient focus hold that substitutes for a volume hold
    // on the stream speech plays on, so abandoning it never drops captureSession's own focus
    // request (which is made with a null listener). Guarded by duckLock.
    private val transientFocusListener = AudioManager.OnAudioFocusChangeListener { }
    private var transientFocusHeld = false
    // Last denied focus result already logged; keeps a denial streak to one log line.
    private var lastDeniedFocusResult: Int? = null

    // Attempts in a row that did not get the cabin microphone pair. Each one delays the start of a
    // session, so a car without the pair stops being asked; a microphone that was only busy is not
    // written off after one try.
    private val cabinMicrophoneFailures = AtomicInteger(0)

    // Serializes duckMusic / restoreMusic / applyExplicitVolume / pendingRestoreVolume.
    // Without it, a session teardown racing an explicit volume command can interleave
    // between the command's setStreamVolume and its restore-target registration and
    // silently revert the user's choice.
    private val duckLock = Any()

    // No caller-side endpointing: end-of-speech is decided by the recognizer's VAD (GigaAmAsrEngine), not
    // an energy/silence heuristic here. The old RMS gate closed the window ~800 ms in if the user
    // hadn't started talking loudly yet, cutting them off mid-phrase. [maxMs] is only a safety
    // backstop so the mic can't stay open forever (e.g. continuous noise with no VAD endpoint).
    // [mark] runs on the capture thread right after each read, with the samples just read, so it
    // describes the moment the audio was captured -- frames can wait in the channel while the
    // consumer blocks (a decode).
    fun <T> captureSession(maxMs: Long = 8000, mark: (ShortArray) -> T): Flow<MicFrame<T>> = callbackFlow {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE) // ~0.5s

        // Duck background media FIRST so it drops the instant the user triggers voice. DiLink's
        // media player ignores audio-focus ducking, so the MAY_DUCK request below is not enough —
        // we lower STREAM_MUSIC directly and restore it on every exit path. duckedFrom holds the
        // pre-duck volume to restore, or null if nothing was ducked (no music / already low).
        // Ducking must precede openRecord(): that iterates up to 5 mic sources and would otherwise
        // delay the volume drop by a perceptible beat. While a firmware duck lease is live, the
        // duck goes through AutoVoiceDuck: STREAM_MUSIC stays put once the firmware ducks (on
        // external-amp cars its volume is the amp's), and a late apply restores it (#353).
        val nested = autoVoiceDuck.nest(::duckMusic, ::restoreMusic)
        val duckedFrom = if (nested == null) duckMusic() else null
        if (nested != null) Log.i(TAG, "captureSession: media duck left to the firmware voice duck lease")
        val restoreDuck = { if (nested != null) autoVoiceDuck.deactivate(nested) else restoreMusic(duckedFrom) }

        // If the mic cannot open, restore the volume we just ducked before bailing — otherwise
        // media would stay stuck at the duck level with no listen window to justify it.
        val input = openCabinInput() ?: openRecord(minBuf)?.let { MonoMicInput(it, READ_CHUNK) } ?: run {
            restoreDuck()
            close(IllegalStateException("mic unavailable"))
            return@callbackFlow
        }

        // A media focus on top of the speech focus would put speech and beeps back on the media
        // volume, so none is taken then.
        val takesFocus = !runCatching(isSpeechFocusUsed).getOrDefault(false)

        // Fix C — release the already-initialized recording and abandon focus if
        // requestAudioFocus or startRecording throw (otherwise both resources leak
        // because awaitClose has not been registered yet at this point).
        try {
            requestCaptureFocus(takesFocus)
            input.start()
        } catch (t: Throwable) {
            AudioMonitor.event("mic", "start-failed") { listOf("error" to errorText(t)) }
            runCatching { input.release() }
            abandonCaptureFocus(takesFocus)
            restoreDuck()
            close(t)
            return@callbackFlow
        }

        val worker = thread(name = "voice-capture") {
            // A busy head unit must not starve the mic reads, or audio is lost.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val start = System.nanoTime()
            try {
                while (!isClosedForSend) {
                    input.read()?.let { trySend(MicFrame(it.pcm, mark(it.pcm), it.cabin)) }
                    if ((System.nanoTime() - start) / 1_000_000 >= maxMs) break
                }
            } finally {
                close()
            }
        }

        awaitClose {
            runCatching { input.stop() }
            runCatching { input.release() }
            // Each cleanup step is independent: a throw in one must not skip the
            // volume restore below (otherwise media stays ducked at 15%).
            abandonCaptureFocus(takesFocus)
            AudioMonitor.event("mic", "close") { listOf("pair" to (input is CabinMicInput)) }
            restoreDuck()
            worker.interrupt()
        }
    }.buffer(CAPTURE_BUFFER_FRAMES)

    private fun requestCaptureFocus(isWanted: Boolean) {
        if (!isWanted) return
        val focus = audioManager.requestAudioFocus(
            null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
        )
        AudioMonitor.event("media", "focus-request") { listOf("kind" to "capture", "result" to focus) }
    }

    // Only what was taken: the null listener is shared, so an extra call would drop another's focus.
    private fun abandonCaptureFocus(isTaken: Boolean) {
        if (isTaken) runCatching { audioManager.abandonAudioFocus(null) }
    }

    /** Lower background media so it doesn't drown out the speaker / force the user to
     *  shout into the mic. Only acts when music is actually playing and louder than the
     *  duck target. Returns the pre-duck volume to restore later, or null if nothing
     *  was changed (so restoreMusic is a no-op and never bumps volume up unexpectedly).
     *  Also does nothing while ducking is blocked or a paused-media hold or phone call owns the
     *  volume. */
    // internal for direct unit tests
    internal fun duckMusic(): Int? = synchronized(duckLock) {
        catchUpLocked()
        if (isDuckRefusedLocked() || !audioManager.isMusicActive) return null
        // Under a live stack, a level set by hand since the last write counts before this duck.
        adoptManualVolumeLocked()
        val saved = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        // Near-zero, not 15%: DiLink's MUSIC scale is 0..39, so 15% (~index 5) is still clearly
        // audible over the mic and over the agent's own replies (field defect APK 336). Index 1
        // keeps playback alive (position keeps advancing) while being effectively silent.
        val target = DUCK_VOLUME_INDEX
        if (saved <= target) return null
        val applied = writeStream("duck", target).isSuccess
        if (!applied) return null
        registerDuckLocked(saved, target)
        Log.i(TAG, "duckMusic: $saved -> $target")
        return saved
    }

    private fun isDuckRefusedLocked(): Boolean = pausedMediaClaimed || isDuckingBlocked || isCarsStream()

    /**
     * Makes new ducks of every owner no-ops while [isBlocked]. It covers the time in which the media
     * policy wants the paused-media hold but a phone call keeps it from claiming it, up to its next
     * claim. Ducks already live are not touched.
     */
    internal fun setDuckingBlocked(isBlocked: Boolean): Unit = synchronized(duckLock) {
        isDuckingBlocked = isBlocked
    }

    // Books a duck that lowered the stream from [saved] to [target]. A live stack keeps its restore
    // level: what the driver set is already adopted, anything else may be the car's doing.
    private fun registerDuckLocked(saved: Int, target: Int) {
        if (duckDepth == 0) pendingRestore = aftermath.takeBaseline(saved, carCall.nowMs())
        duckDepth++
        noteLevelLocked(target)
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, pendingRestore ?: saved).apply()
        AudioMonitor.event("media", "duck-begin") {
            listOf("saved" to saved, "target" to target, "restore" to pendingRestore, "depth" to duckDepth)
        }
    }

    /**
     * Restores the media volume captured by duckMusic() or the adopted mid-session level. No-op
     * if nothing was ducked.
     *
     * A live level on STREAM_MUSIC that differs from the level this stack last wrote is a driver
     * hand-set level: it is adopted as the restore target first (see [adoptManualVolumeLocked]),
     * so a restore from any owner (coordinator, capture session, firmware lease) returns the
     * driver's level instead of the stale pre-duck value.
     *
     * Under a paused-media hold only the duck depth is given back; the hold restores the level.
     * During a phone call the level is written only by the first restore of that call.
     */
    // internal for direct unit tests
    internal fun restoreMusic(saved: Int?): Unit = synchronized(duckLock) {
        saved ?: return
        adoptManualVolumeLocked()
        duckDepth = (duckDepth - 1).coerceAtLeast(0)
        AudioMonitor.event("media", "duck-end") {
            listOf("saved" to saved, "restore" to pendingRestore, "depth" to duckDepth, "hold" to pausedMediaClaimed)
        }
        if (pausedMediaClaimed) return
        val target = pendingRestore ?: saved
        val restored = if (isCarsStream()) giveBackOnceLocked(target) else setMediaVolumeLocked(target, "restore")
        if (duckDepth == 0) {
            pendingRestore = null
            // Volume first, marker second: if the process dies in between, the marker is
            // still there for restoreStuckDuck(). And if the physical restore failed, the
            // kept marker is the only remaining chance to unstick the volume at next start.
            if (restored) {
                endStackLocked(target)
                prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
            }
        }
        Log.i(TAG, "restoreMusic: -> $target (depth $duckDepth, restored=$restored)")
    }

    /** The volume the live duck will restore, or null when no duck is active. Lets
     *  media_volume commands resolve "+N"/"-N" against the volume the USER perceives
     *  (the pre-duck one or the driver's live level), not the near-zero duck level. */
    fun pendingRestoreVolume(): Int? = synchronized(duckLock) {
        if (duckDepth <= 0 && !pausedMediaClaimed) return null
        adoptManualVolumeLocked()
        pendingRestore
    }

    /** True while a live duck in this process owns the media volume. */
    internal fun isDuckActive(): Boolean = synchronized(duckLock) { duckDepth > 0 }

    /**
     * Adjusts the volume of an already-ducked media stream to [target] without changing the
     * duck depth, restore target or persisted crash marker.
     *
     * Used for DUCK <-> MUTE switches inside one live duck: the same outer restore still returns
     * the user's own volume. The level never exceeds the pending restore value, so a lower
     * user/explicit volume is not raised by a duck switch. Does nothing when no duck owns the
     * volume (callers acquire one via [duckForLevel] or [duckMusic] first) or while a paused-media
     * hold owns it. During a phone call only a [target] at or above the restore level is applied,
     * once, as the give-back of that level.
     *
     * @return true when a live duck existed and the stream accepted the (possibly unchanged) level.
     */
    internal fun setDuckLevel(target: Int): Boolean = synchronized(duckLock) {
        if (duckDepth <= 0 || pausedMediaClaimed) return false
        adoptManualVolumeLocked()
        val ceiling = (pendingRestore ?: return false).coerceAtLeast(0)
        val level = target.coerceIn(0, ceiling)
        if (isCarsStream()) return level == ceiling && giveBackOnceLocked(level)
        val current = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        if (current == level) return true
        val applied = setMediaVolumeLocked(level, "set-duck-level")
        Log.i(TAG, "setDuckLevel: target=$target -> $level (ceiling=$ceiling, applied=$applied)")
        applied
    }

    /**
     * Atomically ensures a live media duck leaves STREAM_MUSIC at [target].
     *
     * When a duck is already active its level is adjusted via [setDuckLevel] and null is returned
     * (the caller owns no new hold). Otherwise a new duck is started at [target] and the pre-duck
     * volume is returned for [restoreMusic], or null when nothing is playing, a phone call owns the
     * stream or the volume is already at or below [target]. [includePaused] lets a caller leaving a pause phase settle the
     * stream volume while the paused player is not yet active again, so it resumes already ducked.
     */
    internal fun duckForLevel(target: Int, includePaused: Boolean = false): Int? = synchronized(duckLock) {
        catchUpLocked()
        if (pausedMediaClaimed || isDuckingBlocked) return null
        if (duckDepth > 0) {
            setDuckLevel(target)
            return null
        }
        if (isCarsStream()) return null
        if (!includePaused && !audioManager.isMusicActive) return null
        val saved = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (saved <= target) return null
        val applied = writeStream("duck-level", target).isSuccess
        if (!applied) return null
        registerDuckLocked(saved, target)
        Log.i(TAG, "duckForLevel: $saved -> $target")
        return saved
    }

    /**
     * Makes the paused-media hold the only owner of STREAM_MUSIC until [releasePausedMedia]: ducks
     * of every owner keep their depth bookkeeping but write nothing. Writes no level itself. The
     * level to restore is that of the live duck stack, or else the current one. A level a release
     * could not write back comes before both, while the stream is still as that release left it.
     * No-op during a phone call or when the volume cannot be read.
     *
     * On an open hold only [knobSetsAssistantVolume] is taken over, also during a call. When it
     * turns false, a level set for the assistant goes back to the level from before.
     *
     * With [knobSetsAssistantVolume] (speech follows the media volume) a driver change during the
     * hold is not adopted, and the open hold is persisted so [restoreStuckDuck] restores at any
     * level. Without it a driver change is a media change and is adopted as during a duck.
     */
    internal fun claimPausedMedia(knobSetsAssistantVolume: Boolean): Unit = synchronized(duckLock) {
        catchUpLocked()
        if (pausedMediaClaimed) {
            followPausedKnobLocked(knobSetsAssistantVolume)
            return
        }
        if (isCarsStream()) {
            AudioMonitor.event("media", "hold-refused") { listOf("why" to "call") }
            return
        }
        val driverChangedDuck = adoptManualVolumeLocked() != null
        val stillOwed = owedRestore?.takeIf { currentMediaVolume() == lastAppliedLevel }
        if (duckDepth <= 0) {
            val current = currentMediaVolume() ?: return
            pendingRestore = aftermath.takeBaseline(current, carCall.nowMs())
            noteLevelLocked(current)
        }
        if (stillOwed != null) pendingRestore = stillOwed
        owedRestore = null
        val original = pendingRestore ?: return
        if (knobSetsAssistantVolume) persistPausedHold(original)
        pausedKnobIsForAssistant = knobSetsAssistantVolume
        pausedMediaClaimed = true
        hasPausedLevel = false
        pausedLevelOverridden = driverChangedDuck
        AudioMonitor.event("media", "hold-begin") {
            listOf(
                "original" to original, "knob_for_assistant" to knobSetsAssistantVolume, "depth" to duckDepth,
                "owed" to stillOwed, "driver_changed_duck" to driverChangedDuck,
            )
        }
    }

    // Changes what a knob turn means for the open hold. A turn not yet seen when the knob becomes
    // the assistant's was a media change. When it becomes the media volume again, a level the hold
    // or the driver had set for the assistant goes back to the level from before. Caller holds
    // duckLock.
    private fun followPausedKnobLocked(knobSetsAssistantVolume: Boolean) {
        if (knobSetsAssistantVolume == pausedKnobIsForAssistant) return
        if (knobSetsAssistantVolume) adoptManualVolumeLocked()
        pausedKnobIsForAssistant = knobSetsAssistantVolume
        AudioMonitor.event("media", "hold-knob") {
            listOf("knob_for_assistant" to knobSetsAssistantVolume, "original" to pendingRestore)
        }
        val original = pendingRestore ?: return
        if (knobSetsAssistantVolume) persistPausedHold(original) else leavePausedLevelLocked(original)
    }

    // Takes the stream back from the assistant. A failed write keeps the markers for the release or
    // the next service start.
    private fun leavePausedLevelLocked(original: Int) {
        if (hasPausedLevel || pausedLevelOverridden) {
            if (!putBackLocked(original, "paused-knob")) return
            hasPausedLevel = false
        }
        // A write during a call may not stick: the release decides about the markers then.
        if (isCarsStream()) return
        removePausedHoldMarkers()
        if (duckDepth <= 0) prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
    }

    private fun putBackLocked(level: Int, reason: String): Boolean =
        if (isCarsStream()) giveBackOnceLocked(level) else writeMediaVolumeLocked(level, reason)

    // The markers of a hold whose knob is for the assistant: restoreStuckDuck() restores at any level.
    private fun persistPausedHold(original: Int) {
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, original).apply()
        prefs.edit().putBoolean(KEY_PAUSED_MEDIA_HOLD, true).apply()
        persistPausedLevel(lastAppliedLevel ?: original)
    }

    /**
     * Sets STREAM_MUSIC to [level], clamped to the stream maximum, under the paused-media hold.
     * No-op without the hold, during a phone call, or once the driver or a volume command chose a
     * level during it.
     */
    internal fun setPausedMediaLevel(level: Int): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed || isCarsStream()) return
        adoptManualVolumeLocked()
        if (pausedLevelOverridden) return
        val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(level)
        val target = level.coerceAtMost(max)
        if (!writeMediaVolumeLocked(target, "paused-level")) return
        hasPausedLevel = true
        Log.i(TAG, "paused media level: -> $target (restore $pendingRestore)")
    }

    /**
     * Puts the level to restore back while keeping the paused-media hold. No-op without the hold,
     * during a phone call (the release gives the level back), or once the driver chose a level.
     */
    internal fun restorePausedMedia(): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed || isCarsStream()) return
        adoptManualVolumeLocked()
        if (pausedLevelOverridden) return
        pendingRestore?.let { writeMediaVolumeLocked(it, "paused-restore") }
    }

    /**
     * Restores the level and ends the paused-media hold, also over a level the driver set during it;
     * call it before the player resumes. Ducks still live afterwards restore that same level.
     */
    internal fun releasePausedMedia(): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed) return
        adoptManualVolumeLocked()
        val restored = pendingRestore?.let { putBackLocked(it, "paused-release") } ?: false
        pausedMediaClaimed = false
        AudioMonitor.event("media", "hold-end") {
            listOf(
                "restored" to restored, "original" to pendingRestore, "depth" to duckDepth,
                "overridden" to pausedLevelOverridden,
            )
        }
        // A failed write keeps the markers for the next claim or service start.
        if (!restored) {
            owedRestore = pendingRestore
            return
        }
        removePausedHoldMarkers()
        if (duckDepth > 0) return
        pendingRestore?.let(::endStackLocked)
        pendingRestore = null
        prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
    }

    private fun isStackLiveLocked(): Boolean = duckDepth > 0 || pausedMediaClaimed

    /** Puts back the level a finished phone call left owed, if any; call it before a player resumes. */
    internal fun settleAfterCall(): Unit = synchronized(duckLock) { catchUpLocked() }

    // Takes up what a phone call left to do, before the stream is read or written.
    private fun catchUpLocked() {
        if (isCarsStream()) {
            noteCallLocked()
            return
        }
        if (isStuckRestoreDeferred) restoreStuckDuck()
        settleOwedLocked()
    }

    private fun noteCallLocked() {
        val isStackLive = isStackLiveLocked()
        val wasOwed = aftermath.owedLevel != null
        val levelBeforeMute = aftermath.onCallSeen(
            callNumber = carCall.callNumber,
            liveRestore = pendingRestore.takeIf { isStackLive },
            liveLevel = lastAppliedLevel.takeIf { isStackLive },
            nowMs = carCall.nowMs(),
        )
        if (levelBeforeMute != null && isStackLive) {
            pendingRestore = levelBeforeMute
            prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, levelBeforeMute).apply()
        }
        if (!wasOwed) persistOwedLocked()
    }

    // The last duck or hold is gone and [level] was written back.
    private fun endStackLocked(level: Int) {
        if (isCarsStream()) aftermath.owe() else aftermath.onStackEnded(level, carCall.nowMs())
        if (aftermath.owedLevel == null) removeCallMarkers() else persistOwedLocked()
    }

    private fun settleOwedLocked() {
        if (aftermath.owedLevel == null || isStackLiveLocked()) return
        val live = currentMediaVolume() ?: return
        val level = aftermath.settle(live, carCall.nowMs())
        if (level != null && !setMediaVolumeLocked(level, "after-call")) return
        if (aftermath.owedLevel == null) removeCallMarkers()
    }

    private fun persistOwedLocked() {
        val level = aftermath.owedLevel ?: return
        prefs.edit()
            .putInt(KEY_CALL_RESTORE_LEVEL, level)
            .putInt(KEY_CALL_RESTORE_LEFTOVER, aftermath.leftover ?: level)
            .apply()
    }

    private fun removeCallMarkers() {
        prefs.edit().remove(KEY_CALL_RESTORE_LEVEL).remove(KEY_CALL_RESTORE_LEFTOVER).apply()
    }

    // The one place STREAM_MUSIC is written. The monitor gets the level before, the level asked for
    // and the level read back.
    private fun writeStream(reason: String, level: Int): Result<Unit> {
        val before = if (AudioMonitor.isOn) currentMediaVolume() else null
        val result = runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }
        AudioMonitor.event("media", "volume-write") {
            listOf(
                "reason" to reason, "from" to before, "to" to level, "accepted" to result.isSuccess,
                "now" to currentMediaVolume(), "depth" to duckDepth, "hold" to pausedMediaClaimed,
            )
        }
        return result
    }

    // Writes STREAM_MUSIC only when it differs; false when the stream rejected the level.
    private fun writeMediaVolumeLocked(level: Int, reason: String): Boolean {
        if (currentMediaVolume() != level) {
            val applied = writeStream(reason, level).isSuccess
            if (!applied) return false
        }
        noteLevelLocked(level)
        // The marker keeps the hold's own level through a call, whose writes may not stick.
        if (pausedMediaClaimed && pausedKnobIsForAssistant && !isCarsStream()) persistPausedLevel(level)
        return true
    }

    // Writes STREAM_MUSIC also when it already reads [level]; false when the stream rejected it.
    private fun setMediaVolumeLocked(level: Int, reason: String): Boolean {
        val isApplied = writeStream(reason, level).isSuccess
        if (isApplied) noteLevelLocked(level)
        return isApplied
    }

    // Gives the level from before back once per call: what the car does with the stream after that
    // stays. True when nothing is left to write.
    private fun giveBackOnceLocked(level: Int): Boolean {
        val call = carCall.callNumber
        if (givenBackCall == call) return true
        val isWritten = writeMediaVolumeLocked(level, "call-give-back")
        if (isWritten) givenBackCall = call
        return isWritten
    }

    // Records [level] as the one this stack expects on the stream. A level noted during a call is
    // no baseline, so the first look after it takes the live level without adopting it.
    private fun noteLevelLocked(level: Int) {
        lastAppliedLevel = level
        baselineCall = if (isCarsStream()) NO_CALL else carCall.callNumber
    }

    private fun isCarsStream(): Boolean = carCall.phase() != CarCallPhase.IDLE

    private fun persistPausedLevel(level: Int) {
        prefs.edit()
            .putInt(KEY_PAUSED_MEDIA_LEVEL, level)
            .putLong(KEY_PAUSED_MEDIA_WALL_MS, System.currentTimeMillis())
            .putLong(KEY_PAUSED_MEDIA_ELAPSED_MS, SystemClock.elapsedRealtime())
            .apply()
    }

    private fun removePausedHoldMarkers() {
        prefs.edit()
            .remove(KEY_PAUSED_MEDIA_HOLD)
            .remove(KEY_PAUSED_MEDIA_LEVEL)
            .remove(KEY_PAUSED_MEDIA_WALL_MS)
            .remove(KEY_PAUSED_MEDIA_ELAPSED_MS)
            .apply()
    }

    // Whether an open hold's marker says the live level is still the hold's own. A marker without
    // timestamps counts as fresh.
    private fun isPausedHoldToRestore(current: Int?): Boolean {
        if (!runCatching { prefs.getBoolean(KEY_PAUSED_MEDIA_HOLD, false) }.getOrDefault(false)) return false
        val wallMs = runCatching { prefs.getLong(KEY_PAUSED_MEDIA_WALL_MS, -1L) }.getOrDefault(-1L)
        val elapsedMs = runCatching { prefs.getLong(KEY_PAUSED_MEDIA_ELAPSED_MS, -1L) }.getOrDefault(-1L)
        if (wallMs < 0 || elapsedMs < 0) return true
        val wallAge = System.currentTimeMillis() - wallMs
        val elapsedAge = SystemClock.elapsedRealtime() - elapsedMs
        val isSameBoot = elapsedAge >= 0 && abs(wallAge - elapsedAge) <= CLOCK_SKEW_MS
        if (isSameBoot && elapsedAge <= PAUSED_HOLD_FRESH_MS) return true
        return current != null && current == prefs.getInt(KEY_PAUSED_MEDIA_LEVEL, -1)
    }

    private fun currentMediaVolume(): Int? =
        runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()

    /** Explicitly set the media volume on behalf of the user (agent/automation
     *  media_volume). Atomic with the duck lifecycle: when a live duck or paused-media hold owns
     *  the volume, the level also becomes the value every later restore returns to (and the
     *  persisted stuck-duck marker, so a crash mid-session restores the user's choice
     *  too). Setting the stream and registering the restore target under one lock closes
     *  the race where a session teardown lands between the two and reverts the set. */
    fun applyExplicitVolume(level: Int): Unit = synchronized(duckLock) {
        catchUpLocked()
        writeStream("explicit", level).getOrThrow()
        noteLevelLocked(level)
        owedRestore = null
        // The user's level replaces whatever a call or a killed process still had to put back.
        isStuckRestoreDeferred = false
        aftermath.onExplicitLevel(level, isStackLiveLocked(), carCall.nowMs())
        if (isStackLiveLocked()) {
            pendingRestore = level
            pausedLevelOverridden = pausedMediaClaimed
            prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, level).apply()
            Log.i(TAG, "applyExplicitVolume: -> $level (registered as duck restore target)")
        } else {
            prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
            removePausedHoldMarkers()
            removeCallMarkers()
            Log.i(TAG, "applyExplicitVolume: -> $level")
        }
    }

    /**
     * Returns the STREAM_MUSIC level when it differs from the level this stack last wrote under a
     * live duck hold, or null when the stream still matches that level or no hold is live.
     *
     * A difference is the driver's hand-set level during a policy hold: it is adopted as the
     * restore target and crash-recovery marker, so no later restore reverts it. Under a
     * paused-media hold it is meant for the assistant only: nothing is adopted and null returns.
     * [AssistantMediaCoordinator] calls this on every reconciliation to end its volume hold for
     * the session; [restoreMusic], [setDuckLevel] and [pendingRestoreVolume] adopt the same level
     * themselves, so a restore from any owner (capture session, firmware lease, coordinator)
     * never overwrites the driver's choice.
     */
    internal fun detectManualVolumeChange(): Int? = synchronized(duckLock) {
        adoptManualVolumeLocked()
    }

    // Compares the live STREAM_MUSIC level with lastAppliedLevel while a duck or paused-media hold
    // is live; a difference means the driver turned the knob. A duck adopts it into pendingRestore
    // and the crash marker. A paused-media hold whose knob is for the assistant only stops writing
    // the level and adopts nothing. A level the car set for a phone call, or puts back late after
    // one, is never the driver's. Caller holds duckLock. Returns the adopted level or null.
    private fun adoptManualVolumeLocked(): Int? {
        catchUpLocked()
        if (!isStackLiveLocked() || isCarsStream()) return null
        val applied = lastAppliedLevel ?: return null
        val current = currentMediaVolume() ?: return null
        val isCallsLevel = baselineCall != carCall.callNumber || aftermath.isLateRestore(current, carCall.nowMs())
        noteLevelLocked(current)
        if (current == applied) return null
        reportLevelChange(applied, current, isCallsLevel)
        if (isCallsLevel) return null
        // Kept in case a call shows up right after: the car's mute can precede the call state.
        pendingRestore?.let { aftermath.noteChange(it, applied, current, carCall.nowMs()) }
        if (pausedMediaClaimed && pausedKnobIsForAssistant) {
            pausedLevelOverridden = true
            return null
        }
        pendingRestore = current
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, current).apply()
        Log.i(TAG, "manual media volume change: $applied -> $current (adopted as restore level)")
        return current
    }

    private fun reportLevelChange(from: Int, to: Int, isCallsLevel: Boolean) {
        AudioMonitor.event("media", "volume-changed") {
            val taken = when {
                isCallsLevel -> "ignored-call"
                pausedMediaClaimed && pausedKnobIsForAssistant -> "for-assistant"
                else -> "adopted"
            }
            listOf("from" to from, "to" to to, "taken" to taken)
        }
    }

    /**
     * Requests a transient audio-focus hold on STREAM_MUSIC so other players pause without this
     * stack touching the stream volume. Used instead of a volume duck when speech itself plays on
     * the media stream. Returns true when focus was granted; fail-soft.
     */
    internal fun requestTransientMediaFocus(): Boolean = synchronized(duckLock) {
        if (transientFocusHeld) return true
        val result = runCatching {
            audioManager.requestAudioFocus(
                transientFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        AudioMonitor.event("media", "focus-request") { listOf("kind" to "transient", "result" to result) }
        if (granted) {
            transientFocusHeld = true
            lastDeniedFocusResult = null
            Log.i(TAG, "transient media focus granted")
        } else if (lastDeniedFocusResult != result) {
            lastDeniedFocusResult = result
            Log.w(TAG, "transient media focus not granted: result=$result")
        }
        granted
    }

    /** True while any player is active on the media stream; false when the query fails. */
    internal fun isMusicPlaying(): Boolean = runCatching { audioManager.isMusicActive }.getOrDefault(false)

    /** Releases a transient focus hold acquired by [requestTransientMediaFocus]; no-op otherwise. */
    internal fun abandonTransientMediaFocus() {
        val held = synchronized(duckLock) {
            if (!transientFocusHeld) return
            transientFocusHeld = false
            true
        }
        if (!held) return
        runCatching { audioManager.abandonAudioFocus(transientFocusListener) }
        AudioMonitor.event("media", "focus-abandon")
        Log.i(TAG, "transient media focus abandoned")
    }

    /**
     * One-shot recovery at service start: if the process died between duckMusic() and
     * restoreMusic(), media volume is stuck near zero and no later session can raise it
     * back (duckMusic() no-ops at or below the duck level). Restores the persisted
     * pre-duck volume, but only while the current volume is still at/below the duck
     * level — a volume the user already raised by hand always wins. A death during an open
     * paused-media hold restores at any level: what the driver set then was for the assistant.
     * Once that hold is older than ten minutes or from before a reboot, it only restores while
     * the live level is still the one the hold set. A level still owed after a call is restored over
     * the level the stack had left, or a muted stream. During a phone call nothing is read or
     * written; once the call is over [watchCarCall] runs the recovery, or the next duck or claim does
     * first.
     */
    fun restoreStuckDuck(): Unit = synchronized(duckLock) {
        isStuckRestoreDeferred = false
        // The persisted marker is only trustworthy after a real process death. When the
        // service is recreated inside a living process (task swiped from recents ->
        // WorkManager restart) an active voice session may still own the duck — restoring
        // here would blast music mid-reply; the session's own restoreMusic() handles it.
        // The same goes for a level this process still owes after a call.
        if (isStackLiveLocked() || aftermath.owedLevel != null) {
            Log.i(TAG, "restoreStuckDuck: skipped, duck owned by a live session in this process")
            return
        }
        val saved = prefs.getInt(KEY_PRE_DUCK_VOLUME, -1)
        val owedAfterCall = storedInt(KEY_CALL_RESTORE_LEVEL)
        if (saved < 0 && owedAfterCall < 0) return
        if (isCarsStream()) {
            isStuckRestoreDeferred = true
            AudioMonitor.event("media", "stuck-restore-deferred") { listOf("saved" to saved) }
            Log.i(TAG, "restoreStuckDuck: deferred, a phone call owns the stream")
            return
        }
        val current = currentMediaVolume()
        if (saved >= 0) {
            val isStuck = isPausedHoldToRestore(current) || (current != null && current <= DUCK_VOLUME_INDEX)
            restoreOrDropLocked(saved, current, isStuck)
        } else {
            val leftover = storedInt(KEY_CALL_RESTORE_LEFTOVER)
            val isStuck = current != null && (current == leftover || current <= DUCK_VOLUME_INDEX)
            restoreOrDropLocked(owedAfterCall, current, isStuck)
        }
        prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
        removePausedHoldMarkers()
        removeCallMarkers()
    }

    private fun storedInt(key: String): Int = runCatching { prefs.getInt(key, -1) }.getOrDefault(-1)

    private fun restoreOrDropLocked(saved: Int, current: Int?, isStuck: Boolean) {
        if (!isStuck) {
            AudioMonitor.event("media", "stuck-restore-dropped") { listOf("saved" to saved, "current" to current) }
            Log.i(TAG, "restoreStuckDuck: pending $saved dropped (current volume $current)")
            return
        }
        writeStream("stuck-restore", saved)
            .onSuccess {
                lastAppliedLevel = saved
                owedRestore = null
            }
        Log.i(TAG, "restoreStuckDuck: volume stuck at $current, restored to $saved")
    }

    /**
     * Follows [carCall] until cancelled, so the end of a call is noticed while nothing else looks,
     * does what a call left to make good and notes the level while nothing owns the stream.
     */
    suspend fun watchCarCall() {
        while (true) {
            synchronized(duckLock) { watchOnceLocked() }
            delay(CAR_CALL_POLL_MS)
        }
    }

    private fun watchOnceLocked() {
        catchUpLocked()
        if (isCarsStream() || isStackLiveLocked()) return
        currentMediaVolume()?.let { aftermath.noteIdleLevel(it, carCall.nowMs()) }
    }

    private fun openCabinInput(): MicInput? {
        if (cabinMicrophoneFailures.get() >= MAX_CABIN_MICROPHONE_FAILURES) {
            AudioMonitor.event("mic", "pair-skipped") { listOf("why" to "failed-too-often") }
            return null
        }
        if (!runCatching { useCabinMicrophones() }.getOrDefault(false)) {
            AudioMonitor.event("mic", "pair-skipped") { listOf("why" to "off-or-unsupported") }
            return null
        }
        val input = CabinMicInput.open(READ_CHUNK)
        if (input == null) cabinMicrophoneFailures.incrementAndGet() else cabinMicrophoneFailures.set(0)
        if (input != null) {
            AudioMonitor.event("mic", "open") {
                listOf("pair" to true, "source" to MediaRecorder.AudioSource.UNPROCESSED)
            }
        }
        return input
    }

    private fun openRecord(minBuf: Int): AudioRecord? {
        for (src in SOURCES) {
            val r = runCatching {
                AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
            }.getOrNull()
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) {
                AudioMonitor.event("mic", "open") { listOf("pair" to false, "source" to src) }
                return r
            }
            r?.release()
        }
        AudioMonitor.event("mic", "open-failed")
        return null
    }
}

/** One mic read and the caller's [AudioCapture.captureSession] mark taken when it was captured.
 *  [cabin] holds both cabin microphones; null when only one microphone is recorded. */
class MicFrame<T>(val pcm: ShortArray, val mark: T, val cabin: CabinFrame? = null)
