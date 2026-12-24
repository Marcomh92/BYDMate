package com.bydmate.app.data.automation.triggers

import com.bydmate.app.data.automation.PlaceGeometry

/**
 * Shared arrival trigger algorithm (Section 4.5.4). Pure rules plus the per-reminder distance
 * history:
 *
 * - armed at creation when the distance is more than `R + 150 m`;
 * - otherwise armed once the distance has exceeded `max(R + 150 m, 600 m)`, so a reminder created
 *   within R never fires before the car has left;
 * - fires when armed, the distance is at most R, GPS accuracy is at most 100 m, and the distance
 *   fell by at least 50 m over the last 30 s or the speed is below 20 km/h;
 * - route-aware firing when the active assistant-started route ends within 300 m of the place
 *   and the remaining route distance is at most R.
 */
object ApproachDetector {
    /** Margin above R used for the creation-time arming test. */
    const val ARM_MARGIN_M: Double = 150.0

    /** Minimum re-arm distance when the car starts outside the arrival radius. */
    const val RE_ARM_MIN_M: Double = 600.0

    /** Maximum horizontal GPS accuracy in metres for a firing fix. */
    const val MAX_ACCURACY_M: Float = 100f

    /** Distance that must have fallen within the fall window. */
    const val FALL_METERS: Double = 50.0

    /** Window of the distance-fall test. */
    const val FALL_WINDOW_MS: Long = 30_000L

    /** Speed below which the car counts as slow enough to fire without a distance fall. */
    const val SLOW_SPEED_KMH: Double = 20.0

    /** The active route must end within this distance of the place for route-aware firing. */
    const val ROUTE_DESTINATION_RADIUS_M: Double = 300.0

    /** One recorded distance sample of an approach. */
    data class Sample(val atMs: Long, val distanceM: Double)

    /** True when a reminder created at [distanceM] from the place starts armed. */
    fun initialArmed(distanceM: Double, radiusM: Int): Boolean =
        distanceM > radiusM.toDouble() + ARM_MARGIN_M

    /** The distance that re-arms an unarmed reminder that was created within R. */
    fun reArmDistanceM(radiusM: Int): Double =
        maxOf(radiusM.toDouble() + ARM_MARGIN_M, RE_ARM_MIN_M)

    /** True when an unarmed reminder should become armed at [distanceM]. */
    fun shouldArm(distanceM: Double, radiusM: Int): Boolean =
        distanceM > reArmDistanceM(radiusM)

    /**
     * True when a fix with [accuracyMeters] may fire: at most 100 m. A fix that reports no
     * accuracy (null) is accepted, because the platform gave nothing to reject it on.
     */
    fun isAccurate(accuracyMeters: Float?): Boolean =
        accuracyMeters == null || accuracyMeters <= MAX_ACCURACY_M

    /**
     * True when an earlier [samples] entry from the last 30 s shows the distance was at least
     * 50 m larger than [distanceM] now.
     */
    fun distanceFell(distanceM: Double, samples: List<Sample>, nowMs: Long): Boolean =
        samples.any { sample ->
            val age = nowMs - sample.atMs
            age in 0..FALL_WINDOW_MS && sample.distanceM - distanceM >= FALL_METERS
        }

    /** One fix evaluated against an arrival reminder (Section 4.5.4). */
    data class Fix(
        val distanceM: Double,
        val radiusM: Int,
        val accuracyMeters: Float?,
        val distanceFell: Boolean,
        val speedKmh: Double?,
    )

    /**
     * True when an approach fires on this tick: armed, within the radius, an accurate fix, and
     * either the distance fell by 50 m over the last 30 s or the speed is below 20 km/h.
     */
    fun shouldFire(armed: Boolean, fix: Fix): Boolean {
        if (!armed || fix.distanceM > fix.radiusM) return false
        if (!isAccurate(fix.accuracyMeters)) return false
        return fix.distanceFell || (fix.speedKmh != null && fix.speedKmh < SLOW_SPEED_KMH)
    }

    /** True when the route end point lies within 300 m of the place. */
    fun routeEndsNear(
        routeEndLat: Double?,
        routeEndLon: Double?,
        placeLat: Double,
        placeLon: Double,
    ): Boolean {
        if (routeEndLat == null || routeEndLon == null) return false
        return PlaceGeometry.distanceMeters(routeEndLat, routeEndLon, placeLat, placeLon) <=
            ROUTE_DESTINATION_RADIUS_M
    }

    /** Inputs of a route-aware arrival check (Section 4.5.4). */
    data class RouteCheck(
        val guidanceActive: Boolean,
        val remainingRouteMeters: Int,
        val routeEndLat: Double?,
        val routeEndLon: Double?,
        val placeLat: Double,
        val placeLon: Double,
        val radiusM: Int,
    )

    /**
     * Route-aware firing: the guidance is active, the remaining route distance is at most the
     * radius, and the route ends within 300 m of the place. A zero or unknown remaining distance
     * never fires.
     */
    fun routeAwareFire(check: RouteCheck): Boolean {
        if (!check.guidanceActive) return false
        if (check.remainingRouteMeters <= 0 || check.remainingRouteMeters > check.radiusM) return false
        return routeEndsNear(check.routeEndLat, check.routeEndLon, check.placeLat, check.placeLon)
    }

    /**
     * Bounded per-reminder distance history for the 30 s fall test; one instance serves every
     * active arrival reminder, so the cost is proportional to the active reminders.
     */
    class History(private val windowMs: Long = FALL_WINDOW_MS + 5_000L) {
        private val samples = LinkedHashMap<Long, ArrayDeque<Sample>>()

        /** Records the newest distance of [rowId] at [nowMs] and drops samples older than the window. */
        @Synchronized
        fun observe(rowId: Long, nowMs: Long, distanceM: Double) {
            val deque = samples.getOrPut(rowId) { ArrayDeque() }
            deque.addLast(Sample(nowMs, distanceM))
            while (deque.isNotEmpty() && nowMs - deque.first().atMs > windowMs) deque.removeFirst()
        }

        /** True when the recorded samples of [rowId] show a fall of 50 m against [distanceM] at [nowMs]. */
        @Synchronized
        fun fell(rowId: Long, nowMs: Long, distanceM: Double): Boolean {
            val deque = samples[rowId] ?: return false
            return distanceFell(distanceM, deque.toList(), nowMs)
        }

        /** Forgets the history of [rowId]. */
        @Synchronized
        fun drop(rowId: Long) {
            samples.remove(rowId)
        }

        /** Drops every row id not in [keep]; called after each evaluation pass. */
        @Synchronized
        fun retain(keep: Set<Long>) {
            samples.keys.retainAll(keep)
        }

        /** Clears every history entry. */
        @Synchronized
        fun clear() {
            samples.clear()
        }
    }
}
