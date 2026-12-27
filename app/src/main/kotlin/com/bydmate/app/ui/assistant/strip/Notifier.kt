package com.bydmate.app.ui.assistant.strip

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageScheduler
import com.bydmate.app.assistant.stage.StageTimer
import com.bydmate.app.assistant.stage.StripGate
import com.bydmate.app.assistant.stage.StripSurfaces
import com.bydmate.app.ui.assistant.CardWindow
import com.bydmate.app.voice.VoiceEarcon
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Drives the single notification strip (Sections 4.6.3, 4.7.2, 4.12).
 *
 * [show] is the only entry point later units (messages, calls, the backlog at connect) use; they
 * never edit the strip UI. One notification is on the strip at a time:
 * - a newer spec with the same thread key ([StripSpec.key]: the same `ref`) updates the shown
 *   strip and restarts its countdown;
 * - a spec of another thread replaces the shown strip and adds "+N" to it (`+1` for the first
 *   replaced notification, `+2` for the second, and so on; reset when the strip disappears);
 * - while the Stage reports a list or confirmation card on screen ([StripGate.isWaitingForDialogue])
 *   the notification waits behind it, re-checked every [STRIP_WAIT_RETRY_MS] and shown at the
 *   latest [STRIP_MAX_WAIT_MS] after it was queued; a shown strip is taken down into that queue
 *   by the next notification, so no spec bypasses the hold;
 * - the screen entry ([StripSurfaces]), the countdown and the chime start only once the window
 *   reports that it attached ([StripHost.show]); when it cannot attach (overlay permission
 *   missing or attach failed) the notification is dropped without an entry, chime or expiry;
 * - the chime plays through the injected [chime] unless the spec turns it off or the Stage
 *   reports speech or a call ([StripGate.isChimeHeld]) at the moment the strip is shown;
 * - it counts down [StripSpec.countdownSeconds] from presentation (a late window attach only arms
 *   the remaining time) and hides when the count runs out (the close ring sits on ✕); reaching 0
 *   calls [StripSpec.onExpire];
 * - Play is disabled while [StripGate.isPlayDisabled] (a call is active or TTS is off),
 *   re-checked every [STRIP_REFRESH_MS] while shown and again on a tap;
 * - taps hide the strip before their handler runs: Play calls [StripSpec.onPlay], Call back
 *   [StripSpec.onCallBack], ✕ [StripSpec.onDismiss], a mute choice [StripSpec.onMute];
 * - a message strip with [StripSpec.onMute] has a mute panel: opening it leaves at least
 *   [STRIP_PANEL_MIN_COUNTDOWN_MS] on a running countdown; an update of the same thread keeps it
 *   open with the chosen side and holds the shown text until it closes.
 *
 * What is shown is published to the Stage as a [com.bydmate.app.assistant.core.VisibleStrip]
 * entry (`StripSurfaces`) so `<context screen>` reports it (Section 4.10 item 10); it carries the
 * sender and the ref only, never message text (AV-18, T-4).
 *
 * Thread-safe: [show] and the taps may come from any thread. State changes are guarded by one
 * lock and every host operation is enqueued through [StripHost.dispatch] while that lock is
 * held, so the window executes shows, updates and hides in the same total order as the state
 * transitions, whichever thread called in; spec handlers and the chime run after the lock is
 * released.
 *
 * @param host Window that draws the strip ([NotificationStripWindow]) or a recording fake.
 * @param gate Dialogue holds of the Stage ([Stage.stripGate]).
 * @param scheduler Timer seam for the countdown, the dialogue wait and the refresh ticker
 *   ([StageScheduler], virtual time in tests).
 * @param chime Plays the strip chime on the assistant output route and gain (ADR-013).
 * @param clock Monotonic milliseconds, used for the wait cap and the remaining time at attach.
 */
