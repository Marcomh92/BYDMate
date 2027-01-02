package com.bydmate.app.voice

import android.content.SharedPreferences
import android.media.AudioManager
import android.util.Log
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** STREAM_MUSIC level while media is paused and the firmware voice mode did not apply. */
internal const val PAUSED_MEDIA_VOLUME = 20

/**
 * Applies the user's media-handling preferences to playing media across the assistant's phases.
 *
 * The phase is derived from two signals: [enterSession]/[leaveSession] track a listening session
 * (including its thinking/tool gaps), and speech is tracked as a latched speaking phase. The
 * latch turns on at the first `speaking` edge and stays on until both the raw `speaking` flow
 * and the optional reply-level [replyActive] flow are false; when both are false it releases
 * after [speakReleaseGraceMs]. Sherpa toggles the raw `speaking` flag per streamed clause, so
 * clause gaps longer than the grace keep the phase latched through the reply's queue lifecycle
 * (one reply is one hold), and extra `speaking` edges while latched are gated to a no-op. The
 * reply flag cannot hold the latch forever: when raw `speaking` stayed false for
 * [replyStuckTimeoutMs] while the reply flag never cleared, or when the last session ends with
 * raw `speaking` false, the latch releases and the next raw edge latches again. While a session
 * is open and speech shares the media stream, the release grace is at least [batchGapGraceMs] so
 * the Stage's consecutive batches (announcement, reply, app phrase) stay one hold.
 *
 * Volume actions reuse [AudioCapture]'s field-hardened duck stack (depth, pending restore target,
 * crash marker): DUCK leaves the stream at [AudioCapture.DUCK_VOLUME_INDEX], MUTE at index 0.
 * The stream that speech itself plays on (resolved by `ttsStreamType`, once per reconcile) is
 * never volume-ducked by the speak phase: when it is the media stream, the speak phase hands any
 * own hold back, lifts a hold owned by someone else (firmware-lease media fallback, session
 * sync, capture window) to the driver's level without touching its depth, and asks other players
 * to pause with transient audio focus instead; the next non-bypassed phase re-seats the hold.
 * A lifted foreign hold is not a manual override: a knob change during the lift becomes the
 * restore level, but the next listen phase ducks again, unlike an own hold, which the knob ends
 * for the session.
 * The listen phase and every route on a separate stream keep the DUCK/MUTE policy. A driver's manual
 * STREAM_MUSIC change during a hold ends the hold for that session (the adopted level stays the
 * restore target through [AudioCapture]), and later speaking edges or reconciles do not
 * overwrite it. PAUSE uses [MediaPauseController] and resumes only the exact session it paused;
 * it never lowers STREAM_MUSIC, also when no media session can be paused: if something plays on
 * then, transient audio focus asks it to stop, until the PAUSE phases end (focus taken as the
 * shared-stream substitute stays on only while it is what keeps a player silent). The firmware
 * voice duck ([AutoVoiceDuck]) stays orthogonal: while the firmware owns the voice duck
 * (`isActive()` or its lease is still awaiting settlement) volume actions and the transient
 * focus substitute are skipped, while PAUSE still applies independently and is deliberately not
 * routed through the firmware lease's media lambdas (a late firmware apply must never resume
 * paused media).
 *
 * While the phase's action is PAUSE, whether or not a player could be paused, it alone owns
 * STREAM_MUSIC ([AudioCapture.claimPausedMedia]), so every other duck is a no-op. Unless the
 * firmware owns or may still take the duck, the stream goes to [PAUSED_MEDIA_VOLUME] once the
 * player is silent (waited for a bounded time, after which the level from before comes back;
 * speech that itself plays on the media stream does not wait, since silence cannot be told apart
 * from it). A level the driver sets then is for the assistant only: the level from before is
 * restored before the player resumes or another action takes over. When speech does not follow the
 * media volume (`speechFollowsMediaVolume`), the stream is left alone and a driver change is
 * adopted as a media level. An open hold follows a change of that answer at the next reconcile.
 * Speech whose opened track is on the media stream follows the media volume in every case.
 *
 * During a phone call, and shortly after ([AudioCapture.carCall]), the stream belongs to the car
 * and no transient focus is taken. A player paused here is not resumed while the phone rings, nor
 * during a call that began after the pause; the resume follows the end of the call. A player paused
 * while a call already ran resumes at the end of the phase, so a call state left behind cannot keep
 * media paused. A player only the transient focus stopped is released by the same rules, and a
 * resume held back by a call gives way to a new pause.
 *
 * The latched speaking phase holds its own [AutoVoiceDuck] lease, with or without a session, so
 * speech outside a session also reaches the voice channel and a session ending mid-speech does not
 * drop it. The media fallback of that lease stays with this coordinator. Outside a session, volume
 * and focus actions wait for the lease to settle.
 *
 * All state stays in memory and is guarded by one lock. Session/phase transitions reconcile
 * synchronously on the caller thread and preference-listener updates post to the coordinator scope,
 * with all framework calls fail-soft like [com.bydmate.app.data.automation.ActionDispatcher].
 * The coordinator itself persists nothing; the duck stack and the paused-media hold of
 * [AudioCapture] keep the crash markers.
 */
