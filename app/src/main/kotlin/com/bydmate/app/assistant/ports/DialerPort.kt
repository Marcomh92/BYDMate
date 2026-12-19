package com.bydmate.app.assistant.ports

/** Outcome of handing a verified phone number to the device dialer (Section 4.9). */
sealed interface DialOutcome {
    /** The call was placed directly. */
    data object CallPlaced : DialOutcome

    /** The dial screen opened without placing the call (no call permission). */
    data object DialOpened : DialOutcome

    /** The phone permission needed to place a call was denied. */
    data object PermissionDenied : DialOutcome

    /** The dialer could not be opened or the call could not be placed. */
    data object Failed : DialOutcome
}

/**
 * Result of checking whether a verified number can be called now, without dialing (Section 4.9).
 *
 * The `call` tool runs this preflight so `permission_denied` and `call_failed` keep the turn
 * alive and an allowed call can return `calling` or `dial_opened` before the harness announces
 * and places it.
 */
sealed interface DialPreflight {
    /** The app holds call permission; the harness can place the call directly after the announcement. */
    data object DirectCall : DialPreflight

    /** The app cannot place calls directly; the harness opens the dial screen after the announcement. */
    data object DialScreenOnly : DialPreflight

    /** The phone permission needed to place a call is denied; the call must not be attempted. */
    data object PermissionDenied : DialPreflight

    /** The dialer is unavailable or the number is not dialable. */
    data object Failed : DialPreflight
}

/**
 * Places calls on the connected phone through the existing call starters (P3-U3).
 *
 * The `call` tool never dials: it runs [preflight] and, when the sensitive-action gate allows
 * the call, returns `calling` or `dial_opened` with a `DialRequest` on the turn's capability
 * scope. The harness speaks the announcement and then calls [dial] (Section 4.9); the number is
 * always a verified entity number, never a model-supplied one (AV-04).
 */
interface DialerPort {
    /** Checks dialability of [number] without dialing, so the tool can report `permission_denied` or `call_failed`. */
    suspend fun preflight(number: String): DialPreflight

    /**
     * Places the call, or opens the dial screen when call permission is missing, and returns what
     * happened. Called by the harness after the announcement; a failure is reported as an event.
     */
    suspend fun dial(number: String): DialOutcome
}