@Singleton
@Suppress("TooManyFunctions") // one small method per strip transition; the state machine is one purpose
class Notifier internal constructor(
    private val host: StripHost,
    private val gate: StripGate,
    private val scheduler: StageScheduler,
    private val chime: () -> Unit,
    private val clock: () -> Long,
    isCarOff: () -> Boolean = { false },
) : StripTapListener {

    private val carOffCheck: () -> Boolean = isCarOff

    @Inject
    constructor(
        @ApplicationContext context: Context,
        stage: Stage,
        cardWindow: CardWindow,
        earcon: VoiceEarcon,
        ignition: IgnitionSource,
    ) : this(
        host = NotificationStripWindow(context.applicationContext, cardWindow),
        gate = stage.stripGate,
        scheduler = MainThreadScheduler(),
        chime = earcon::chime,
        clock = SystemClock::elapsedRealtime,
        isCarOff = { ignition.powerState.value == PowerState.OFF },
    )

    private val lock = Any()
    private var shown: ShownStrip? = null
    private var queued: QueuedStrip? = null
    private var extra = 0
    private var presentationId = 0L
    private var expiryTimer: StageTimer? = null
    private var refreshTimer: StageTimer? = null
    private var retryTimer: StageTimer? = null
    private var deadlineTimer: StageTimer? = null
    private val lastGroupChimeAtMs = HashMap<String, Long>()

    init {
        host.listener = this
    }

    /** True while the car is off (D-10): the strip shows no new notification and plays no chime. */
    fun isCarOff(): Boolean = runCatching { carOffCheck() }.getOrDefault(false)

    /**
     * Hides every message strip (shown or queued) without invoking handlers: the inbox content
     * was cleared (ignition off, link down, unpairing or two-hour/keep expiry; MSG-16).
     */
    fun hideMessageStrips() {
        synchronized(lock) {
            if (queued?.spec?.isMessageKind() == true) {
                queued = null
                cancelWaitTimersLocked()
            }
            val current = shown
            if (current != null && current.spec.isMessageKind()) hideLocked()
        }
    }

    /** Hides every missed-call strip (shown or queued) without invoking handlers: calls were switched off (D-1). */
    fun hideCallStrips() {
        synchronized(lock) {
            if (queued?.spec?.isCallKind() == true) {
                queued = null
                cancelWaitTimersLocked()
            }
            val current = shown
            if (current != null && current.spec.isCallKind()) hideLocked()
        }
    }

    /** Hides the strip of thread [ref] when it is still shown or queued (read on the phone; MSG-16). */
    fun hideMessageRef(ref: String) {
        synchronized(lock) {
            if (queued?.spec?.ref == ref) {
                queued = null
                cancelWaitTimersLocked()
            }
            val current = shown ?: return
            if (current.spec.ref == ref && current.spec.isMessageKind()) hideLocked()
        }
    }

    /**
     * Submits [spec] to the notification strip (Sections 4.6.3, 4.12). Safe to call from any
     * thread. A spec for the thread already shown (same [StripSpec.key]) updates it; a spec of
     * another thread replaces it and adds "+N"; while a list or confirmation card is visible the
     * newest spec waits behind it with the accumulated "+N".
     */
    fun show(spec: StripSpec) {
        if (isCarOff()) return
        val normalized = spec.sanitized()
        val replaced = synchronized(lock) {
            val before = listOfNotNull(shown?.spec, queued?.spec)
            showLocked(normalized)
            before.filter { it.key != normalized.key }
        }
        replaced.forEach { old -> old.onReplaced?.let { runHandler("strip replaced handler", it) } }
    }

    /**
     * True when the shown strip of [ref] plays a chime. Decided when the strip is shown, so that
     * speech starting right after doesn't swallow it.
     */
    fun willChime(ref: String): Boolean =
        synchronized(lock) { shown?.takeIf { it.spec.ref == ref }?.isChimeWanted == true }

    override fun onPlayTapped() {
        var handler: (() -> Unit)? = null
        synchronized(lock) {
            val current = shown ?: return
            if (!current.view.hasPlay) return
            if (gate.isPlayDisabled()) {
                refreshLocked(current)?.let(::pushViewLocked)
            } else {
                handler = current.spec.onPlay
                hideLocked()
            }
        }
        handler?.let { action -> runHandler("strip play handler", action) }
    }

    override fun onCallBackTapped() {
        var handler: (() -> Unit)? = null
        synchronized(lock) {
            val current = shown ?: return
            if (!current.view.hasCallBack) return
            handler = current.spec.onCallBack
            hideLocked()
        }
        handler?.let { action -> runHandler("strip call back handler", action) }
    }

    override fun onCloseTapped() {
        var handler: (() -> Unit)? = null
        synchronized(lock) {
            val current = shown ?: return
            handler = current.spec.onDismiss
            hideLocked()
        }
        handler?.let { action -> runHandler("strip dismiss handler", action) }
    }

    override fun onMuteTapped(presentationId: Long, scope: MuteScope, duration: MuteDuration) {
        var handler: ((MuteScope, MuteDuration) -> Unit)? = null
        synchronized(lock) {
            val current = muteTargetLocked(presentationId) ?: return
            handler = current.spec.onMute
            hideLocked()
        }
        handler?.let { action -> runHandler("strip mute handler") { action(scope, duration) } }
    }

    override fun onMutePanelTapped(presentationId: Long) {
        synchronized(lock) {
            val current = muteTargetLocked(presentationId) ?: return
            if (current.view.mutePanel == null) {
                current.view = current.view.copy(mutePanel = MuteScope.CHAT)
                extendCountdownLocked(current)
            } else {
                current.view = current.view.copy(mutePanel = null, text = current.spec.messageText)
            }
            pushViewLocked(current.view)
        }
    }

    override fun onMuteScopeTapped(presentationId: Long, scope: MuteScope) {
        synchronized(lock) {
            val current = muteTargetLocked(presentationId) ?: return
            if (current.view.mutePanel == null) return
            current.view = current.view.copy(mutePanel = scope)
            pushViewLocked(current.view)
        }
    }

    /** The shown strip when it has a mute control and [id] was drawn for its thread, else null. */
    private fun muteTargetLocked(id: Long): ShownStrip? =
        shown?.takeIf { it.view.hasMute && id >= it.firstPresentationId }

    /** Restarts a running countdown that has less than [STRIP_PANEL_MIN_COUNTDOWN_MS] left. */
    private fun extendCountdownLocked(current: ShownStrip) {
        val view = current.view
        if (!view.countdown.counting) return
        val nowMs = clock()
        if (view.startedAtMs + view.countdown.totalMs - nowMs >= STRIP_PANEL_MIN_COUNTDOWN_MS) return
        current.view = view.copy(countdown = countdownOf(STRIP_PANEL_MIN_COUNTDOWN_MS), startedAtMs = nowMs)
        // Before the window attached, onAttached arms the timer from the view.
        if (!current.attached) return
        expiryTimer?.cancel()
        expiryTimer = scheduler.schedule(STRIP_PANEL_MIN_COUNTDOWN_MS) { onExpired(view.presentationId) }
    }

    /** Applies a new spec to the shown, queued or idle strip; host operations are enqueued here. */
    private fun showLocked(spec: StripSpec) {
        if (isCarOff()) return
        val waiting = queued
        if (gate.isWaitingForDialogue()) {
            queueLocked(spec, waiting)
            return
        }
        val current = shown
        if (current != null) {
            if (current.key != spec.key) extra += 1
            presentLocked(spec)
            return
        }
        if (waiting != null && waiting.spec.key != spec.key) extra += 1
        presentLocked(spec)
    }

    /** Queues [spec] behind a visible dialogue card, taking a shown strip down first. */
    private fun queueLocked(spec: StripSpec, waiting: QueuedStrip?) {
        if (waiting != null && waiting.spec.key != spec.key) extra += 1
        val current = shown
        if (current != null) {
            if (current.key != spec.key) extra += 1
            clearShownLocked()
        }
        queued = QueuedStrip(spec, waiting?.sinceMs ?: clock())
        armWaitTimersLocked()
    }

    /**
     * Shows [spec] now in place of whatever was shown (a same-thread update or an other-thread
     * replacement) and asks the host to draw it; the attached callback starts the countdown,
     * the screen entry and the chime.
     */
    private fun presentLocked(spec: StripSpec) {
        queued = null
        cancelWaitTimersLocked()
        cancelShownTimersLocked()
        val previous = shown?.takeIf { it.key == spec.key }
        val id = ++presentationId
        val view = buildViewLocked(spec, id, previous?.view)
        shown = ShownStrip(
            spec = spec,
            key = spec.key,
            view = view,
            isChimeWanted = spec.chime && !gate.isChimeHeld(),
            firstPresentationId = previous?.firstPresentationId ?: id,
        )
        pushViewLocked(view)
    }

    /** Enqueues a window show/update on the host's ordered main-thread queue. */
    private fun pushViewLocked(view: StripView) {
        val id = view.presentationId
        host.dispatch(Runnable { host.show(view) { attached -> onAttached(id, attached) } })
    }

    /**
     * The window's answer to [pushViewLocked]: once it attached, starts the countdown timer, the
     * Play refresh ticker, the screen entry and the chime; when it could not attach, drops the
     * notification silently (no entry, chime, expiry or handler).
     */
    private fun onAttached(id: Long, attached: Boolean) {
        var playChime = false
        synchronized(lock) {
            val current = shown ?: return
            if (current.view.presentationId != id || current.attached) return
            if (!attached) {
                Log.w(TAG, "strip window did not attach; notification dropped")
                hideLocked()
                return
            }
            current.attached = true
            if (isCarOff()) {
                hideLocked()
                return
            }
            val nowMs = clock()
            val totalMs = current.view.countdown.totalMs
            val remainingMs = (totalMs - (nowMs - current.view.startedAtMs)).coerceIn(0L, totalMs)
            expiryTimer = if (totalMs > 0L) scheduler.schedule(remainingMs) { onExpired(id) } else null
            armRefreshLocked(id)
            StripSurfaces.publish(current.spec.visibleEntry())
            playChime = current.isChimeWanted
            if (playChime && current.spec.throttleChime) {
                val last = lastGroupChimeAtMs[current.key]
                if (last != null && nowMs - last < GROUP_CHIME_MIN_INTERVAL_MS) {
                    playChime = false
                } else {
                    lastGroupChimeAtMs[current.key] = nowMs
                }
            }
        }
        if (playChime) runHandler("strip chime", chime)
    }

    private fun StripSpec.isMessageKind(): Boolean =
        kind == VisibleStripKind.MESSAGE || kind == VisibleStripKind.EARLIER_MESSAGES

    private fun StripSpec.isCallKind(): Boolean = kind == VisibleStripKind.MISSED_CALL

    /** The view of [spec]; [previous] is the shown view of the same thread, whose open panel carries over. */
    private fun buildViewLocked(spec: StripSpec, id: Long, previous: StripView?): StripView {
        val hasMute = spec.kind == VisibleStripKind.MESSAGE && spec.onMute != null
        val mutePanel = previous?.mutePanel?.takeIf { hasMute }
        var countdownMs = spec.countdownSeconds * MILLIS_PER_SECOND
        if (mutePanel != null && countdownMs > 0L) {
            countdownMs = countdownMs.coerceAtLeast(STRIP_PANEL_MIN_COUNTDOWN_MS)
        }
        val hasPlay = spec.kind != VisibleStripKind.MISSED_CALL && spec.canPlay && spec.onPlay != null
        val hasCallBack = spec.kind == VisibleStripKind.MISSED_CALL && spec.canCallBack && spec.onCallBack != null
        return StripView(
            kind = spec.kind,
            sender = spec.sender,
            app = spec.app,
            count = spec.count,
            extra = extra,
            time = spec.time,
            hasPlay = hasPlay,
            playEnabled = hasPlay && !gate.isPlayDisabled(),
            hasCallBack = hasCallBack,
            countdown = countdownOf(countdownMs),
            presentationId = id,
            startedAtMs = clock(),
            icon = spec.icon,
            hasMute = hasMute,
            mutePanel = mutePanel,
            text = if (mutePanel != null) previous.text else spec.messageText,
        )
    }

    /** A full, unpaused countdown of [totalMs]; 0 means none. */
    private fun countdownOf(totalMs: Long): CardCountdown =
        CardCountdown(totalMs = totalMs, remainingMs = totalMs, paused = false, counting = totalMs > 0L)

    private fun armRefreshLocked(id: Long) {
        refreshTimer?.cancel()
        refreshTimer = scheduler.schedule(STRIP_REFRESH_MS) { onRefreshTick(id) }
    }

    /** Re-checks the Play hold of the attached strip; pushes a new view only when it changed. */
    private fun onRefreshTick(id: Long) {
        synchronized(lock) {
            val current = shown ?: return
            if (current.view.presentationId != id || !current.attached) return
            refreshLocked(current)?.let(::pushViewLocked)
            armRefreshLocked(id)
        }
    }

    /** Applies the current Play hold to [current]'s view; returns the new view when it changed. */
    private fun refreshLocked(current: ShownStrip): StripView? {
        val previous = current.view
        val playEnabled = previous.hasPlay && !gate.isPlayDisabled()
        if (playEnabled == previous.playEnabled) return null
        val next = previous.copy(playEnabled = playEnabled)
        current.view = next
        return next
    }

    private fun onExpired(id: Long) {
        var expired: StripSpec? = null
        synchronized(lock) {
            val current = shown ?: return
            if (current.view.presentationId != id) return
            expired = current.spec
            hideLocked()
        }
        expired?.let { spec -> spec.onExpire?.let { action -> runHandler("strip expire handler", action) } }
    }

    /** Clears the shown strip, its timers and the screen entry; the "+N" count resets. */
    private fun hideLocked() {
        clearShownLocked()
        extra = 0
    }

    /** Drops the shown strip and its timers, clears the screen entry and enqueues the window hide. */
    private fun clearShownLocked() {
        shown = null
        cancelShownTimersLocked()
        StripSurfaces.publish(null)
        host.dispatch(Runnable { host.hide() })
    }

    private fun armWaitTimersLocked() {
        cancelWaitTimersLocked()
        retryTimer = scheduler.schedule(STRIP_WAIT_RETRY_MS) { onWaitTick() }
        deadlineTimer = scheduler.schedule(STRIP_MAX_WAIT_MS) { onWaitTick() }
    }

    /** Re-checks the dialogue hold of a queued notification and shows it once free or at the 30 s cap. */
    private fun onWaitTick() {
        synchronized(lock) {
            val waiting = queued ?: return
            if (clock() - waiting.sinceMs < STRIP_MAX_WAIT_MS && gate.isWaitingForDialogue()) {
                retryTimer = scheduler.schedule(STRIP_WAIT_RETRY_MS) { onWaitTick() }
                return
            }
            presentLocked(waiting.spec)
        }
    }

    private fun cancelWaitTimersLocked() {
        retryTimer?.cancel()
        retryTimer = null
        deadlineTimer?.cancel()
        deadlineTimer = null
    }

    private fun cancelShownTimersLocked() {
        expiryTimer?.cancel()
        expiryTimer = null
        refreshTimer?.cancel()
        refreshTimer = null
    }

    /**
     * The shown notification: its spec, thread key and last view pushed to the host
     * ([attached] once the window confirmed the presentation). [firstPresentationId] is the id
     * the thread took the strip with; updates of the same thread keep it.
     */
    private class ShownStrip(
        val spec: StripSpec,
        val key: String,
        var view: StripView,
        val isChimeWanted: Boolean,
        val firstPresentationId: Long,
    ) {
        var attached: Boolean = false
    }

    /** A notification waiting behind a list or confirmation card; [sinceMs] is when it started waiting. */
    private class QueuedStrip(val spec: StripSpec, val sinceMs: Long)
}

