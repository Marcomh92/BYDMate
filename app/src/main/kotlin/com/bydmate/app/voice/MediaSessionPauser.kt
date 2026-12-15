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
 * (a short bounded retry, ~5 x 100 ms). Nothing is persisted: after process death a paused player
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

    override fun pause(): Boolean {
        val previous: Pair<String?, MediaSession.Token?>
        val epoch: Int
        synchronized(lock) {
            resumeEpoch++
            epoch = resumeEpoch
            resumeJob?.cancel()
            resumeJob = null
            previous = pausedPackage to pausedToken
            pausedPackage = null
            pausedToken = null
        }
        val all = runCatching { activeControllers() }.getOrDefault(emptyList())
        val candidates = all.filterNot { isIdleStockSession(it) }
        val index = KnobPlayPause.pickTarget(
            candidates.map { KnobPlayPause.SessionSnapshot(it.packageName, it.playbackState?.state) },
        )
        val target = index?.let { candidates.getOrNull(it) }
        if (target == null) {
            Log.i(TAG, "pause: no media session")
            return false
        }
        if (target.playbackState?.state != PlaybackState.STATE_PLAYING) {
            if (keepAlreadyPaused(previous, all, epoch)) {
                Log.i(TAG, "pause: ${target.packageName} is already paused, keeping the pause")
                return true
            }
            Log.i(TAG, "pause: ${target.packageName} is not playing, nothing to pause")
            return false
        }
        val token = runCatching { target.sessionToken }.getOrNull()
        if (token == null) {
            Log.i(TAG, "pause: ${target.packageName} has no readable session token, not pausing")
            return false
        }
        val paused = sendPause(target)
        if (!paused) {
            Log.i(TAG, "pause: transport pause failed for ${target.packageName}")
            return false
        }
        val remembered = synchronized(lock) {
            if (resumeEpoch != epoch) return false
            pausedPackage = target.packageName
            pausedToken = token
            true
        }
        if (!remembered) return false
        Log.i(TAG, "pause: paused ${target.packageName}")
        Trace.event(TraceArea.VOICE, "media-pause", "pkg" to target.packageName)
        return true
    }

    override fun resume() {
        val pkg: String
        val token: MediaSession.Token
        val epoch: Int
        synchronized(lock) {
            pkg = pausedPackage ?: return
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
        if (target == null) {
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
                    runCatching { sendResume(target) }.getOrDefault(false)
                }
                if (resumed) {
                    if (clearRemembered(pkg, token, epoch)) {
                        Log.i(TAG, "resume: $pkg resumed=true")
                        Trace.event(TraceArea.VOICE, "media-resume", "pkg" to pkg, "ok" to true)
                    }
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

    private fun keepAlreadyPaused(
        previous: Pair<String?, MediaSession.Token?>,
        controllers: List<MediaController>,
        epoch: Int,
    ): Boolean {
        val pkg = previous.first ?: return false
        val token = previous.second ?: return false
        val target = controllers.firstOrNull { controller ->
            controller.packageName == pkg &&
                runCatching { controller.sessionToken }.getOrNull() == token
        } ?: return false
        if (target.playbackState?.state != PlaybackState.STATE_PAUSED) return false
        return synchronized(lock) {
            if (resumeEpoch != epoch) return false
            pausedPackage = pkg
            pausedToken = token
            true
        }
    }

    private fun clearRemembered(pkg: String, token: MediaSession.Token, epoch: Int): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(pkg, token, epoch)) return false
            pausedPackage = null
            pausedToken = null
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
