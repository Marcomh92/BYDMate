package com.bydmate.app.data.automation.triggers

import com.bydmate.app.assistant.signals.ParkCause

/**
 * Shared park trigger detector (Section 4.5.3): in gear P after at least 2 minutes of driving,
 * at the first of the driver's seat belt unbuckled, ignition off, or P held for 60 s. Leaving P
 * resets the candidate, so short gear-P stops don't use the park trigger up.
 *
 * The algorithm mirrors `CarSignalsTracker`'s park branch so reminders and automation triggers
 * see the same edges. The seat-belt rule is off by default until the `seatbeltFL` encoding is
 * confirmed (P8-S2): without it the ignition-off and 60 s rules apply.
 *
 * @property beltRuleEnabled true to accept "driver's seat belt unbuckled" as a park cause.
 */
class ParkDetector(private val beltRuleEnabled: Boolean = BELT_UNBUCKLED_RULE_DEFAULT) {
    private var heldSinceMs: Long? = null
    private var parkedThisStop: Boolean = false
    private var lastGear: Int? = null

    /** True once a park cause was reported in this stop. */
    val isParkedThisStop: Boolean get() = parkedThisStop

    /**
     * Applies one signal snapshot. [seatbeltUnbuckled] is the driver's seat belt (true when the
     * belt is unbuckled, null when unknown). Returns the park cause when it first holds, else null.
     */
    @Synchronized
    fun onTick(
        gear: Int?,
        driveMillis: Long,
        carOn: Boolean,
        seatbeltUnbuckled: Boolean?,
        atWallMs: Long,
    ): ParkCause? {
        if (gear == null) return null
        lastGear = gear
        if (gear != GEAR_PARK) {
            heldSinceMs = null
            parkedThisStop = false
            return null
        }
        if (!carOn || driveMillis < MIN_PARK_DRIVE_MS || parkedThisStop) return null
        val since = heldSinceMs ?: atWallMs.also { heldSinceMs = it }
        val cause = when {
            beltRuleEnabled && seatbeltUnbuckled == true -> ParkCause.DRIVER_SEATBELT_UNBUCKLED
            atWallMs - since >= PARK_HELD_MS -> ParkCause.PARK_HELD
            else -> null
        }
        if (cause != null) parkedThisStop = true
        return cause
    }

    /**
     * Applies the ignition-off edge: returns [ParkCause.IGNITION_OFF] when the car is in gear P
     * after at least 2 minutes of driving. It is reported even when the 60 s rule already held
     * earlier in the stop; callers dedupe by their own fired/cooldown state.
     */
    @Synchronized
    fun onIgnitionOff(driveMillis: Long): ParkCause? {
        if (driveMillis < MIN_PARK_DRIVE_MS || lastGear != GEAR_PARK) return null
        parkedThisStop = true
        return ParkCause.IGNITION_OFF
    }

    /** Resets the per-stop state on a car start. */
    @Synchronized
    fun reset() {
        heldSinceMs = null
        parkedThisStop = false
        lastGear = null
    }

    companion object {
        /** Driving required before park can trigger. */
        const val MIN_PARK_DRIVE_MS: Long = 2 * 60_000L

        /** P held this long after the minimum drive counts as park. */
        const val PARK_HELD_MS: Long = 60_000L

        /** The seat-belt park rule is off until P8-S2 confirms the `seatbeltFL` encoding. */
        const val BELT_UNBUCKLED_RULE_DEFAULT: Boolean = false

        private const val GEAR_PARK = 1
    }
}
