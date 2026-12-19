package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.voice.VoiceGate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/**
 * Range verdict for a trip (Section 4.13): advisory range math for `navigate`, `travel_time`
 * and `route_status`.
 *
 * A verdict is advisory: any missing input (no vehicle snapshot, no consumption average yet, a
 * hybrid whose dashboard reports only one of its two ranges) yields null instead of blocking the
 * caller. Straight-line distances are scaled by [ROAD_FACTOR] before they are compared with the
 * range, because a straight line underestimates a real road route.
 */
@Singleton
class RangeAssessor @Inject constructor(
    private val gate: VoiceGate,
    private val rangeCalculator: RangeCalculator,
    private val vehicleKindMonitor: VehicleKindMonitor,
) {

    /** The range verdict of one trip; every field is honest about what the car reported now. */
    data class RangeVerdict(
        /** Assessed trip distance in whole km: the routed distance, or straight line times [ROAD_FACTOR]. */
        val distanceKm: Int,
        /** Range available now in whole km: the calculated EV range, or the hybrid dashboard total. */
        val rangeKm: Int,
        /** True when [rangeKm] covers [distanceKm]. */
        val enough: Boolean,
        /** [rangeKm] minus [distanceKm]; negative when the trip is out of range. */
        val reserveKm: Int,
        /** True when the trip is out of range or less than [LOW_RESERVE_FRACTION] of it stays spare. */
        val lowReserve: Boolean,
        /** Battery state of charge expected at arrival in percent; null for hybrids or unknown capacity. */
        val arrivalBatteryPct: Int? = null,
        /** Dashboard EV range of a hybrid in km; null for EVs and when the dashboard does not report it. */
        val evRangeKm: Int? = null,
        /** Dashboard fuel range of a hybrid in km; null for EVs and when the dashboard does not report it. */
        val fuelRangeKm: Int? = null,
    )

    /**
     * Assesses a trip between two points from their straight-line distance, scaled by
     * [ROAD_FACTOR] into an approximate road distance.
     */
    suspend fun assessTrip(origin: GeoFix, destination: GeoFix): RangeVerdict? = forDistance(
        PlaceGeometry.distanceMeters(origin.lat, origin.lon, destination.lat, destination.lon) /
            1000.0 * ROAD_FACTOR,
    )

    /**
     * Assesses a trip of [distanceKm] km road distance: a routed distance, or a straight-line
     * distance already scaled by [ROAD_FACTOR]. Null when the distance is invalid or the vehicle
     * data cannot support a verdict.
     */
    suspend fun forDistance(distanceKm: Double): RangeVerdict? {
        if (!distanceKm.isFinite() || distanceKm < 0.0) return null
        val snapshot = vehicleSnapshot() ?: return null
        val roundedKm = distanceKm.roundToInt()
        return if (isHybrid()) hybridVerdict(snapshot, roundedKm) else electricVerdict(snapshot, roundedKm)
    }

    private suspend fun electricVerdict(snapshot: DiParsData, distanceKm: Int): RangeVerdict? {
        val estimate = estimateRange(snapshot) ?: return null
        return verdict(
            distanceKm = distanceKm,
            rangeKm = estimate.rangeKm.roundToInt(),
            arrivalBatteryPct = arrivalBatteryPct(estimate, distanceKm),
        )
    }

    private fun hybridVerdict(snapshot: DiParsData, distanceKm: Int): RangeVerdict? {
        val evKm = snapshot.evRangeKm?.takeIf { it >= 0 }
        val fuelKm = snapshot.fuelRangeKm?.takeIf { it >= 0 }
        // A DM-i hybrid reports one range per powertrain; the trip verdict needs both to total them.
        val totalKm = if (evKm != null && fuelKm != null) evKm + fuelKm else return null
        return verdict(distanceKm = distanceKm, rangeKm = totalKm, evRangeKm = evKm, fuelRangeKm = fuelKm)
    }

    private fun verdict(
        distanceKm: Int,
        rangeKm: Int,
        arrivalBatteryPct: Int? = null,
        evRangeKm: Int? = null,
        fuelRangeKm: Int? = null,
    ): RangeVerdict {
        val enough = rangeKm >= distanceKm
        val reserveKm = rangeKm - distanceKm
        val lowReserve = !enough || reserveKm < distanceKm * LOW_RESERVE_FRACTION
        return RangeVerdict(
            distanceKm = distanceKm,
            rangeKm = rangeKm,
            enough = enough,
            reserveKm = reserveKm,
            lowReserve = lowReserve,
            arrivalBatteryPct = arrivalBatteryPct,
            evRangeKm = evRangeKm,
            fuelRangeKm = fuelRangeKm,
        )
    }

    @Suppress("TooGenericExceptionCaught") // a failing calculator reads as "no verdict"
    private suspend fun estimateRange(snapshot: DiParsData): RangeEstimate? = try {
        rangeCalculator.estimateDetailed(snapshot.soc, snapshot.totalElecConsumption, snapshot.avgBatTemp)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "range estimate failed: ${error.javaClass.simpleName}")
        null
    }

    /**
     * Expected state of charge at arrival in percent, from the app's average consumption and the
     * remaining energy; null when the capacity or the average is not usable yet.
     */
    private fun arrivalBatteryPct(estimate: RangeEstimate, distanceKm: Int): Int? {
        if (distanceKm <= 0) return null
        if (estimate.capacityKwh <= 0.0 || estimate.avgKwhPer100 <= 0.0) return null
        val neededKwh = distanceKm * estimate.avgKwhPer100 / 100.0
        val socAtArrival = (estimate.remainingKwh - neededKwh) / estimate.capacityKwh * 100.0
        return socAtArrival.roundToInt().coerceIn(0, 100)
    }

    private fun isHybrid(): Boolean = vehicleKindMonitor.kind.value == VehicleKind.HYBRID

    @Suppress("TooGenericExceptionCaught") // a failing snapshot source reads as no vehicle data
    private fun vehicleSnapshot(): DiParsData? = try {
        gate.vehicleSnapshot()
    } catch (error: Exception) {
        Log.w(TAG, "vehicle snapshot read failed: ${error.javaClass.simpleName}")
        null
    }

    companion object {
        /** Straight-line distances underestimate real roads; this fudge factor brings them closer. */
        const val ROAD_FACTOR: Double = 1.25

        /** A reserve below this share of the trip distance warns the driver. */
        const val LOW_RESERVE_FRACTION: Double = 0.2

        private const val TAG = "RangeAssessor"
    }
}