/** How long a strip waits behind a list or confirmation card before it shows anyway (Section 4.8.3). */
internal const val STRIP_MAX_WAIT_MS = 30_000L

/** How often the dialogue hold of a waiting strip is re-checked (Section 4.8.3: every 500 ms). */
internal const val STRIP_WAIT_RETRY_MS = 500L

/** How often the Play hold is re-checked while the strip is shown. */
internal const val STRIP_REFRESH_MS = 500L

/** Least time left on a running countdown once the mute panel opens. */
internal const val STRIP_PANEL_MIN_COUNTDOWN_MS = 15_000L

private const val TAG = "NotificationStrip"
private const val MILLIS_PER_SECOND = 1_000L
private const val GROUP_CHIME_MIN_INTERVAL_MS = 60_000L

/** Runs a spec handler or the chime, logging a failure instead of letting it break the strip. */
private fun runHandler(what: String, action: () -> Unit) {
    runCatching(action).onFailure { error -> Log.w(TAG, "$what failed", error) }
}

/** Production strip timer over the main looper; cancelling removes the pending callback. */
private class MainThreadScheduler : StageScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun schedule(delayMs: Long, task: () -> Unit): StageTimer {
        val runnable = Runnable { runHandler("strip timer", task) }
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return StageTimer { handler.removeCallbacks(runnable) }
    }
}
