package com.bydmate.app.assistant.core

/**
 * Process-wide registry of visible system confirmation surfaces shown outside the Stage card
 * window (the automation-rule confirmation overlay in `ConfirmOverlayManager`)
 * (Sections 4.9, 4.17). The sensitive-action gate refuses sensitive actions while any entry
 * is registered, so an overlay confirmation keeps the surface visible to the engine.
 *
 * `ConfirmOverlayManager` registers one entry per accepted confirmation from acceptance until
 * its terminal outcome (confirm, cancel, timeout, show failure or queued permission loss). While
 * any entry is registered:
 * - [ScreenState] reports a visible [VisibleCardKind.CONFIRMATION] card with the surface's title,
 *   which keeps the conversation alive ([ScreenState.isIdleExpirySuspended]): the placeholder
 *   binding and the Stage-backed implementation (`Stage.visibleCard()`) both consult this
 *   registry, with the system confirmation taking precedence over an own Stage card;
 * - `SensitiveActionGate` refuses sensitive actions with
 *   `GateDenyReason.CONFIRMATION_VISIBLE`, so no new sensitive action runs under the pending
 *   confirmation.
 *
 * The visible card's id is the reserved non-harness `confirm-overlay#<n>` namespace passed by
 * `ConfirmOverlayManager` (never a harness `k<n>`): card tools (`close_card`, list picks) cannot
 * address or close it; the overlay's own confirm/cancel/timeout dismisses it, and events/context
 * refer to it by kind `confirmation` and its title.
 *
 * The registry is an object because `ConfirmOverlayManager` is a singleton object as well; the
 * Stage-backed [ScreenState] (P2-U4/P4-U2) and the gate consult the same process. Thread-safe:
 * registration happens on the caller thread, release on the main looper. Every terminal path of
 * the overlay releases its registration, including a failed render.
 */
object SystemConfirmationSurfaces {
    /** One held entry; [release] removes exactly that entry and is idempotent. */
    class Registration internal constructor(private val id: Long) {
        /** Removes the registered surface; a repeated call does nothing. */
        fun release() {
            synchronized(lock) { active.remove(id) }
        }
    }

    private class Surface(val surfaceId: String, val title: String)

    private val lock = Any()
    private val active = LinkedHashMap<Long, Surface>()
    private var nextId = 0L

    /**
     * Registers a visible confirmation surface and returns its registration handle; the caller
     * releases the handle on the confirmation's terminal outcome. [surfaceId] is the visible card
     * id and [title] its heading (for example the automation rule name).
     */
    fun register(surfaceId: String, title: String): Registration = synchronized(lock) {
        val id = ++nextId
        active[id] = Surface(surfaceId, title)
        Registration(id)
    }

    /** True while at least one system confirmation surface is accepted or visible. */
    fun isVisible(): Boolean = synchronized(lock) { active.isNotEmpty() }

    /**
     * The visible confirmation as a [VisibleCard], or null when none is registered; the first
     * accepted confirmation (oldest queued or visible) is reported.
     */
    fun visibleCard(): VisibleCard? = synchronized(lock) {
        val surface = active.values.firstOrNull() ?: return null
        VisibleCard(
            id = surface.surfaceId,
            kind = VisibleCardKind.CONFIRMATION,
            title = surface.title.takeIf { it.isNotBlank() },
        )
    }

    /** Drops every registration; tests call this between cases so no state leaks. */
    internal fun clearForTest() {
        synchronized(lock) { active.clear() }
    }
}
