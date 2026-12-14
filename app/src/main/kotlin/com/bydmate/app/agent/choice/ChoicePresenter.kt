package com.bydmate.app.agent.choice

/**
 * Renders a [ChoiceSession] as an on-screen, touchable list and tears it down again.
 *
 * The port exists so the session logic is JVM-testable without a window: the production
 * implementation lives in `ui/overlay/ChoiceOverlayManager`, tests use a fake that records calls.
 * Implementations must tolerate [hide] for a session that is no longer showing (a newer session
 * replaced it) and must never throw when draw-over-apps permission was revoked mid-session.
 */
interface ChoicePresenter {
    /** True when a list can actually be drawn right now. */
    fun isAvailable(): Boolean

    /**
     * Shows [session], replacing any list currently on screen.
     *
     * @return true only when the list is actually attached. Implementations must report a failed
     *   attach as false: the model is told "the options are on screen, do not read them out", so an
     *   optimistic true leaves the driver with a question they cannot see an answer to.
     */
    fun show(session: ChoiceSession): Boolean

    /** Hides the list only if [choiceId] is the session currently on screen. */
    fun hide(choiceId: String)
}