@Suppress("LongParameterList", "TooManyFunctions") // policy collaborators, test seams and one state machine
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
    // Legacy stream speech plays on (observed from the opened track, predicted before the first
    // one), or null when unknown. When it is the media stream the speak phase never lowers it and
    // uses transient audio focus instead.
    private val ttsStreamType: () -> Int? = { null },
    // True while the speech engine has an open speech-queue reply: set at [TtsEngine.startQueue]
    // and cleared by the reply's queue drain (onDrained delivered to its installed listener) or by
    // a call that stops/supersedes speech; a newer queue keeps it true and stale queues cannot
    // clear it. It does not wait for first audio: the coordinator latches the speaking phase on
    // the first raw `speaking=true` edge and then holds while this stays true. Null when the
    // engine is not reply-tracked.
    private val replyActive: StateFlow<Boolean>? = null,
    // Upper bound for a reply flag that stays true while raw speaking is false (lost drain).
    private val replyStuckTimeoutMs: Long = REPLY_STUCK_TIMEOUT_MS,
    // Minimum release grace while a session is open and speech shares the media stream.
    private val batchGapGraceMs: Long = BATCH_GAP_GRACE_MS,
    // False when speech has its own volume: PAUSE then leaves STREAM_MUSIC where it is.
    private val speechFollowsMediaVolume: () -> Boolean = { true },
    private val carCall: CarCallTracker = audioCapture.carCall,
) {
    private val stateLock = Any()

    // Guarded by stateLock.
    private var sessionDepth = 0
    // Raw last value of the engine's `speaking` flow (dips between streamed clauses).
    private var rawSpeaking = false
    // Last value of the reply-level queue flow; keeps the latch across clause gaps.
    private var replyActiveNow = false
    private var speakingActive = false
    private var speakingEpoch = 0
    private var speakingReleaseJob: Job? = null
    // True between enterSession() and the firmware lease settling: volume actions are deferred
    // until AutoVoiceDuck.activate() reports whether the firmware took the duck.
    private var firmwareAwaiting = false
    // The firmware lease of the current speaking phase; null outside a phase or without firmware duck.
    private var speakHold: SpeakHold? = null
    // True while that lease is not settled yet; separate from the session's flag above.
    private var speakFirmwareAwaiting = false
    // Pre-duck volume of a hold this coordinator acquired itself via AudioCapture.duckForLevel;
    // null means any live duck is owned by the existing session/automation lease.
    private var ownSavedVolume: Int? = null
    private var pausedByUs = false
    // The number of the call that already ran when we paused; null when none did.
    private var callPausedIn: Int? = null
    // True while a call holds the resume back: the player may meanwhile play again by itself.
    private var isResumeHeld = false
    // Whether the PAUSE phase took the focus, not the shared-stream substitute.
    private var isFocusForPause = false
    // True when something played as the focus was taken, so giving it back may start a player.
    private var wasPlayingAtFocus = false
    // The number of the call that already ran when the focus was taken; null when none did.
    private var callFocusTakenIn: Int? = null
    // Waits for the end of a call, which nothing else reports.
    private var callOverJob: Job? = null
    // True while the paused-media hold is wanted on AudioCapture, which refuses it during a call.
    private var pausedMediaHeld = false
    // Waits for the paused player to fall silent.
    private var silenceJob: Job? = null
    private var lastSnapshot = ""
    // Action and STREAM_MUSIC level of the volume hold currently seated by this coordinator; null
    // when it holds no volume. Idempotent reconciliation skips re-applying an identical hold.
    private var seatedAction: MediaAction? = null
    private var appliedVolumeLevel: Int? = null
    // Level the driver changed STREAM_MUSIC to by hand during a hold. Non-null ends volume holds
    // for the rest of the session/phase and is cleared once the coordinator returns to idle.
    private var manualOverrideLevel: Int? = null
    private var transientFocusHeld = false
    // True when a player was playing (or held a duck/pause) at the moment the transient focus was
    // taken, i.e. the focus may really have paused something that must resume already ducked.
    private var playerActiveAtFocus = false
    // Speech stream resolved once per reconcile (framework lookups are not free).
    private var resolvedTtsStream: Int? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // SharedPreferences notifies listeners on the writer's thread (often main from Settings);
        // reconcile touches AudioManager and MediaSession binder services, so move it to scope.
        // The output route is included because it selects the stream speech plays on.
        if (VoiceAudioPrefs.isMediaActionKey(key) || key == VoiceAudioPrefs.KEY_ASSISTANT_OUTPUT_ROUTE) {
            scope.launch { onPrefsChanged() }
        }
    }

    init {
        prefs?.registerOnSharedPreferenceChangeListener(prefsListener)
        scope.launch { speaking.collect(::onSpeakingChanged) }
        replyActive?.let { flow -> scope.launch { flow.collect(::onReplyActiveChanged) } }
    }

    /** Marks the start of media-relevant assistant work (continuous session or choice turn). */
    fun enterSession() {
        synchronized(stateLock) {
            sessionDepth++
            dropFailedSpeakLeaseLocked()
            if (autoVoiceDuck.mayApply() && !autoVoiceDuck.isActive()) firmwareAwaiting = true
            reconcileLocked()
        }
    }

    /** Marks the end of the session started by [enterSession]; idempotent. */
    fun leaveSession() {
        synchronized(stateLock) {
            if (sessionDepth > 0) sessionDepth--
            if (sessionDepth == 0) {
                firmwareAwaiting = false
                if (!rawSpeaking) releaseSpeakLatchLocked()
            }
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

    /**
     * Called from a session lease's media restore, so a firmware duck that applied late takes effect
     * at once. Only posts: the caller holds AutoVoiceDuck's lock.
     */
    fun onSessionLeaseRestore() {
        scope.launch { onPrefsChanged() }
    }

    /** Re-applies the policy after a media preference changed; also wired to the prefs listener. */
    fun onPrefsChanged() {
        synchronized(stateLock) {
            reconcileLocked()
        }
    }

    private fun onSpeakingChanged(active: Boolean) {
        synchronized(stateLock) {
            rawSpeaking = active
            evaluateSpeakingLatchLocked()
        }
    }

    private fun onReplyActiveChanged(active: Boolean) {
        synchronized(stateLock) {
            replyActiveNow = active
            evaluateSpeakingLatchLocked()
        }
    }

    // Latches the speaking phase on the first real audio edge and holds it while either the raw
    // speaking flag or the reply-level queue flow is active, so clause gaps and per-message
    // boundaries inside one reply keep one hold. Extra edges while latched are no-ops; the phase
    // releases after the release grace once both inputs are false, and after replyStuckTimeoutMs
    // when only the reply flag is left true (its drain callback was lost).
    private fun evaluateSpeakingLatchLocked() {
        speakingEpoch++
        val epoch = speakingEpoch
        speakingReleaseJob?.cancel()
        speakingReleaseJob = null
        if (rawSpeaking) {
            if (speakingActive) return
            speakingActive = true
            reconcileLocked()
            return
        }
        if (!speakingActive) return
        val delayMs = if (replyActiveNow) replyStuckTimeoutMs else releaseGraceMsLocked()
        if (delayMs <= 0L) {
            speakingActive = false
            reconcileLocked()
            return
        }
        speakingReleaseJob = scope.launch {
            delay(delayMs)
            synchronized(stateLock) {
                if (speakingEpoch == epoch) {
                    speakingReleaseJob = null
                    speakingActive = false
                    reconcileLocked()
                }
            }
        }
    }

    // Drops the speaking latch and invalidates a pending release; the caller reconciles.
    private fun releaseSpeakLatchLocked() {
        if (!speakingActive) return
        speakingEpoch++
        speakingReleaseJob?.cancel()
        speakingReleaseJob = null
        speakingActive = false
    }

    // Batches of one turn arrive as separate queues, so on the shared stream the grace must also
    // bridge a tool round between them: a release there costs a focus abandon/request cycle.
    private fun releaseGraceMsLocked(): Long {
        if (speakReleaseGraceMs <= 0L || sessionDepth == 0) return speakReleaseGraceMs
        refreshTtsStreamLocked()
        return if (speechSharesMediaStream()) maxOf(speakReleaseGraceMs, batchGapGraceMs) else speakReleaseGraceMs
    }

    private fun desiredActionLocked(): MediaAction? = when {
        speakingActive -> speakAction()
        sessionDepth > 0 -> listenAction()
        else -> null
    }

    private fun reconcileLocked() {
        // First: with an immediate dispatcher the lease settles and reconciles again inside this call.
        syncSpeakLeaseLocked()
        refreshTtsStreamLocked()
        detectManualVolumeOverrideLocked()
        val desired = desiredActionLocked()
        val keepVolumeHold = manualOverrideLevel == null && !speechSharesMediaStream()
        // Before any branch below ducks or resumes: the level from before the pause comes back first.
        if (desired != MediaAction.PAUSE) releasePausedMediaLocked()
        when (desired) {
            null -> {
                syncTransientFocusLocked(false)
                manualOverrideLevel = null
                releaseOwnVolumeLocked()
                resumePausedLocked()
            }
            MediaAction.PAUSE -> reconcilePauseLocked()
            MediaAction.DUCK, MediaAction.MUTE -> {
                if (keepVolumeHold) settleVolumeHoldLocked(desired) else bypassVolumeHoldLocked()
            }
        }
        // A refused paused-media claim is taken up once the call is over.
        if (desired == MediaAction.PAUSE && isCarsStream()) awaitCallOverLocked()
        logSnapshotLocked(desired)
    }

    private fun isCarsStream(): Boolean = carCall.phase() != CarCallPhase.IDLE

    private fun awaitCallOverLocked() {
        if (callOverJob?.isActive == true) return
        callOverJob = scope.launch {
            do delay(CALL_POLL_MS) while (isCarsStream())
            synchronized(stateLock) {
                callOverJob = null
                reconcileLocked()
            }
        }
    }

    // Takes the firmware lease when the speaking phase latches and gives it back when it releases.
    private fun syncSpeakLeaseLocked() {
        if (!speakingActive) {
            releaseSpeakLeaseLocked()
            return
        }
        if (speakHold != null || !autoVoiceDuck.mayApply()) return
        val hold = SpeakHold()
        speakHold = hold
        speakFirmwareAwaiting = true
        scope.launch { takeSpeakLease(hold) }
    }

    // activate() suspends, so the phase may be over by the time the lease arrives.
    private suspend fun takeSpeakLease(hold: SpeakHold) {
        val lease = runCatching {
            // restoreMedia runs under AutoVoiceDuck's lock, so it only posts: taking stateLock
            // there could deadlock against deactivate, which runs under stateLock.
            autoVoiceDuck.activate(
                duckMedia = { null },
                restoreMedia = { scope.launch { onSpeakLeaseRestore(hold) } },
            )
        }.getOrNull()
        synchronized(stateLock) {
            if (speakHold !== hold) {
                lease?.let(::deactivateLocked)
                return
            }
            hold.lease = lease
            speakFirmwareAwaiting = false
            reconcileLocked()
        }
    }

    // The firmware may apply after the activate budget, when this coordinator already ducked the
    // media itself: hand that hold back so both ducks are never on at once.
    private fun onSpeakLeaseRestore(hold: SpeakHold) {
        synchronized(stateLock) {
            if (speakHold !== hold) return
            if (autoVoiceDuck.isActive()) releaseOwnVolumeLocked()
            reconcileLocked()
        }
    }

    // AutoVoiceDuck asks the daemon only for a first level: a settled lease whose call failed would
    // deny a new session its retry. The following reconcile takes a fresh one.
    private fun dropFailedSpeakLeaseLocked() {
        if (speakHold?.lease == null) return
        if (autoVoiceDuck.isActive() || !autoVoiceDuck.mayApply()) return
        releaseSpeakLeaseLocked()
    }

    private fun releaseSpeakLeaseLocked() {
        val hold = speakHold ?: return
        speakHold = null
        speakFirmwareAwaiting = false
        hold.lease?.let(::deactivateLocked)
    }

    private fun deactivateLocked(lease: AutoVoiceDuck.Lease) {
        runCatching { autoVoiceDuck.deactivate(lease) }
    }

    private fun reconcilePauseLocked() {
        pausePlayerLocked()
        // The firmware taking over gives the focus back below: the level from before goes first.
        if (transientFocusHeld && firmwareOwnsDuck()) runCatching { audioCapture.restorePausedMedia() }
        // Focus before the hold: players are asked to stop before the hold may raise the level. A
        // focus this phase took stays until the PAUSE phases end, also after a later pause
        // succeeded: given back now, its player would resume at the paused level. A substitute
        // focus stays only while it is what keeps a player silent.
        val keepsFocus = transientFocusHeld &&
            (isFocusForPause || (wasPlayingAtFocus && !audioCapture.isMusicPlaying()))
        val needsFocus = !pausedByUs && !isCarsStream() && audioCapture.isMusicPlaying()
        // Newly wanted: something plays on although nothing could be paused.
        if (needsFocus && !transientFocusHeld) {
            AudioMonitor.event("media", "pause-fallback") { listOf("why" to "playing-but-not-paused") }
            AudioMonitor.requestSystemDump("media-not-paused")
        }
        val wantsFocus = keepsFocus || needsFocus
        syncTransientFocusLocked(wantsFocus)
        isFocusForPause = transientFocusHeld && wantsFocus
        holdPausedMediaLocked()
    }

    // A player paused by us is only paused again when, after a held-back resume, something really
    // plays: pause() forgets its target when that is briefly buffering, stopped or gone.
    private fun pausePlayerLocked() {
        if (pausedByUs && !(isResumeHeld && audioCapture.isMusicPlaying())) return
        val runningCall = if (carCall.phase() == CarCallPhase.IN_CALL) carCall.callNumber else null
        val isPaused = runCatching { pauser.pause() }.getOrDefault(false)
        // A player already paused by us keeps the call it was first paused in.
        if (isPaused && !pausedByUs) callPausedIn = runningCall
        pausedByUs = isPaused
        isResumeHeld = false
    }

    private fun holdPausedMediaLocked() {
        // Claim first: releasing our own hold under the claim writes nothing, so media cannot get
        // louder before the player is silent.
        pausedMediaHeld = true
        val followsMedia = speechFollowsMediaVolumeLocked()
        // Also blocks ducks in the time a call keeps the claim refused.
        runCatching { audioCapture.setDuckingBlocked(true) }
        runCatching { audioCapture.claimPausedMedia(knobSetsAssistantVolume = followsMedia) }
        releaseOwnVolumeLocked()
        applyPausedLevelLocked()
    }

    private fun applyPausedLevelLocked() {
        if (runCatching { autoVoiceDuck.isActive() }.getOrDefault(false)) {
            runCatching { audioCapture.restorePausedMedia() }
            return
        }
        if (firmwareOwnsDuck() || manualOverrideLevel != null || !speechFollowsMediaVolumeLocked()) return
        // Speech on the media stream keeps it "active", and it must be audible at once.
        if (speechSharesMediaStream() || !audioCapture.isMusicPlaying()) {
            runCatching { audioCapture.setPausedMediaLevel(PAUSED_MEDIA_VOLUME) }
            return
        }
        if (silenceJob?.isActive == true) return
        silenceJob = scope.launch { awaitPausedPlayerSilence() }
    }

    // The track that really opened counts too: a saved method that failed to open may have fallen
    // back to the media stream. Not while the car's voice mode is active: there a voice mode stream
    // can read as the media stream although it has its own volume.
    private fun speechFollowsMediaVolumeLocked(): Boolean {
        val isVoiceModeActive = runCatching { autoVoiceDuck.isActive() }.getOrDefault(false)
        if (resolvedTtsStream == AudioManager.STREAM_MUSIC && !isVoiceModeActive) return true
        return runCatching { speechFollowsMediaVolume() }.getOrDefault(true)
    }

    // Gives up after a bounded time: a player that never falls silent keeps its own level, also
    // when an earlier phase had lowered it, so speech does not play on a lowered stream.
    private suspend fun awaitPausedPlayerSilence() {
        repeat(SILENCE_POLL_ATTEMPTS) {
            delay(SILENCE_POLL_MS)
            synchronized(stateLock) {
                if (!pausedMediaHeld) return
                if (!audioCapture.isMusicPlaying()) {
                    AudioMonitor.event("media", "silence-wait") { listOf("result" to "silent") }
                    reconcileLocked()
                    return
                }
            }
        }
        synchronized(stateLock) {
            AudioMonitor.event("media", "silence-wait") {
                listOf("result" to "still-playing", "held" to pausedMediaHeld)
            }
            if (pausedMediaHeld) runCatching { audioCapture.restorePausedMedia() }
        }
    }

    private fun releasePausedMediaLocked() {
        if (!pausedMediaHeld) return
        pausedMediaHeld = false
        silenceJob?.cancel()
        silenceJob = null
        runCatching { audioCapture.setDuckingBlocked(false) }
        runCatching { audioCapture.releasePausedMedia() }
    }

    // Never lower the stream speech plays on, and never re-hold after the driver took the volume
    // by hand: hand the level back and (for a shared speech stream) ask other players to pause
    // with transient focus instead. Skipped entirely while the firmware owns the voice duck.
    private fun bypassVolumeHoldLocked() {
        if (firmwareOwnsDuck()) {
            syncTransientFocusLocked(false)
        } else {
            val wantTransientFocus = manualOverrideLevel == null && speechSharesMediaStream()
            syncTransientFocusLocked(wantTransientFocus)
            releaseOwnVolumeLocked()
            if (wantTransientFocus) liftForeignHoldLocked()
        }
        // A player we paused stays paused while our focus substitute is up: resuming it would make
        // it re-request focus and play over the agent.
        if (!transientFocusHeld) resumePausedLocked()
    }

    // A hold this coordinator did not seat (firmware-lease media fallback, session sync, capture
    // window, automation speak) would keep the agent's own shared stream at the duck index. Raise
    // it to the restore level without touching its depth; the next settle re-seats it.
    private fun liftForeignHoldLocked() {
        if (!runCatching { audioCapture.isDuckActive() }.getOrDefault(false)) return
        runCatching { audioCapture.setDuckLevel(Int.MAX_VALUE) }
    }

    private fun settleVolumeHoldLocked(desired: MediaAction) {
        // Settle the wanted volume BEFORE abandoning the focus substitute or resuming playback:
        // media must never come back at full volume for a moment and then drop when leaving the
        // pause or shared-stream speech phase. Both our own pause and our transient focus keep
        // the player inactive, so the hold must include paused playback explicitly: the stream
        // is not "active" until the focus is abandoned and the media player resumes. A focus
        // taken while nothing played paused nothing, so it must not force a hold (no pumping).
        val resumingPause = pausedByUs
        val focusPausedPlayer = transientFocusHeld && playerActiveAtFocus
        applyVolumeLocked(desired, forceWhilePaused = resumingPause || focusPausedPlayer)
        syncTransientFocusLocked(false)
        resumePausedLocked()
    }

    /** True while the firmware voice duck owns media handling, or may take it after settling. */
    private fun firmwareOwnsDuck(): Boolean =
        firmwareAwaiting || (speakFirmwareAwaiting && sessionDepth == 0) ||
            runCatching { autoVoiceDuck.isActive() }.getOrDefault(false)

    /** Ends the volume hold for the session when the driver changed STREAM_MUSIC by hand. */
    private fun detectManualVolumeOverrideLocked() {
        if (appliedVolumeLevel == null || manualOverrideLevel != null) return
        val changed = runCatching { audioCapture.detectManualVolumeChange() }.getOrNull() ?: return
        manualOverrideLevel = changed
        releaseOwnVolumeLocked()
    }

    private fun refreshTtsStreamLocked() {
        resolvedTtsStream = runCatching { ttsStreamType() }.getOrNull()
    }

    /** True while the TTS speaks on the same stream the media volume policy lowers. */
    private fun speechSharesMediaStream(): Boolean =
        speakingActive && resolvedTtsStream == AudioManager.STREAM_MUSIC

    // Requests or abandons the transient media focus substitute. Never held while the firmware
    // owns the voice duck (ADR-013 §3 orthogonality); an already held focus is abandoned when the
    // firmware takes over.
    private fun syncTransientFocusLocked(want: Boolean) {
        val effective = want && !firmwareOwnsDuck()
        if (effective) {
            if (!transientFocusHeld) {
                playerActiveAtFocus = pausedByUs || ownSavedVolume != null || isMediaPlayingLocked()
                wasPlayingAtFocus = audioCapture.isMusicPlaying()
                callFocusTakenIn = if (carCall.phase() == CarCallPhase.IN_CALL) carCall.callNumber else null
                transientFocusHeld = runCatching { audioCapture.requestTransientMediaFocus() }.getOrDefault(false)
            }
        } else if (transientFocusHeld) {
            // A player only the focus stopped is released by the same rules as one we paused.
            if (wasPlayingAtFocus && isHeldByCallLocked(callFocusTakenIn)) {
                awaitCallOverLocked()
                return
            }
            transientFocusHeld = false
            playerActiveAtFocus = false
            isFocusForPause = false
            runCatching { audioCapture.abandonTransientMediaFocus() }
        }
    }

    // Whether a phone call keeps a stopped player from starting: while it rings, and during and just
    // after a call that was not already running when the player was stopped.
    private fun isHeldByCallLocked(callStoppedIn: Int?): Boolean = when (carCall.phase()) {
        CarCallPhase.IDLE -> false
        CarCallPhase.RINGING -> true
        CarCallPhase.IN_CALL, CarCallPhase.JUST_ENDED -> carCall.callNumber != callStoppedIn
    }

    // A live duck of any owner means a player was active when it was taken.
    private fun isMediaPlayingLocked(): Boolean =
        runCatching { audioCapture.isDuckActive() || audioCapture.isMusicPlaying() }.getOrDefault(false)

    private fun resumePausedLocked() {
        if (!pausedByUs) return
        // Asked for here, so a call that ends right after this check cannot strand the player.
        isResumeHeld = isHeldByCallLocked(callPausedIn)
        if (isResumeHeld) {
            AudioMonitor.event("media", "resume-held") {
                listOf("phase" to carCall.phase(), "call" to carCall.callNumber, "paused_in_call" to callPausedIn)
            }
            awaitCallOverLocked()
            return
        }
        pausedByUs = false
        // The call watcher may not have looked yet: the player must not start at the call's level.
        runCatching { audioCapture.settleAfterCall() }
        runCatching { pauser.resume() }
    }

    private fun applyVolumeLocked(action: MediaAction, forceWhilePaused: Boolean = false) {
        if (firmwareOwnsDuck()) return
        val target = VoiceAudioPrefs.volumeTarget(action)
        val alreadySeated = seatedAction == action && appliedVolumeLevel == target &&
            runCatching { audioCapture.isDuckActive() }.getOrDefault(false)
        if (alreadySeated) return
        val saved = runCatching {
            audioCapture.duckForLevel(target, includePaused = forceWhilePaused)
        }.getOrNull()
        if (saved != null) ownSavedVolume = saved
        val holdLive = runCatching { audioCapture.isDuckActive() }.getOrDefault(false)
        seatedAction = if (holdLive) action else null
        appliedVolumeLevel = if (holdLive) target else null
    }

    private fun releaseOwnVolumeLocked() {
        seatedAction = null
        appliedVolumeLevel = null
        val saved = ownSavedVolume ?: return
        ownSavedVolume = null
        runCatching { audioCapture.restoreMusic(saved) }
    }

    // Every reconcile, also one that changed nothing: the log line below only shows changes.
    private fun reportReconcileLocked(desired: MediaAction?) {
        AudioMonitor.event("media", "reconcile") {
            listOf(
                "desired" to (desired?.prefValue ?: "none"),
                "session" to sessionDepth,
                "speaking" to speakingActive,
                "raw_speaking" to rawSpeaking,
                "reply" to replyActiveNow,
                "paused_by_us" to pausedByUs,
                "paused_hold" to pausedMediaHeld,
                "own_hold" to ownSavedVolume,
                "firmware" to autoVoiceDuck.isActive(),
                "awaiting" to firmwareAwaiting,
                "speak_awaiting" to speakFirmwareAwaiting,
                "tts_stream" to resolvedTtsStream,
                "follows_media" to speechFollowsMediaVolumeLocked(),
                "seated" to (seatedAction?.prefValue ?: "none"),
                "override" to manualOverrideLevel,
                "focus" to transientFocusHeld,
                "music_active" to audioCapture.isMusicPlaying(),
            )
        }
    }

    private fun logSnapshotLocked(desired: MediaAction?) {
        reportReconcileLocked(desired)
        val ttsStream = resolvedTtsStream
        val sharesMedia = speechSharesMediaStream()
        val snapshot = "desired=$desired session=$sessionDepth speaking=$speakingActive " +
            "reply=$replyActiveNow paused=$pausedByUs ownHold=$ownSavedVolume " +
            "firmwareActive=${autoVoiceDuck.isActive()} awaiting=$firmwareAwaiting " +
            "ttsStream=${ttsStream ?: "unknown"} sharesMedia=$sharesMedia seated=$seatedAction " +
            "override=$manualOverrideLevel focus=$transientFocusHeld"
        if (snapshot == lastSnapshot) return
        lastSnapshot = snapshot
        Trace.event(
            TraceArea.VOICE,
            "media-policy",
            "desired" to (desired?.prefValue ?: "none"),
            "session" to sessionDepth,
            "speaking" to speakingActive,
            "reply" to replyActiveNow,
            "paused" to pausedByUs,
            "own_hold" to ownSavedVolume,
            "firmware" to autoVoiceDuck.isActive(),
            "awaiting" to firmwareAwaiting,
            "tts_stream" to (ttsStream ?: "unknown"),
            "shares_media" to sharesMedia,
            "seated" to (seatedAction?.prefValue ?: "none"),
            "override" to manualOverrideLevel,
            "focus" to transientFocusHeld,
        )
        Log.i(TAG, "reconcile: $snapshot")
    }

    // Identity of one speaking phase's lease: a late settlement must not touch a newer phase.
    private class SpeakHold {
        var lease: AutoVoiceDuck.Lease? = null
    }

    private companion object {
        private const val TAG = "AssistantMedia"
        // Release grace after speech really ends (raw speaking false and the reply queue no
        // longer active) so a separate reply close behind does not flap the media.
        private const val SPEAK_RELEASE_GRACE_MS = 400L
        // Raw speaking false this long with the reply flag still true means the drain was lost.
        private const val REPLY_STUCK_TIMEOUT_MS = 12_000L
        // Covers a tool round between Stage batches of one turn on the shared stream.
        private const val BATCH_GAP_GRACE_MS = 1_500L
        // A player reports itself active for a moment after a pause: polled up to 2 s.
        private const val SILENCE_POLL_MS = 100L
        private const val SILENCE_POLL_ATTEMPTS = 20
        private const val CALL_POLL_MS = 500L
    }
}
