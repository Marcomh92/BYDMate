package com.bydmate.app.agent.place

import android.location.Location
import android.os.SystemClock
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.service.TrackingService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The assistant's view of the car's current position for place lookups and travel time.
 *
 * Only a live fix from the running tracking service counts: a last-known fix restored at service
 * start can be hours old and tens of kilometres behind the car, which would produce a fake travel
 * time instead of an honest "unknown".
 */
interface CurrentLocationSource {
    /** Current live position, or null when there is no fresh GPS fix. */
    fun current(): RouteAnchor?
}

/** Reads [TrackingService.lastLocationFix] and keeps only fresh live fixes. */
@Singleton
class TrackingLocationSource @Inject constructor() : CurrentLocationSource {
    /** Test seam for the monotonic clock used to bound a live fix's age. */
    internal var elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtimeNanos() / 1_000_000L }

    override fun current(): RouteAnchor? {
        val fix = TrackingService.lastLocationFix?.takeIf { it.isLive } ?: return null
        if (fixAgeMs(fix.location) > MAX_FIX_AGE_MS) return null
        return RouteAnchor(fix.location.latitude, fix.location.longitude)
    }

    private fun fixAgeMs(location: Location): Long {
        val elapsed = location.elapsedRealtimeNanos
        if (elapsed > 0L) return elapsedRealtimeMs() - elapsed / 1_000_000L
        val wallTime = location.time
        if (wallTime > 0L) return System.currentTimeMillis() - wallTime
        return Long.MAX_VALUE
    }

    private companion object {
        // A live fix can stop updating once the car is parked; older than this is not "current".
        const val MAX_FIX_AGE_MS = 120_000L
    }
}
