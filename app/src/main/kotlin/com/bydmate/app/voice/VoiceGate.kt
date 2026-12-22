package com.bydmate.app.voice

import com.bydmate.app.data.remote.DiParsData

/** Runtime gate for voice sessions: whether voice is enabled (master switch)
 *  and the current vehicle snapshot used to enforce dispatcher safety blocks
 *  (e.g. the >80 km/h window-open block). Injected so the voice controller, the Stage
 *  and the assistant services stay free of Context/service statics and are unit-testable. */
interface VoiceGate {
    fun isEnabled(): Boolean
    fun vehicleSnapshot(): DiParsData?

    /** Age of [vehicleSnapshot] in milliseconds, or null when unknown (no snapshot yet).
     *  Default null keeps plain fakes honest: "unknown" rather than "fresh". */
    fun snapshotAgeMs(): Long? = null

    /** The range estimate the dashboard and the widget show, km; null when there is none. */
    fun rangeKm(): Double? = null

    /** True when the user enabled spoken agent answers (Settings mirror). */
    fun ttsEnabled(): Boolean

    /**
     * Seconds the mic stays open after a statement (`assistant_follow_up_sec`); 0 closes right
     * away. The Stage opens a window of this length after an agent reply and the voice
     * controller after a done offline command. Defaults to 8 s, matching
     * `AssistantSettings.DEFAULT_FOLLOW_UP_SEC`.
     */
    fun followUpSeconds(): Int = 8

    /**
     * Milliseconds of trailing silence that ends the driver's phrase
     * (`assistant_silence_threshold_ms`). The voice controller derives its suspended-window
     * resume silence from it. Defaults to 800 ms, matching
     * `AssistantSettings.DEFAULT_SILENCE_THRESHOLD_MS`.
     */
    fun silenceThresholdMs(): Int = 800

    /** True when the session closes itself after a done command or a final agent answer; 0 s follow-up. */
    fun closeAfterCommand(): Boolean = followUpSeconds() <= 0
}
