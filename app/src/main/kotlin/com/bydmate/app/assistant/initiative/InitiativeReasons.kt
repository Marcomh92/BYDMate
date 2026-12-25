package com.bydmate.app.assistant.initiative

/**
 * Why the engine holds an initiative back right now (Sections 4.8.3, 4.8.4; D-2, D-3).
 * [wire] is the content-free reason string recorded in [InitiativeDiagnostics].
 */
sealed class HoldReason(val wire: String) {
    /** A voice session is active, or ended less than 2 s ago. */
    data object VoiceSession : HoldReason("voice_session")

    /** A call is ringing or active, or ended less than 3 s ago. */
    data object Call : HoldReason("call")

    /** A navigation prompt is playing or within its 1 s tail, inside the 20 s cap (D-2). */
    data object NavigationGuidance : HoldReason("navigation_guidance")

    /** A maneuver closer than 200 m ahead (P2 only). */
    data object Maneuver : HoldReason("maneuver")

    /** The gear is reverse. */
    data object ReverseGear : HoldReason("reverse")

    /** A list or confirmation card is visible, inside its 30 s cap. */
    data object ListOrConfirmation : HoldReason("list_or_confirmation")

    /** The car is off or powering off. */
    data object CarOff : HoldReason("car_off")

    /** A failed delivery is in its retry cooldown. */
    data object DeliveryBackoff : HoldReason("delivery_backoff")

    /** A failed P1 delivery is paused until the next start edge. */
    data object DeliveryFailed : HoldReason("delivery_failed")

    /** A caller-set [Initiative.deferUntilElapsedMs] is still in the future. */
    data object Deferred : HoldReason("deferred")

    /** P2 inside the proactive gap after the last spoken P2 item (D-3: defer, never drop). */
    data object Gap : HoldReason("rate_limited")
}

/** Content-free drop reason strings recorded in [InitiativeDiagnostics]. */
object DropReason {
    const val EXPIRED = "expired"
    const val SETTING_OFF = "setting_off"
    const val BE_QUIET = "be_quiet"
    const val OPEN_QUESTION = "open_question"
    const val DUPLICATE = "duplicate"
    const val MAX_PER_DRIVE = "max_per_drive"
    const val FAILED = "failed"
    const val REPLACED = "replaced"
    const val STALE = "stale"
    const val CANCELLED = "cancelled"
    const val CAR_OFF = "car_off"
    const val IGNITION_OFF = "ignition_off"
    const val ARRIVED = "arrived"
}
