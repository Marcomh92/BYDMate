package com.bydmate.app.agent.choice

/**
 * Monotonic clock shared by the choice session and the selection bridge.
 *
 * Injected rather than calling the platform clock so tests can advance time deterministically
 * instead of relying on Robolectric's scheduler, and so both TTLs are measured in the same time
 * domain — a monotonic value on one side and wall-clock millis on the other would make a stale
 * pick immortal.
 */
fun interface ChoiceClock {
    fun nowMs(): Long
}
