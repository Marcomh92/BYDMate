package com.bydmate.app.data.automation.triggers

/**
 * Shared threshold trigger rules (Section 4.5.3): the battery-below and odometer edges, with
 * their re-arm rule. Each detector keeps the armed flag of its reminder in the database and
 * feeds the persisted value in; the returned [Edge] carries the fire decision and the next flag.
 */
object ThresholdDetector {
    /** Battery re-arms only when the state of charge is above the threshold plus this many percent. */
    const val REARM_HYSTERESIS_PERCENT: Int = 3

    /** Result of one threshold check: whether it fires now and the armed flag to persist. */
    data class Edge(val fires: Boolean, val armed: Boolean)

    /**
     * Battery-below edge: fires when [armed] and the car is on and [socPercent] is below
     * [thresholdPercent]; after firing it disarms and re-arms once the state of charge is above
     * `thresholdPercent + 3`.
     */
    fun batteryStep(
        socPercent: Int,
        thresholdPercent: Int,
        armed: Boolean,
        carOn: Boolean,
    ): Edge {
        var nextArmed = armed
        if (!nextArmed && socPercent > thresholdPercent + REARM_HYSTERESIS_PERCENT) nextArmed = true
        val fires = nextArmed && carOn && socPercent < thresholdPercent
        if (fires) nextArmed = false
        return Edge(fires, nextArmed)
    }

    /**
     * Odometer edge: fires when [armed] and [odometerKm] is at or above [thresholdKm]; after
     * firing it disarms and re-arms only when the odometer reads below the threshold again.
     */
    fun odometerStep(odometerKm: Double, thresholdKm: Int, armed: Boolean): Edge {
        var nextArmed = armed
        if (!nextArmed && odometerKm < thresholdKm) nextArmed = true
        val fires = nextArmed && odometerKm >= thresholdKm
        if (fires) nextArmed = false
        return Edge(fires, nextArmed)
    }
}
