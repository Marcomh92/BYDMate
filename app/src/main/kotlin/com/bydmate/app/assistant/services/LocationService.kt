package com.bydmate.app.assistant.services

import android.util.Log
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
 * request, so callers get an answer immediately. No fix known yet, or a non-finite or
 * out-of-range value, is [PortFailure.NO_LOCATION]; an unreadable cache is [PortFailure.FAILED].
 */
@Singleton
class LocationService @Inject constructor() : LocationPort {

    /** Test seam: the cached fix source; defaults to the tracking service's last known location. */
    internal var fixProvider: () -> GeoFix? = {
        TrackingService.lastLocation.value?.let { location -> GeoFix(location.latitude, location.longitude) }
    }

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
        if (fix == null || !isValid(fix)) return LocationOutcome.Failure(PortFailure.NO_LOCATION)
        return LocationOutcome.Fix(fix)
    }

    private fun isValid(fix: GeoFix): Boolean {
        if (!fix.lat.isFinite() || !fix.lon.isFinite()) return false
        return fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0
    }

    private companion object {
        const val TAG = "LocationService"
    }
}
