package com.bydmate.app.data.automation.triggers

/**
 * Shared leave trigger rules (Section 4.5.3): a `leave` reminder fires when the car starts
 * within the place's radius (at least 150 m), or moves beyond the leaving distance
 * (`reminders_leave_m`, default 200 m) after being inside.
 */
object LeaveDetector {
    /** The leave radius is never smaller than this, so a start near the place still qualifies. */
    const val MIN_RADIUS_M: Int = 150

    /** The effective leave radius for a configured [radiusM] (or the settings default when null). */
    fun effectiveRadiusM(radiusM: Int?): Int = maxOf(radiusM ?: 0, MIN_RADIUS_M)

    /** True when [distanceM] is inside the place radius. */
    fun isInside(distanceM: Double, radiusM: Int): Boolean = distanceM <= radiusM

    /** True when [distanceM] has moved beyond the place radius. */
    fun movedBeyond(distanceM: Double, radiusM: Int): Boolean = distanceM > radiusM
}
