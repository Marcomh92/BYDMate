package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.SystemConfirmationSurfaces
import com.bydmate.app.assistant.core.VisibleStrip

/**
 * Dialogue holds the notification strip consults (Sections 4.6.3, 4.12).
 *
 * The Stage exposes one through [Stage.stripGate]; the strip (`ui/assistant/strip/Notifier`) asks
 * it when a notification arrives, when the strip appears, and while it is shown. The strip
 * never reads Stage internals and never edits the card, so the v2 Stage timeline stays
 * untouched; only these three questions cross the boundary.
 */
interface StripGate {
    /**
     * True while a list or confirmation card is on screen (a Stage card, a pending candidate about
     * to attach, or a system confirmation surface): a notification waits behind it, at most 30
     * seconds (Section 4.8.3 hold rules), and takes any already-shown strip down into that queue.
     */
    fun isWaitingForDialogue(): Boolean

    /**
     * True while the assistant speaks or a call is active (being announced, dialled or active):
     * the strip chime is held (Section 4.6.3).
     */
    fun isChimeHeld(): Boolean

    /** True while the strip's Play action is unavailable: a call is active or TTS is off (Section 4.6.3). */
    fun isPlayDisabled(): Boolean

    companion object {
        /** Open gate: no dialogue, no speech, no call, TTS on — used by tests and previews. */
        val Open: StripGate = object : StripGate {
            override fun isWaitingForDialogue(): Boolean = false
            override fun isChimeHeld(): Boolean = false
            override fun isPlayDisabled(): Boolean = false
        }
    }
}

/**
 * Process-wide hand-off of the notification strip on screen from the strip window
 * (`ui/assistant/strip/Notifier`) to the Stage's [com.bydmate.app.assistant.core.ScreenState]
 * (Section 4.10 item 10). Mirrors [SystemConfirmationSurfaces]: one strip at a time, one writer
 * (`Notifier` publishes once the window attached and clears on hide), any thread reads
 * [visibleStrip]. Never exposed through `visibleCard()`, so strip content cannot flow into
 * compaction digests or the session transcript (AV-16, Section 4.10 items 16 and 18).
 */
object StripSurfaces {
    @Volatile
    private var shown: VisibleStrip? = null

    /** Publishes the strip currently on screen, or null when no strip is shown. */
    fun publish(strip: VisibleStrip?) {
        shown = strip
    }

    /** The strip currently on screen, or null. */
    fun visibleStrip(): VisibleStrip? = shown

    /** Clears the entry between tests. */
    internal fun clearForTest() {
        shown = null
    }
}

/**
 * Process-wide call-state signal for the notification strip (Sections 4.6.3, 4.7.4): the call
 * state port publishes whether a call is ringing or active, and [Stage] reads it by default
 * through its `callActive` seam, so the strip chime is held and Play is disabled during calls
 * without every strip unit having to thread the signal through the Stage constructor.
 *
 * `CallControlService` is the production publisher: it forwards the call-state port's `busy`
 * reading (`calls.state` push, `TelecomManager.isInCall` and the AudioManager fallback,
 * `AudioManager` ringtone/in-call mode) on every state change. The Stage also holds the chime and
 * disables Play while it announces or dials a call itself (`pendingCall`).
 */
object StripCallSignals {
    @Volatile
    private var active = false

    /** Publishes whether a call is ringing or active. */
    fun publishCallActive(active: Boolean) {
        this.active = active
    }

    /** True while a call is ringing or active. */
    fun isCallActive(): Boolean = active

    /** Resets the signal between tests. */
    internal fun clearForTest() {
        active = false
    }
}
