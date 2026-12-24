package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.GoogleRoutesDetourClient
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.automation.PlaceGeometry
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Travel estimate from the car's live position to one place.
 *
 * With a Google Maps Platform key the Routes API measures the drive with traffic
 * ([TravelBasis.TRAFFIC_AWARE]); without a key — or when Routes fails — the straight-line distance
 * is reported with [TravelBasis.ESTIMATE] and no duration, because a fabricated ETA is worse than
 * none. Without a live position the answer is [TravelBasis.DISTANCE_UNKNOWN] and carries neither
 * distance nor duration.
 */
@Singleton
class PlaceTravelTime @Inject constructor(
    private val routes: GoogleRoutesDetourClient,
    private val cache: PlaceDetailsCache,
) {
    /** Test seam for cache timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Travel estimate from [origin] to [destination]; [mapsApiKey] is read live by the caller.
     *
     * A non-null [departureEpochMs] (Section 4.4.4) asks Routes for a traffic-aware estimate at
     * that departure time; the result then bypasses the cache and reports
     * [TravelEstimate.trafficNow] when the backend instead answered for the current time.
     */
    internal suspend fun estimate(
        origin: RouteAnchor?,
        destination: RouteAnchor,
        mapsApiKey: String,
        departureEpochMs: Long? = null,
    ): TravelEstimate {
        if (origin == null) return TravelEstimate(basis = TravelBasis.DISTANCE_UNKNOWN)
        val hasKey = mapsApiKey.isNotBlank()
        if (departureEpochMs != null && hasKey) {
            return departureEstimate(origin, destination, mapsApiKey, departureEpochMs)
        }
        val key = cacheKey(origin, destination, hasKey)
        cache.getTravel(key, nowMs())?.let { return it }
        val estimate = if (hasKey) {
            val leg = routes.measure(origin, destination, via = null, apiKey = mapsApiKey).getOrNull()
            if (leg != null) {
                TravelEstimate(leg.seconds, leg.meters, TravelBasis.TRAFFIC_AWARE, trafficNow = leg.trafficNow)
            } else {
                straightLine(origin, destination)
            }
        } else {
            straightLine(origin, destination)
        }
        cache.putTravel(key, nowMs(), estimate)
        return estimate
    }

    private suspend fun departureEstimate(
        origin: RouteAnchor,
        destination: RouteAnchor,
        mapsApiKey: String,
        departureEpochMs: Long,
    ): TravelEstimate {
        val leg = routes.measure(
            origin,
            destination,
            via = null,
            apiKey = mapsApiKey,
            departureEpochMs = departureEpochMs,
        ).getOrNull()
        return if (leg != null) {
            TravelEstimate(
                seconds = leg.seconds,
                meters = leg.meters,
                basis = TravelBasis.TRAFFIC_AWARE,
                trafficNow = leg.trafficNow,
            )
        } else {
            straightLine(origin, destination)
        }
    }

    private fun straightLine(origin: RouteAnchor, destination: RouteAnchor): TravelEstimate {
        val meters = PlaceGeometry.distanceMeters(
            origin.lat,
            origin.lon,
            destination.lat,
            destination.lon,
        ).roundToInt()
        return TravelEstimate(seconds = null, meters = meters, basis = TravelBasis.ESTIMATE)
    }

    private fun cacheKey(origin: RouteAnchor, destination: RouteAnchor, hasKey: Boolean): String {
        val originKey = String.format(Locale.US, "%.3f,%.3f", origin.lat, origin.lon)
        val destinationKey = String.format(Locale.US, "%.4f,%.4f", destination.lat, destination.lon)
        return "t:${if (hasKey) "k" else "e"}:${sha256Hex("$originKey|$destinationKey")}"
    }
}
