package com.bydmate.app.voice

import android.content.SharedPreferences
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Applies the user's media-handling preferences to playing media across the assistant's phases.
 *
 * The phase is derived from two signals: [enterSession]/[leaveSession] track a listening session
 * (including its thinking/tool gaps), and the TTS `speaking` StateFlow tracks speech with a short
 * release grace so streamed clause gaps do not flap the media. Desired action is the speaking
 * preference while speaking, else the listening preference while a session is live, else none.
 *
 * Volume actions reuse [AudioCapture]'s field-hardened duck stack (depth, pending restore target,
 * crash marker): DUCK leaves the stream at [AudioCapture.DUCK_VOLUME_INDEX], MUTE at index 0.
 * PAUSE uses [MediaPauseController] and resumes only the exact session it paused; when no media
 * session can be paused it degrades honestly to DUCK for that phase. The firmware voice duck
 * ([AutoVoiceDuck]) stays orthogonal: while the firmware owns the voice duck the volume actions
 * are skipped (the firmware ducks at track level), while PAUSE still applies independently and is
 * deliberately not routed through the firmware lease's media lambdas (a late firmware apply must
 * never resume paused media).
 *
 * All state stays in memory and is guarded by one lock. Session/phase transitions reconcile
 * synchronously on the caller thread and preference-listener updates post to the coordinator scope,
 * with all framework calls fail-soft like [com.bydmate.app.data.automation.ActionDispatcher].
 * Nothing is persisted except the duck stack's existing crash marker.
 */
