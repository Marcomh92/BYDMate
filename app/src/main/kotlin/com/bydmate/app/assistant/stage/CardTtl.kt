package com.bydmate.app.assistant.stage

/**
 * Countdown of one visible card's "Card time" (Section 4.10).
 *
 * The ring stays full until [startCounting]: the anchor message's audio end, or the show time for
 * a TURN_END anchor, TTS off, a typed turn or the stall fallback. [setPaused] holds the remaining
 * time and resumes from it; [heldByDriver] and [heldByViewer] are this card's own reasons for
 * that, so they end with the card. [onExpired] is invoked through the scheduler's thread when the
 * remaining time ran out.
 *
 * Not thread-safe: [Stage] calls it under its lock.
 */
internal class CardTtl(
    val totalMs: Long,
    private val clock: () -> Long,
    private val scheduler: StageScheduler,
    private val onExpired: (CardTtl) -> Unit,
) {
    var counting: Boolean = false
        private set
    var paused: Boolean = false
        private set

    /** The driver's pause toggle holds this card. */
    var heldByDriver: Boolean = false
        set(value) {
            field = value
            wasHeld = wasHeld || value
        }

    /** The card's image viewer is open. */
    var heldByViewer: Boolean = false
        set(value) {
            field = value
            wasHeld = wasHeld || value
        }

    /** The card was held at least once, so it may stay up longer than its Card time. */
    var wasHeld: Boolean = false
        private set

    private var pausedByDriver: Boolean = false
    private var remainingMs: Long = totalMs
    private var lastTickAtMs: Long = clock()
    private var expiry: StageTimer? = null

    /** The ring state for the card window now. */
    fun snapshot(): CardCountdown = CardCountdown(totalMs, remainingMs, paused, counting, pausedByDriver)

    /** Starts the countdown from the full [totalMs]; returns the new ring state, or null when already counting. */
    fun startCounting(): CardCountdown? {
        if (counting) return null
        counting = true
        remainingMs = totalMs
        lastTickAtMs = clock()
        if (!paused) armExpiry()
        return snapshot()
    }

    /**
     * Pauses or resumes the countdown; [byDriver] marks a pause the driver's toggle is part of.
     * Returns the new ring state, or null when neither changed.
     */
    fun setPaused(value: Boolean, byDriver: Boolean = false): CardCountdown? {
        if (paused == value && pausedByDriver == byDriver) return null
        pausedByDriver = byDriver
        if (paused == value) return snapshot()
        val now = clock()
        if (counting && value) {
            remainingMs = (remainingMs - (now - lastTickAtMs)).coerceAtLeast(0L)
        }
        paused = value
        if (!counting) return snapshot()
        if (value) {
            cancelExpiry()
        } else {
            lastTickAtMs = now
            if (remainingMs <= 0L) expire() else armExpiry()
        }
        return snapshot()
    }

    /** Stops the expiry timer: the card is gone (hidden, replaced or the session ended). */
    fun cancel() {
        cancelExpiry()
    }

    private fun armExpiry() {
        cancelExpiry()
        expiry = scheduler.schedule(remainingMs) { onExpired(this) }
    }

    private fun cancelExpiry() {
        expiry?.cancel()
        expiry = null
    }

    private fun expire() {
        cancelExpiry()
        onExpired(this)
    }
}
