package com.bydmate.app.assistant.initiative

/**
 * Inputs the initiative engine samples every tick for the hold rules of Section 4.8.3.
 * The production wiring reads the voice session, [com.bydmate.app.assistant.signals.CallStatePort],
 * [com.bydmate.app.assistant.signals.AudioActivityPort], the navigation holder and the visible
 * card screen state; tests pass a fixed value or mutate a lambda.
 */
data class InitiativeHoldInputs(
    /** Listening, thinking or speaking in a voice session. */
    val voiceSessionActive: Boolean = false,
    /** A call is ringing or active. */
    val callActive: Boolean = false,
    /** Navigation guidance audio is playing. */
    val navigationGuidancePlaying: Boolean = false,
    /** Distance in metres to the next maneuver, or null when not available. */
    val maneuverDistanceMeters: Int? = null,
    /** True while the gear is reverse. */
    val reverseGear: Boolean = false,
    /** A list or confirmation card is visible. */
    val listOrConfirmationVisible: Boolean = false,
    /**
     * True while a navigation guidance prompt is playing right now, without the route-wide
     * navigator-active fallback. Read only after the navigation hold cap (Section 4.5.6).
     */
    val navigationPromptPlaying: Boolean = false,
)
