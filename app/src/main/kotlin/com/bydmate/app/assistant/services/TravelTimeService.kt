package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.data.automation.PlaceGeometry
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/**
 * [TravelTimePort] over [PlaceTravelTime] and [RangeAssessor] (Section 4.7, Section 4.13).
 *
 * Minutes come only from a computed estimate: the traffic-aware route distance and duration of
 * the Routes API when a Maps key is set. The routed distance is used only for a traffic-aware
 * measurement; without a key, or when the Routes call fails, the estimate degrades to the
 * straight-line distance scaled by [RangeAssessor.ROAD_FACTOR] and no minutes, so a driving time
 * is never invented and the range verdict is never optimistic. The range verdict uses the same
 * distance. A text destination is geocoded through [GeocodeChain] first; when the chain does not
 * resolve it to one point (none or several candidates) the outcome is [PortFailure.NOT_FOUND],
 * because [TravelTimeOutcome] carries no candidate list (`navigate` lets the driver pick).
 *
 * A departure time is honoured when the request carries one (Section 4.4.4): an explicit
 * [TravelTimeRequest.departureEpochMs] from the calendar leave-by, or `depart_at` (`HH:MM` today
 * in the phone's calendar zone) resolved to today's instant. Routes then estimates traffic at
 * that departure; when it is not in the future on the phone-aligned clock, the backend rejects
 * it, or no departure was requested, the estimate is for the current traffic and
 * [TravelTimeEstimate.trafficNow] is true. A final HTTP 4xx answer is forwarded as
 * [TravelTimeEstimate.clientError] so the calendar leave-by stops retrying it (CAL-14).
 */
@Singleton
class TravelTimeService @Inject constructor(
    private val location: LocationPort,
    private val geocode: GeocodeChain,
    private val travelTime: PlaceTravelTime,
    private val rangeAssessor: RangeAssessor,
    private val settings: AssistantSettings,
    private val phoneTime: PhoneTimeSource,
) : TravelTimePort {

    @Suppress("TooGenericExceptionCaught") // any unexpected failure is reported as a typed failure
    override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome = try {
        estimateOrFailure(request)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "travel time failed: ${error.javaClass.simpleName}")
        TravelTimeOutcome.Failure(PortFailure.FAILED)
    }

    private suspend fun estimateOrFailure(request: TravelTimeRequest): TravelTimeOutcome {
        val origin = when (val outcome = location.currentFix()) {
            is LocationOutcome.Fix -> outcome.fix
            is LocationOutcome.Failure -> return TravelTimeOutcome.Failure(outcome.reason)
        }
        val target = locate(request.destination) ?: return TravelTimeOutcome.Failure(PortFailure.NOT_FOUND)
        val measured = travelTime.estimate(
            origin = RouteAnchor(origin.lat, origin.lon),
            destination = RouteAnchor(target.lat, target.lon),
            mapsApiKey = mapsApiKey(),
            departureEpochMs = departureEpochMs(request)?.takeIf { it > phoneTime.phoneNowMs() },
        )
        val straightKm = PlaceGeometry.distanceMeters(origin.lat, origin.lon, target.lat, target.lon) / 1000.0
        val trafficAware = measured.basis.wire == WIRE_TRAFFIC_AWARE
        val km = measured.meters?.takeIf { trafficAware && it > 0 }?.let { it / 1000.0 }
            ?: (straightKm * RangeAssessor.ROAD_FACTOR)
        val minutes = measured.seconds?.takeIf { trafficAware && it > 0 }
            ?.let { (it / 60.0).roundToInt().coerceAtLeast(1) }
        val verdict = rangeAssessor.forDistance(km)
        return TravelTimeOutcome.Estimate(
            TravelTimeEstimate(
                minutes = minutes,
                km = round1(km),
                rangeOk = verdict?.enough,
                arrivalBatteryPct = verdict?.arrivalBatteryPct,
                trafficNow = measured.trafficNow,
                clientError = measured.clientError,
            ),
        )
    }

    /**
     * The departure instant of [request] in epoch milliseconds: an explicit
     * [TravelTimeRequest.departureEpochMs], else `HH:MM` today in the phone's calendar zone;
     * null when neither is given or `depart_at` is malformed.
     */
    private fun departureEpochMs(request: TravelTimeRequest): Long? {
        request.departureEpochMs?.let { return it }
        val text = request.departAt?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = DEPART_AT.matchEntire(text) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        val zone = phoneTime.calendarZone()
        val today = Instant.ofEpochMilli(phoneTime.phoneNowMs()).atZone(zone).toLocalDate()
        return today.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    }

    /** Coordinates of [destination]; text destinations go through the geocode chain first. */
    private suspend fun locate(destination: RouteDestination): GeoFix? = when (destination) {
        is RouteDestination.Coordinates -> GeoFix(destination.lat, destination.lon)
        is RouteDestination.Text -> when (val outcome = geocode.resolve(destination.query)) {
            is AddressResolveOutcome.Resolved -> (outcome.destination as? RouteDestination.Coordinates)
                ?.let { GeoFix(it.lat, it.lon) }
            is AddressResolveOutcome.Candidates -> null
            AddressResolveOutcome.Unresolved -> null
            is AddressResolveOutcome.Failure -> null
        }
    }

    @Suppress("TooGenericExceptionCaught") // an unreadable key means the distance-only estimate
    private suspend fun mapsApiKey(): String = try {
        settings.googleMapsApiKey().trim()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "maps key read failed: ${error.javaClass.simpleName}")
        ""
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0

    private companion object {
        const val TAG = "TravelTimeService"

        /**
         * Wire value of `TravelBasis.TRAFFIC_AWARE`, the `travel_basis` value carried through the
         * tool results; kept as a local constant so the wire contract does not depend on the
         * `agent.place` enum.
         */
        const val WIRE_TRAFFIC_AWARE = "traffic_aware"

        val DEPART_AT = Regex("""(\d{1,2}):(\d{2})""")
    }
}
