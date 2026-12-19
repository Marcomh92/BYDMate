package com.bydmate.app.assistant.stage

/**
 * Countdown of one visible card's "Card time" (Section 4.10).
 *
 * The ring stays full until [startCounting]: the anchor message's audio end, or the show time for
 * a TURN_END anchor, TTS off, a typed turn or the stall fallback. [setPaused] holds the remaining
 * time while the driver speaks and resumes from it. [onExpired] is invoked through the scheduler's
 * thread when the remaining time ran out.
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

    private var remainingMs: Long = totalMs
    private var lastTickAtMs: Long = clock()
    private var expiry: StageTimer? = null

    /** The ring state for the card window now. */
    fun snapshot(): CardCountdown = CardCountdown(totalMs, remainingMs, paused, counting)

    /** Starts the countdown from the full [totalMs]; returns the new ring state, or null when already counting. */
    fun startCounting(): CardCountdown? {
        if (counting) return null
        counting = true
        remainingMs = totalMs
        lastTickAtMs = clock()
        if (!paused) armExpiry()
        return snapshot()
    }

    /** Pauses or resumes the countdown while the driver speaks; returns the new ring state when it changed. */
    fun setPaused(value: Boolean): CardCountdown? {
        if (paused == value) return null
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
