package com.bydmate.app.assistant.services

import android.os.SystemClock
import android.util.Log
import com.bydmate.app.agent.place.SEEDED_FIX_MAX_AGE_MS
import com.bydmate.app.agent.place.trackingFixAgeMs
import com.bydmate.app.agent.place.usableTrackingFix
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.service.TrackingService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * [LocationPort] over the last known car position of [TrackingService] (Section 4.5).
 *
 * The fix comes from the background cache the tracking service keeps, never from a fresh GPS
 * request, so callers get an answer immediately. A live GPS fix is served at any age because the
 * GPS listener reports only after the car moved and a parked car keeps its last live fix; a
 * seeded last-known fix is served only within two minutes, the same rule as
 * `TrackingLocationSource` (A9/B2). The returned [GeoFix.isLive] carries the fix's liveness so a
 * caller such as `set_place{here}` can refuse a seeded position. No fix known, a rejected stale
 * seed, or a non-finite or out-of-range value is [PortFailure.NO_LOCATION]; an unreadable cache
 * is [PortFailure.FAILED]. A refused fix is logged with the gate that refused it
 * ([describeFixGate]).
 */
@Singleton
class LocationService @Inject constructor() : LocationPort {

    /** Test seam: monotonic clock used to age a seeded last-known fix. */
    internal var elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtimeNanos() / 1_000_000L }

    /** Test seam: cached fix source; defaults to the tracking fix under the live/seeded rule. */
    internal var fixProvider: () -> GeoFix? = { cachedFix() }

    @Suppress("TooGenericExceptionCaught") // a failing fix source is reported as a typed failure
    override suspend fun currentFix(): LocationOutcome {
        val fix = try {
            fixProvider()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "location source read failed: ${error.javaClass.simpleName}")
            return LocationOutcome.Failure(PortFailure.FAILED)
        }
        if (fix == null) {
            Log.i(TAG, "fix refused: ${describeFixGate(elapsedRealtimeMs())}")
            return LocationOutcome.Failure(PortFailure.NO_LOCATION)
        }
        if (!isValid(fix)) {
            Log.i(TAG, "fix refused: coordinates not finite or out of range")
            return LocationOutcome.Failure(PortFailure.NO_LOCATION)
        }
        return LocationOutcome.Fix(fix)
    }

    /** The tracking fix when it passes the live/seeded rule; null otherwise. */
    private fun cachedFix(): GeoFix? {
        val fix = usableTrackingFix(
            snapshot = TrackingService.lastLocationFix,
            elapsedRealtimeMs = elapsedRealtimeMs(),
            wallClockMs = System.currentTimeMillis(),
        ) ?: return null
        val location = fix.location
        return GeoFix(location.latitude, location.longitude, isLive = fix.isLive)
    }

    private fun isValid(fix: GeoFix): Boolean {
        if (!fix.lat.isFinite() || !fix.lon.isFinite()) return false
        return fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0
    }

    private companion object {
        const val TAG = "LocationService"
    }
}

/**
 * Names the gate that refused the tracking fix, for a log line when the car's position is
 * missing: no fix cached yet, or a seeded (not live) fix older than [SEEDED_FIX_MAX_AGE_MS].
 * [elapsedRealtimeMs] is the monotonic clock that ages the fix.
 */
internal fun describeFixGate(
    elapsedRealtimeMs: Long = SystemClock.elapsedRealtimeNanos() / 1_000_000L,
): String {
    val snapshot = TrackingService.lastLocationFix ?: return "no position fix cached"
    if (snapshot.isLive) return "live fix cached but not served"
    val ageMs = trackingFixAgeMs(snapshot.location, elapsedRealtimeMs, System.currentTimeMillis())
    val ageText = if (ageMs == Long.MAX_VALUE) "unknown" else "${ageMs / 1000}s"
    return "seeded fix age $ageText exceeds ${SEEDED_FIX_MAX_AGE_MS / 1000}s"
}
