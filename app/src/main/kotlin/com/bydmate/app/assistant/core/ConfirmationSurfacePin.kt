package com.bydmate.app.assistant.core

/**
 * Session pin a caller may attach to a system confirmation surface shown through
 * `ConfirmOverlayManager.showLeased`. A caller that shows its own confirmation passes no pin (the
 * automation-rule `show` path does): the overlay registers itself in [SystemConfirmationSurfaces]
 * while it is accepted or visible. [allowsAcquire] is false for a caller that must not open a
 * surface (an automation-origin call); `showLeased` then refuses it without showing, registering
 * or acquiring anything. [acquire] holds the surface under the given surface id and returns the
 * handle that ends that hold; acquiring an id again replaces the previous hold.
 *
 * No production caller passes a pin today: the assistant confirms sensitive actions on its own
 * Stage card through `SensitiveActionGate`, which denies automation-origin calls with
 * `not_in_automation` before any surface, so the overlay serves automation-rule confirmations.
 */
interface ConfirmationSurfacePin {
    /** False for a caller that must not open a surface (an automation-origin call). */
    fun allowsAcquire(): Boolean

    /** Registers a hold on [surfaceId] and returns its release handle. */
    fun acquire(surfaceId: String): ConfirmationSurfacePinToken
}

/** Release handle returned by [ConfirmationSurfacePin.acquire]; [release] is idempotent. */
fun interface ConfirmationSurfacePinToken {
    /** Ends the hold this token belongs to. */
    fun release()
}
