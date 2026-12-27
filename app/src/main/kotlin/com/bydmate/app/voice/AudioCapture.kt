package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

@Suppress("TooManyFunctions") // one capture/duck stack under one lock: capture, duck, restore, level and focus
class AudioCapture(
    private val audioManager: AudioManager,
    private val prefs: SharedPreferences,
    // Owns the media duck while a firmware voice duck lease is live (#353).
    private val autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
    // Asked at every session start: whether to record both cabin microphones to place the speaker.
    private val useCabinMicrophones: () -> Boolean = { false },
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
        private const val PAUSED_HOLD_FRESH_MS = 10 * 60_000L
        // Both clocks age alike within one boot; a bigger gap means a reboot or a set clock.
        private const val CLOCK_SKEW_MS = 30_000L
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

    // True while a paused-media hold owns the volume (see claimPausedMedia): ducks write nothing.
    // Guarded by duckLock.
    private var pausedMediaClaimed = false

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

        // Fix C — release the already-initialized recording and abandon focus if
        // requestAudioFocus or startRecording throw (otherwise both resources leak
        // because awaitClose has not been registered yet at this point).
        try {
            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            input.start()
        } catch (t: Throwable) {
            runCatching { input.release() }
            runCatching { audioManager.abandonAudioFocus(null) }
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
            runCatching { audioManager.abandonAudioFocus(null) }
            restoreDuck()
            worker.interrupt()
        }
    }.buffer(CAPTURE_BUFFER_FRAMES)

    /** Lower background media so it doesn't drown out the speaker / force the user to
     *  shout into the mic. Only acts when music is actually playing and louder than the
     *  duck target. Returns the pre-duck volume to restore later, or null if nothing
     *  was changed (so restoreMusic is a no-op and never bumps volume up unexpectedly).
     *  Also does nothing while a paused-media hold owns the volume (see claimPausedMedia). */
    // internal for direct unit tests
    internal fun duckMusic(): Int? = synchronized(duckLock) {
        if (pausedMediaClaimed || !audioManager.isMusicActive) return null
        val saved = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        // Near-zero, not 15%: DiLink's MUSIC scale is 0..39, so 15% (~index 5) is still clearly
        // audible over the mic and over the agent's own replies (field defect APK 336). Index 1
        // keeps playback alive (position keeps advancing) while being effectively silent.
        val target = DUCK_VOLUME_INDEX
        if (saved <= target) return null
        val applied = runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }.isSuccess
        if (!applied) return null
        duckDepth++
        pendingRestore = saved
        lastAppliedLevel = target
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, saved).apply()
        Log.i(TAG, "duckMusic: $saved -> $target")
        return saved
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
     */
    // internal for direct unit tests
    internal fun restoreMusic(saved: Int?): Unit = synchronized(duckLock) {
        saved ?: return
        adoptManualVolumeLocked()
        duckDepth = (duckDepth - 1).coerceAtLeast(0)
        if (pausedMediaClaimed) return
        val target = pendingRestore ?: saved
        val restored = runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }.isSuccess
        if (duckDepth == 0) {
            pendingRestore = null
            // Volume first, marker second: if the process dies in between, the marker is
            // still there for restoreStuckDuck(). And if the physical restore failed, the
            // kept marker is the only remaining chance to unstick the volume at next start.
            if (restored) prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
        }
        if (restored) lastAppliedLevel = target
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
     * hold owns it.
     *
     * @return true when a live duck existed and the stream accepted the (possibly unchanged) level.
     */
    internal fun setDuckLevel(target: Int): Boolean = synchronized(duckLock) {
        if (duckDepth <= 0 || pausedMediaClaimed) return false
        adoptManualVolumeLocked()
        val ceiling = (pendingRestore ?: return false).coerceAtLeast(0)
        val level = target.coerceIn(0, ceiling)
        val current = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        if (current == level) return true
        val applied = runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        }.isSuccess
        if (applied) lastAppliedLevel = level
        Log.i(TAG, "setDuckLevel: target=$target -> $level (ceiling=$ceiling, applied=$applied)")
        applied
    }

    /**
     * Atomically ensures a live media duck leaves STREAM_MUSIC at [target].
     *
     * When a duck is already active its level is adjusted via [setDuckLevel] and null is returned
     * (the caller owns no new hold). Otherwise a new duck is started at [target] and the pre-duck
     * volume is returned for [restoreMusic], or null when nothing is playing or the volume is
     * already at or below [target]. [includePaused] lets a caller leaving a pause phase settle the
     * stream volume while the paused player is not yet active again, so it resumes already ducked.
     */
    internal fun duckForLevel(target: Int, includePaused: Boolean = false): Int? = synchronized(duckLock) {
        if (pausedMediaClaimed) return null
        if (duckDepth > 0) {
            setDuckLevel(target)
            return null
        }
        if (!includePaused && !audioManager.isMusicActive) return null
        val saved = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (saved <= target) return null
        val applied = runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }.isSuccess
        if (!applied) return null
        duckDepth++
        pendingRestore = saved
        lastAppliedLevel = target
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, saved).apply()
        Log.i(TAG, "duckForLevel: $saved -> $target")
        return saved
    }

    /**
     * Makes the paused-media hold the only owner of STREAM_MUSIC until [releasePausedMedia]: ducks
     * of every owner keep their depth bookkeeping but write nothing. Writes no level itself. The
     * level to restore is that of the live duck stack, or else the current one. A level a release
     * could not write back comes before both, while the stream is still as that release left it.
     * No-op when already held or when the volume cannot be read.
     *
     * With [knobSetsAssistantVolume] (speech follows the media volume) a driver change during the
     * hold is not adopted, and the open hold is persisted so [restoreStuckDuck] restores at any
     * level. Without it a driver change is a media change and is adopted as during a duck.
     */
    internal fun claimPausedMedia(knobSetsAssistantVolume: Boolean): Unit = synchronized(duckLock) {
        if (pausedMediaClaimed) return
        val driverChangedDuck = adoptManualVolumeLocked() != null
        val stillOwed = owedRestore?.takeIf { currentMediaVolume() == lastAppliedLevel }
        if (duckDepth <= 0) {
            val current = currentMediaVolume() ?: return
            pendingRestore = current
            lastAppliedLevel = current
        }
        if (stillOwed != null) pendingRestore = stillOwed
        owedRestore = null
        val original = pendingRestore ?: return
        if (knobSetsAssistantVolume) {
            prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, original).apply()
            prefs.edit().putBoolean(KEY_PAUSED_MEDIA_HOLD, true).apply()
            persistPausedLevel(lastAppliedLevel ?: original)
        }
        pausedKnobIsForAssistant = knobSetsAssistantVolume
        pausedMediaClaimed = true
        pausedLevelOverridden = driverChangedDuck
    }

    /**
     * Sets STREAM_MUSIC to [level], clamped to the stream maximum, under the paused-media hold.
     * No-op without the hold, or once the driver or a volume command chose a level during it.
     */
    internal fun setPausedMediaLevel(level: Int): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed) return
        adoptManualVolumeLocked()
        if (pausedLevelOverridden) return
        val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(level)
        val target = level.coerceAtMost(max)
        if (writeMediaVolumeLocked(target)) Log.i(TAG, "paused media level: -> $target (restore $pendingRestore)")
    }

    /**
     * Puts the level to restore back while keeping the paused-media hold. No-op without the hold, or
     * once the driver chose a level during it.
     */
    internal fun restorePausedMedia(): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed) return
        adoptManualVolumeLocked()
        if (pausedLevelOverridden) return
        pendingRestore?.let(::writeMediaVolumeLocked)
    }

    /**
     * Restores the level and ends the paused-media hold, also over a level the driver set during it;
     * call it before the player resumes. Ducks still live afterwards restore that same level.
     */
    internal fun releasePausedMedia(): Unit = synchronized(duckLock) {
        if (!pausedMediaClaimed) return
        adoptManualVolumeLocked()
        val restored = pendingRestore?.let(::writeMediaVolumeLocked) ?: false
        pausedMediaClaimed = false
        // A failed write keeps the markers for the next claim or service start.
        if (!restored) {
            owedRestore = pendingRestore
            return
        }
        removePausedHoldMarkers()
        if (duckDepth > 0) return
        pendingRestore = null
        prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
    }

    // Writes STREAM_MUSIC only when it differs; false when the stream rejected the level.
    private fun writeMediaVolumeLocked(level: Int): Boolean {
        if (currentMediaVolume() != level) {
            val applied = runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
            }.isSuccess
            if (!applied) return false
        }
        lastAppliedLevel = level
        if (pausedMediaClaimed && pausedKnobIsForAssistant) persistPausedLevel(level)
        return true
    }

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
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        lastAppliedLevel = level
        owedRestore = null
        if (duckDepth > 0 || pausedMediaClaimed) {
            pendingRestore = level
            pausedLevelOverridden = pausedMediaClaimed
            prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, level).apply()
            Log.i(TAG, "applyExplicitVolume: -> $level (registered as duck restore target)")
        } else {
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
    // the level and adopts nothing. Caller holds duckLock. Returns the adopted level or null.
    private fun adoptManualVolumeLocked(): Int? {
        if (duckDepth <= 0 && !pausedMediaClaimed) return null
        val applied = lastAppliedLevel ?: return null
        val current = currentMediaVolume() ?: return null
        if (current == applied) return null
        lastAppliedLevel = current
        if (pausedMediaClaimed && pausedKnobIsForAssistant) {
            pausedLevelOverridden = true
            return null
        }
        pendingRestore = current
        prefs.edit().putInt(KEY_PRE_DUCK_VOLUME, current).apply()
        Log.i(TAG, "manual media volume change: $applied -> $current (adopted as restore level)")
        return current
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
     * the live level is still the one the hold set.
     */
    fun restoreStuckDuck() {
        // The persisted marker is only trustworthy after a real process death. When the
        // service is recreated inside a living process (task swiped from recents ->
        // WorkManager restart) an active voice session may still own the duck — restoring
        // here would blast music mid-reply; the session's own restoreMusic() handles it.
        if (synchronized(duckLock) { duckDepth > 0 || pausedMediaClaimed }) {
            Log.i(TAG, "restoreStuckDuck: skipped, duck owned by a live session in this process")
            return
        }
        val saved = prefs.getInt(KEY_PRE_DUCK_VOLUME, -1)
        if (saved < 0) return
        val cur = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        if (isPausedHoldToRestore(cur) || (cur != null && cur <= DUCK_VOLUME_INDEX)) {
            runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0) }
                .onSuccess {
                    lastAppliedLevel = saved
                    owedRestore = null
                }
            Log.i(TAG, "restoreStuckDuck: volume stuck at $cur, restored to $saved")
        } else {
            Log.i(TAG, "restoreStuckDuck: pending $saved dropped (current volume $cur)")
        }
        prefs.edit().remove(KEY_PRE_DUCK_VOLUME).apply()
        removePausedHoldMarkers()
    }

    private fun openCabinInput(): MicInput? {
        if (cabinMicrophoneFailures.get() >= MAX_CABIN_MICROPHONE_FAILURES) return null
        if (!runCatching { useCabinMicrophones() }.getOrDefault(false)) return null
        val input = CabinMicInput.open(READ_CHUNK)
        if (input == null) cabinMicrophoneFailures.incrementAndGet() else cabinMicrophoneFailures.set(0)
        return input
    }

    private fun openRecord(minBuf: Int): AudioRecord? {
        for (src in SOURCES) {
            val r = runCatching {
                AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
            }.getOrNull()
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) return r
            r?.release()
        }
        return null
    }
}

/** One mic read and the caller's [AudioCapture.captureSession] mark taken when it was captured.
 *  [cabin] holds both cabin microphones; null when only one microphone is recorded. */
class MicFrame<T>(val pcm: ShortArray, val mark: T, val cabin: CabinFrame? = null)
