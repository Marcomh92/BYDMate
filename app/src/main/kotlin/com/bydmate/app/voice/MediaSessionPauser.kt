package com.bydmate.app.voice

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.media.KnobPlayPause
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.split.MEDIACENTER_PKG
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pauses and resumes the active media player through its MediaController transport controls.
 *
 * Selection mirrors the volume-knob media key: active sessions are filtered so the stock
 * `com.byd.mediacenter` session is skipped while idle/stopped (state null/NONE/STOPPED; its idle
 * session starts Kuwo on play, #275), then [KnobPlayPause.pickTarget] prefers a PLAYING session.
 * Only a PLAYING session with a readable token is paused; its package and session token are
 * remembered in memory. [resume] matches that exact package+token (never a null token), plays it
 * once its state is PAUSED, and briefly retries while a just-requested pause is still settling
 * (a short bounded retry, ~5 x 100 ms). A [pause] that finds the remembered session still
 * reporting PAUSED after a play() was sent does not trust that stale sample: it sends a fresh
 * pause instead. Nothing is persisted: after process death a paused player
 * stays paused (the user presses play), matching the fail-closed principle for unknown playback
 * state.
 */
@Singleton
class MediaSessionPauser @Inject constructor(
    @ApplicationContext private val context: Context,
) : MediaPauseController {

    // Test seams, same pattern as ActionDispatcher: JVM tests swap the framework calls out.
    internal var activeControllers: () -> List<MediaController> = {
        MediaSessionListenerService.activeControllers(context)
    }
    internal var sendPause: (MediaController) -> Boolean = { controller ->
        runCatching { controller.transportControls.pause() }.isSuccess
    }
    internal var sendResume: (MediaController) -> Boolean = { controller ->
        runCatching { controller.transportControls.play() }.isSuccess
    }

    // Test seams for the bounded resume retry while a pause transition settles.
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal var retryDelayMs: Long = RESUME_RETRY_DELAY_MS
    internal var maxResumeAttempts: Int = RESUME_MAX_ATTEMPTS

    private val lock = Any()
    private var pausedPackage: String? = null
    private var pausedToken: MediaSession.Token? = null
    private var resumeJob: Job? = null
    // Bumped by every pause()/resume() request; a retry from an older request aborts before
    // touching the transport controls.
    private var resumeEpoch = 0
    // True once a play() was sent for the remembered target since the last pause() began: the
    // player can keep reporting STATE_PAUSED until that asynchronous play lands, so a pause must
    // not trust that stale state. Guarded by [lock]; reset when a pause starts or the remembered
    // target is cleared.
    private var playSentSincePause = false

    override fun pause(): Boolean {
        val previous: Pair<String?, MediaSession.Token?>
        val playInFlight: Boolean
        val epoch: Int
        synchronized(lock) {
            resumeEpoch++
            epoch = resumeEpoch
            resumeJob?.cancel()
            resumeJob = null
            previous = pausedPackage to pausedToken
            playInFlight = playSentSincePause
            pausedPackage = null
            pausedToken = null
            playSentSincePause = false
        }
        val all = runCatching { activeControllers() }.getOrDefault(emptyList())
        val candidates = all.filterNot { isIdleStockSession(it) }
        val index = KnobPlayPause.pickTarget(
            candidates.map { KnobPlayPause.SessionSnapshot(it.packageName, it.playbackState?.state) },
        )
        val target = index?.let { candidates.getOrNull(it) }
        if (target == null) {
            Log.i(TAG, "pause: no media session")
            return reportPause(false, "no-media-session", null, all)
        }
        if (target.playbackState?.state != PlaybackState.STATE_PLAYING) {
            if (keepAlreadyPaused(previous, all, epoch, playInFlight)) {
                Log.i(TAG, "pause: ${target.packageName} is already paused, keeping the pause")
                return reportPause(true, "already-paused", target.packageName, all)
            }
            Log.i(TAG, "pause: ${target.packageName} is not playing, nothing to pause")
            return reportPause(false, "not-playing", target.packageName, all)
        }
        val token = runCatching { target.sessionToken }.getOrNull()
        if (token == null) {
            Log.i(TAG, "pause: ${target.packageName} has no readable session token, not pausing")
            return reportPause(false, "no-token", target.packageName, all)
        }
        val paused = sendPause(target)
        if (!paused) {
            Log.i(TAG, "pause: transport pause failed for ${target.packageName}")
            return reportPause(false, "send-failed", target.packageName, all)
        }
        val remembered = synchronized(lock) {
            if (resumeEpoch != epoch) return@synchronized false
            pausedPackage = target.packageName
            pausedToken = token
            playSentSincePause = false
            true
        }
        if (!remembered) return reportPause(false, "superseded", target.packageName, all)
        Log.i(TAG, "pause: paused ${target.packageName}")
        Trace.event(TraceArea.VOICE, "media-pause", "pkg" to target.packageName)
        return reportPause(true, "paused", target.packageName, all)
    }

    override fun resume() {
        val pkg: String
        val token: MediaSession.Token
        val epoch: Int
        synchronized(lock) {
            pkg = pausedPackage ?: return reportResume(null, "nothing-remembered", 0, emptyList())
            token = pausedToken ?: return
            resumeEpoch++
            epoch = resumeEpoch
            resumeJob?.cancel()
            resumeJob = null
        }
        attemptResume(pkg, token, attempt = 1, epoch = epoch)
    }

    private fun attemptResume(pkg: String, token: MediaSession.Token, attempt: Int, epoch: Int) {
        val all = runCatching { activeControllers() }.getOrDefault(emptyList())
        val target = all.firstOrNull { controller ->
            controller.packageName == pkg &&
                runCatching { controller.sessionToken }.getOrNull() == token
        }
        reportResume(pkg, "attempt", attempt, all)
        if (target == null) {
            reportResume(pkg, "gone", attempt, all)
            if (clearRemembered(pkg, token, epoch)) {
                Log.i(TAG, "resume: paused session $pkg is gone, not resumed")
                Trace.event(TraceArea.VOICE, "media-resume", "pkg" to pkg, "ok" to false, "reason" to "gone")
            }
            return
        }
        when (val state = target.playbackState?.state) {
            PlaybackState.STATE_PAUSED -> {
                // Check the epoch under the same lock as pause()'s invalidation so a pause
                // arriving mid-retry cannot be overtaken by this play() call.
                val resumed = synchronized(lock) {
                    if (!isCurrentLocked(pkg, token, epoch)) return
                    // Marked before the transport call: a pause() that runs before this play()
                    // lands (a thread waiting on the lock, or a transport stub re-entering the
                    // pauser) must see the play as in flight and re-pause rather than accept the
                    // stale STATE_PAUSED sample.
                    playSentSincePause = true
                    val sent = runCatching { sendResume(target) }.getOrDefault(false)
                    if (!sent && isCurrentLocked(pkg, token, epoch)) playSentSincePause = false
                    sent
                }
                if (resumed) {
                    // Traced whenever play() went out, even when a pause() already superseded
                    // this epoch so clearRemembered() below refuses to clear its target.
                    reportResume(pkg, "play-sent", attempt, all)
                    Log.i(TAG, "resume: $pkg resumed=true")
                    Trace.event(TraceArea.VOICE, "media-resume", "pkg" to pkg, "ok" to true)
                    clearRemembered(pkg, token, epoch)
                } else {
                    scheduleRetryOrGiveUp(pkg, token, attempt, epoch, "play-failed")
                }
            }
            PlaybackState.STATE_PLAYING -> {
                // pause() binder success can precede the player reporting PAUSED; retry briefly
                // instead of forgetting the target and leaving media stuck paused later.
                scheduleRetryOrGiveUp(pkg, token, attempt, epoch, "still-playing")
            }
            else -> {
                reportResume(pkg, "left-state-$state", attempt, all)
                if (clearRemembered(pkg, token, epoch)) {
                    Log.i(TAG, "resume: $pkg is $state, leaving it as the user left it")
                    Trace.event(
                        TraceArea.VOICE,
                        "media-resume",
                        "pkg" to pkg,
                        "ok" to false,
                        "reason" to "state-$state",
                    )
                }
            }
        }
    }

    private fun scheduleRetryOrGiveUp(
        pkg: String,
        token: MediaSession.Token,
        attempt: Int,
        epoch: Int,
        reason: String,
    ) {
        if (!synchronized(lock) { isCurrentLocked(pkg, token, epoch) }) return
        if (attempt >= maxResumeAttempts) {
            reportResume(pkg, "gave-up-$reason", attempt, emptyList())
            if (clearRemembered(pkg, token, epoch)) {
                Log.i(TAG, "resume: $pkg not resumed after $attempt attempt(s) ($reason)")
                Trace.event(TraceArea.VOICE, "media-resume", "pkg" to pkg, "ok" to false, "reason" to reason)
            }
            return
        }
        if (retryDelayMs <= 0L) {
            attemptResume(pkg, token, attempt + 1, epoch)
            return
        }
        val job = scope.launch {
            delay(retryDelayMs)
            if (!isActive) return@launch
            attemptResume(pkg, token, attempt + 1, epoch)
        }
        synchronized(lock) {
            if (isCurrentLocked(pkg, token, epoch)) {
                resumeJob?.cancel()
                resumeJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun isCurrentLocked(pkg: String, token: MediaSession.Token, epoch: Int): Boolean =
        resumeEpoch == epoch && pausedPackage == pkg && pausedToken == token

    /**
     * True when the target remembered by the previous [pause] should stay remembered: it still
     * reports STATE_PAUSED and no play() is in flight for it. A play() sent since that pause may
     * not have reached the player yet (the player still reports STATE_PAUSED), so that stale
     * sample is not accepted: a fresh pause is sent and verified instead, and the target stays
     * remembered only when that transport call succeeded under the current [epoch].
     */
    private fun keepAlreadyPaused(
        previous: Pair<String?, MediaSession.Token?>,
        controllers: List<MediaController>,
        epoch: Int,
        playInFlight: Boolean,
    ): Boolean {
        val pkg = previous.first ?: return false
        val token = previous.second ?: return false
        val target = controllers.firstOrNull { controller ->
            controller.packageName == pkg &&
                runCatching { controller.sessionToken }.getOrNull() == token
        } ?: return false
        if (target.playbackState?.state != PlaybackState.STATE_PAUSED) return false
        if (playInFlight) return repauseInFlightPlay(target, pkg, token, epoch)
        return synchronized(lock) {
            if (resumeEpoch != epoch) return false
            pausedPackage = pkg
            pausedToken = token
            playSentSincePause = false
            true
        }
    }

    /**
     * Sends a fresh pause to a player whose play() from [resume] is still in flight. Reports true
     * only when the transport accepted the pause and the pause request [epoch] is still current;
     * the target is then remembered again so a later resume still plays it.
     */
    private fun repauseInFlightPlay(
        target: MediaController,
        pkg: String,
        token: MediaSession.Token,
        epoch: Int,
    ): Boolean {
        if (!sendPause(target)) return false
        val remembered = synchronized(lock) {
            if (resumeEpoch != epoch) return false
            pausedPackage = pkg
            pausedToken = token
            playSentSincePause = false
            true
        }
        if (!remembered) return false
        Log.i(TAG, "pause: re-paused $pkg over an in-flight resume")
        Trace.event(TraceArea.VOICE, "media-pause", "pkg" to pkg)
        return true
    }

    private fun clearRemembered(pkg: String, token: MediaSession.Token, epoch: Int): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(pkg, token, epoch)) return false
            pausedPackage = null
            pausedToken = null
            playSentSincePause = false
            resumeJob?.cancel()
            resumeJob = null
            true
        }

    // Mirrors ActionDispatcher's #275 stock-session filter; kept local for now so this change
    // does not widen into automation/media selection code (follow-up: share it in media/).
    private fun isIdleStockSession(c: MediaController): Boolean {
        val state = c.playbackState?.state
        return c.packageName == MEDIACENTER_PKG &&
            (state == null || state == PlaybackState.STATE_NONE || state == PlaybackState.STATE_STOPPED)
    }

    private companion object {
        private const val TAG = "MediaSessionPauser"
        private const val RESUME_RETRY_DELAY_MS = 100L
        private const val RESUME_MAX_ATTEMPTS = 5
    }
}
