package com.bydmate.app.assistant.signals

/**
 * Car power as the signal layer and the phone link observe it (D-10, V3 Section 4.8.6): on, off,
 * or not yet known from the car.
 *
 * [UNKNOWN] never blocks the link or pairing and never counts as off; callers fall back to the
 * same motion evidence the tracker uses (D-10). The three-state flow itself is owned by W-08.
 */
enum class PowerState {
    /** The car is powered. */
    ON,

    /** The car is off. */
    OFF,

    /** No usable power sample yet. */
    UNKNOWN,
}
