package com.bydmate.app.assistant.initiative

/**
 * Inputs the initiative engine samples every tick for the hold rules of Section 4.8.3.
 * The production wiring reads the voice session, [com.bydmate.app.assistant.signals.CallStatePort],
 * [com.bydmate.app.assistant.signals.AudioActivityPort] (prompt playback only, D-2), the
 * navigation maneuver distance and the visible card screen state; tests pass a fixed value or
 * mutate a lambda.
 */
data class InitiativeHoldInputs(
    /** Listening, thinking or speaking in a voice session. */
    val voiceSessionActive: Boolean = false,
    /** A call is ringing or active. */
    val callActive: Boolean = false,
    /**
     * Raw navigation guidance prompt playback right now (D-2): true only while a prompt is
     * playing, with no tail pre-applied. The engine owns the 1 s tail from the last sample
     * where this was true, on its own clock, inside the universal 20 s cap.
     * False when the car cannot detect prompt playback, which gives no navigation hold at all.
     */
    val navigationPromptPlaying: Boolean = false,
    /** Distance in metres to the next maneuver, or null when not available. */
    val maneuverDistanceMeters: Int? = null,
    /** True while the gear is reverse. */
    val reverseGear: Boolean = false,
    /** A list or confirmation card is visible. */
    val listOrConfirmationVisible: Boolean = false,
    /** The car reports power off but is still inside the `powered` off hold. */
    val poweringOff: Boolean = false,
)
