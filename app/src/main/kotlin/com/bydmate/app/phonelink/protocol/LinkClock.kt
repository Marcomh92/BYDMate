package com.bydmate.app.phonelink.protocol

/**
 * Milliseconds for the protocol state machines' timers.
 *
 * Production passes a monotonic source (`System.nanoTime() / 1_000_000`); tests pass a virtual
 * clock. Values are only ever compared against other values from the same clock.
 */
fun interface LinkClock {
    /** The current reading in milliseconds. */
    fun nowMs(): Long
}
