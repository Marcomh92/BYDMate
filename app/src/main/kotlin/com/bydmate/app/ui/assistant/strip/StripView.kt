package com.bydmate.app.ui.assistant.strip

import androidx.compose.ui.graphics.ImageBitmap
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.stage.CardCountdown

/**
 * What the strip window renders for the current notification. Internal to the strip package:
 * later units build a [StripSpec] and never see this.
 *
 * @property kind Which strip template is shown (`message`, `earlier messages`, `missed call`).
 * @property sender Sanitized sender name or number; empty when the producer gave none (the
 *   labels then show the localized fallback).
 * @property app App label, or null.
 * @property icon Optional app icon bitmap supplied by the producer; null renders text only.
 * @property count Messages the entry stands for.
 * @property extra Other-thread notifications absorbed by the "+N" badge (0 shows no badge).
 * @property time Displayed clock time, or null.
 * @property hasPlay True when the kind offers a Play action.
 * @property playEnabled False while Play is disabled (a call is active or TTS is off).
 * @property hasCallBack True when the kind offers a Call back action.
 * @property countdown Countdown of the close ring; [CardCountdown.counting] is false without a
 *   countdown. [CardCountdown.remainingMs] is the remaining time when the view was built (the
 *   presentation starts at full count): the ring drains it against [startedAtMs].
 * @property presentationId Increments whenever a new notification (re)appears; keys the ring ticker.
 * @property startedAtMs Monotonic time the countdown started (`SystemClock.elapsedRealtime` in
 *   production), at the presentation or when the mute panel extended it; anchors the ring phase
 *   and the countdown so a late window attach cannot delay it.
 * @property hasMute True when the strip offers the mute control.
 * @property mutePanel The side chosen on the open mute panel; null while the panel is closed.
 * @property text Message text drawn under the sender, or null. It is held while the panel is
 *   open, so a newer message cannot move the panel's targets.
 */
internal data class StripView(
    val kind: VisibleStripKind,
    val sender: String,
    val app: String?,
    val count: Int,
    val extra: Int,
    val time: String?,
    val hasPlay: Boolean,
    val playEnabled: Boolean,
    val hasCallBack: Boolean,
    val countdown: CardCountdown,
    val presentationId: Long,
    val startedAtMs: Long,
    val icon: ImageBitmap? = null,
    val hasMute: Boolean = false,
    val mutePanel: MuteScope? = null,
    val text: StripText? = null,
) {
    /** True when the shown action (Play or Call back) accepts a tap. */
    val actionEnabled: Boolean get() = hasCallBack || playEnabled
}

/** Tap listener the strip window reports button presses to; implemented by [Notifier]. */
internal interface StripTapListener {
    /** Play was tapped on a message or earlier-messages strip. */
    fun onPlayTapped()

    /** Call back was tapped on a missed-call strip. */
    fun onCallBackTapped()

    /** ✕ (or the close ring) was tapped. */
    fun onCloseTapped()

    // The mute taps name the presentationId they were drawn for, so that a tap on a notification
    // that was replaced meanwhile is ignored.

    /** A mute was chosen: the split button's main part or a duration tile. */
    fun onMuteTapped(presentationId: Long, scope: MuteScope, duration: MuteDuration)

    /** The split button's arrow was tapped: opens or closes the mute panel. */
    fun onMutePanelTapped(presentationId: Long)

    /** A side of the panel's who switch was tapped. */
    fun onMuteScopeTapped(presentationId: Long, scope: MuteScope)
}

/**
 * Window seam of the strip: [NotificationStripWindow] in production, a recording fake in tests.
 * [Notifier] enqueues every operation through [dispatch] while holding its lock, so the ops run
 * in the same order as the state transitions regardless of the calling thread.
 */
internal interface StripHost {
    /** Receives taps while the strip is shown; read at tap time, so it may be set after the host is built. */
    var listener: StripTapListener?

    /**
     * Runs [action] on the host's ordered main-thread queue. [NotificationStripWindow] always
     * posts to the main looper; fakes run the action inline.
     */
    fun dispatch(action: Runnable)

    /**
     * Shows [view], or updates the shown strip in place (a new [StripView.presentationId]
     * restarts the ring), and calls [onResult] once on the main thread with true when the window
     * is attached and drawn, or false when it cannot be shown (overlay permission missing or the
     * window could not be attached).
     */
    fun show(view: StripView, onResult: (Boolean) -> Unit)

    /** Hides and releases the strip window. */
    fun hide()
}
