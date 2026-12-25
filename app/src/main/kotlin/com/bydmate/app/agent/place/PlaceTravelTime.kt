package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.GoogleRoutesDetourClient
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.agent.poi.isRoutesClientError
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
     * that departure time; the result reports [TravelEstimate.trafficNow] when the backend
     * instead answered for the current time. A failed request whose exception is an HTTP 4xx
     * answer is cached with [TravelEstimate.clientError] so the calendar can stop retrying it
     * (CAL-14). Departure-time estimates share the cache with current-time ones under their own
     * key, so a repeated call (a failed attempt included) counts as one attempt within the
     * travel TTL (CAL-14).
     */
    internal suspend fun estimate(
        origin: RouteAnchor?,
        destination: RouteAnchor,
        mapsApiKey: String,
        departureEpochMs: Long? = null,
    ): TravelEstimate {
        if (origin == null) return TravelEstimate(basis = TravelBasis.DISTANCE_UNKNOWN)
        val hasKey = mapsApiKey.isNotBlank()
        val departureMs = departureEpochMs?.takeIf { hasKey }
        val key = cacheKey(origin, destination, hasKey, departureMs)
        cache.getTravel(key, nowMs())?.let { return it }
        val estimate = if (hasKey) {
            val measured = routes.measure(
                origin,
                destination,
                via = null,
                apiKey = mapsApiKey,
                departureEpochMs = departureMs,
            )
            val leg = measured.getOrNull()
            if (leg != null) {
                TravelEstimate(leg.seconds, leg.meters, TravelBasis.TRAFFIC_AWARE, trafficNow = leg.trafficNow)
            } else {
                straightLine(origin, destination).copy(
                    clientError = measured.exceptionOrNull().isRoutesClientError(),
                )
            }
        } else {
            straightLine(origin, destination)
        }
        cache.putTravel(key, nowMs(), estimate)
        return estimate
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

    private fun cacheKey(
        origin: RouteAnchor,
        destination: RouteAnchor,
        hasKey: Boolean,
        departureEpochMs: Long?,
    ): String {
        val originKey = String.format(Locale.US, "%.3f,%.3f", origin.lat, origin.lon)
        val destinationKey = String.format(Locale.US, "%.4f,%.4f", destination.lat, destination.lon)
        val departureKey = departureEpochMs?.let { "|d$it" }.orEmpty()
        return "t:${if (hasKey) "k" else "e"}:${sha256Hex("$originKey|$destinationKey$departureKey")}"
    }
}