@Suppress("LongParameterList") // policy collaborators and test seams
class AssistantMediaCoordinator(
    private val listenAction: () -> MediaAction,
    private val speakAction: () -> MediaAction,
    private val audioCapture: AudioCapture,
    private val autoVoiceDuck: AutoVoiceDuck,
    private val pauser: MediaPauseController,
    speaking: StateFlow<Boolean>,
    prefs: SharedPreferences? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val speakReleaseGraceMs: Long = SPEAK_RELEASE_GRACE_MS,
) {
    private val stateLock = Any()

    // Guarded by stateLock.
    private var sessionDepth = 0
    private var speakingActive = false
    private var speakingEpoch = 0
    private var speakingReleaseJob: Job? = null
    // True between enterSession() and the firmware lease settling: volume actions are deferred
    // until AutoVoiceDuck.activate() reports whether the firmware took the duck.
    private var firmwareAwaiting = false
    // Pre-duck volume of a hold this coordinator acquired itself via AudioCapture.duckForLevel;
    // null means any live duck is owned by the existing session/automation lease.
    private var ownSavedVolume: Int? = null
    private var pausedByUs = false
    private var lastSnapshot = ""

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // SharedPreferences notifies listeners on the writer's thread (often main from Settings);
        // reconcile touches AudioManager and MediaSession binder services, so move it to scope.
        if (VoiceAudioPrefs.isMediaActionKey(key)) scope.launch { onPrefsChanged() }
    }

    init {
        prefs?.registerOnSharedPreferenceChangeListener(prefsListener)
        scope.launch { speaking.collect(::onSpeakingChanged) }
    }

    /** Marks the start of media-relevant assistant work (continuous session or choice turn). */
    fun enterSession() {
        synchronized(stateLock) {
            sessionDepth++
            if (autoVoiceDuck.mayApply() && !autoVoiceDuck.isActive()) firmwareAwaiting = true
            reconcileLocked()
        }
    }

    /** Marks the end of the session started by [enterSession]; idempotent. */
    fun leaveSession() {
        synchronized(stateLock) {
            if (sessionDepth > 0) sessionDepth--
            if (sessionDepth == 0) firmwareAwaiting = false
            reconcileLocked()
        }
    }

    /** Called once a session's firmware duck lease settled: the firmware either applied or fell back. */
    fun onLeaseSettled() {
        synchronized(stateLock) {
            firmwareAwaiting = false
            reconcileLocked()
        }
    }

    /** Re-applies the policy after a media preference changed; also wired to the prefs listener. */
    fun onPrefsChanged() {
        synchronized(stateLock) {
            reconcileLocked()
        }
    }

    private fun onSpeakingChanged(active: Boolean) {
        synchronized(stateLock) {
            speakingEpoch++
            val epoch = speakingEpoch
            speakingReleaseJob?.cancel()
            speakingReleaseJob = null
            if (active) {
                speakingActive = true
                reconcileLocked()
                return
            }
            if (!speakingActive) return
            if (speakReleaseGraceMs <= 0L) {
                speakingActive = false
                reconcileLocked()
                return
            }
            speakingReleaseJob = scope.launch {
                delay(speakReleaseGraceMs)
                synchronized(stateLock) {
                    if (speakingEpoch == epoch) {
                        speakingReleaseJob = null
                        speakingActive = false
                        reconcileLocked()
                    }
                }
            }
        }
    }

    private fun desiredActionLocked(): MediaAction? = when {
        speakingActive -> speakAction()
        sessionDepth > 0 -> listenAction()
        else -> null
    }

    private fun reconcileLocked() {
        val desired = desiredActionLocked()
        when (desired) {
            null -> {
                releaseOwnVolumeLocked()
                if (pausedByUs) {
                    pausedByUs = false
                    runCatching { pauser.resume() }
                }
            }
            MediaAction.PAUSE -> {
                if (pausedByUs) {
                    releaseOwnVolumeLocked()
                } else if (runCatching { pauser.pause() }.getOrDefault(false)) {
                    pausedByUs = true
                    // Playback stopped: hand back our own volume hold so resume uses the user's
                    // level unless the next phase asks for a duck.
                    releaseOwnVolumeLocked()
                } else {
                    applyVolumeLocked(MediaAction.DUCK)
                }
            }
            MediaAction.DUCK, MediaAction.MUTE -> {
                // Settle the wanted volume BEFORE resuming: playback must never come back at
                // full volume for a moment and then drop when leaving the pause phase. While our
                // pause is still holding the player, the stream is not "active", so the hold must
                // include paused playback explicitly.
                val resuming = pausedByUs
                applyVolumeLocked(desired, forceWhilePaused = resuming)
                if (resuming) {
                    pausedByUs = false
                    runCatching { pauser.resume() }
                }
            }
        }
        logSnapshotLocked(desired)
    }

    private fun applyVolumeLocked(action: MediaAction, forceWhilePaused: Boolean = false) {
        if (autoVoiceDuck.isActive() || firmwareAwaiting) return
        val target = VoiceAudioPrefs.volumeTarget(action)
        val saved = runCatching {
            audioCapture.duckForLevel(target, includePaused = forceWhilePaused)
        }.getOrNull()
        if (saved != null) ownSavedVolume = saved
    }

    private fun releaseOwnVolumeLocked() {
        val saved = ownSavedVolume ?: return
        ownSavedVolume = null
        runCatching { audioCapture.restoreMusic(saved) }
    }

    private fun logSnapshotLocked(desired: MediaAction?) {
        val snapshot = "desired=$desired session=$sessionDepth speaking=$speakingActive " +
            "paused=$pausedByUs ownHold=$ownSavedVolume firmwareActive=${autoVoiceDuck.isActive()} " +
            "awaiting=$firmwareAwaiting"
        if (snapshot == lastSnapshot) return
        lastSnapshot = snapshot
        Trace.event(
            TraceArea.VOICE,
            "media-policy",
            "desired" to (desired?.prefValue ?: "none"),
            "session" to sessionDepth,
            "speaking" to speakingActive,
            "paused" to pausedByUs,
            "own_hold" to ownSavedVolume,
            "firmware" to autoVoiceDuck.isActive(),
            "awaiting" to firmwareAwaiting,
        )
        Log.i(TAG, "reconcile: $snapshot")
    }

    private companion object {
        private const val TAG = "AssistantMedia"
        // Short release grace so the gap between streamed clauses or separate replies does not
        // flap the media between speaking and listening actions.
        private const val SPEAK_RELEASE_GRACE_MS = 400L
    }
}
