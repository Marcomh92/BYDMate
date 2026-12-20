package com.bydmate.app.agent.place

import android.location.Location
import android.os.SystemClock
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.service.TrackingService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maximum age of a seeded last-known position fix ([TrackingService.LocationFix.isLive] false):
 * the `getLastKnownLocation()` seed taken at service start may predate the whole drive, so it is
 * served only within this window.
 *
 * A live fix delivered by the GPS listener is accepted at any age: the listener reports only
 * after the car moved about 8 m, so a parked car keeps its last live fix without updates for as
 * long as it stands. [TrackingLocationSource] and `LocationService` both serve the car's
 * position with [isUsablePositionFix]; [usableTrackingFix] applies it to a tracking snapshot.
 */
internal const val SEEDED_FIX_MAX_AGE_MS = 120_000L

/**
 * True when a position fix may be served as the car's current position: any live fix whatever its
 * age, or a seeded last-known fix whose age [ageMs] is at most [SEEDED_FIX_MAX_AGE_MS].
 */
internal fun isUsablePositionFix(isLive: Boolean, ageMs: Long): Boolean = isLive || ageMs <= SEEDED_FIX_MAX_AGE_MS

/**
 * Age of [location] in milliseconds: from the monotonic elapsed-realtime clock when the fix
 * carries one, from the wall clock otherwise, and [Long.MAX_VALUE] when the fix has no clock at
 * all (its age is unknown, so only a live fix can still pass [isUsablePositionFix]).
 */
internal fun trackingFixAgeMs(location: Location, elapsedRealtimeMs: Long, wallClockMs: Long): Long {
    val elapsed = location.elapsedRealtimeNanos
    if (elapsed > 0L) return elapsedRealtimeMs - elapsed / 1_000_000L
    val wallTime = location.time
    if (wallTime > 0L) return wallClockMs - wallTime
    return Long.MAX_VALUE
}

/**
 * [snapshot] when it may be served as the car's current position under [isUsablePositionFix]: a
 * live GPS fix at any age, or a seeded last-known fix at most [SEEDED_FIX_MAX_AGE_MS] old;
 * otherwise null.
 */
internal fun usableTrackingFix(
    snapshot: TrackingService.LocationFix?,
    elapsedRealtimeMs: Long,
    wallClockMs: Long,
): TrackingService.LocationFix? = snapshot?.takeIf {
    isUsablePositionFix(it.isLive, trackingFixAgeMs(it.location, elapsedRealtimeMs, wallClockMs))
}

/**
 * The assistant's view of the car's current position for place lookups and travel time.
 */
interface CurrentLocationSource {
    /** Current position, or null when there is no usable GPS fix. */
    fun current(): RouteAnchor?
}

/**
 * Reads [TrackingService.lastLocationFix] and keeps the fix only when [isUsablePositionFix]
 * holds: a live GPS fix at any age (a stationary car gets no updates), or a seeded last-known
 * fix no older than [SEEDED_FIX_MAX_AGE_MS].
 */
@Singleton
class TrackingLocationSource @Inject constructor() : CurrentLocationSource {
    /** Test seam for the monotonic clock used to age a seeded fix. */
    internal var elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtimeNanos() / 1_000_000L }

    override fun current(): RouteAnchor? {
        val fix = usableTrackingFix(
            snapshot = TrackingService.lastLocationFix,
            elapsedRealtimeMs = elapsedRealtimeMs(),
            wallClockMs = System.currentTimeMillis(),
        ) ?: return null
        return RouteAnchor(fix.location.latitude, fix.location.longitude)
    }
}
