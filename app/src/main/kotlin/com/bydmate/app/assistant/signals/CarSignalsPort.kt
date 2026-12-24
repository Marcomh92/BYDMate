package com.bydmate.app.assistant.signals

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Why the park event fired (Section 4.5.3): the driver's seat belt unbuckled, ignition off, or
 * gear P held for 60 seconds after at least two minutes of driving.
 */
enum class ParkCause {
    DRIVER_SEATBELT_UNBUCKLED,
    IGNITION_OFF,
    PARK_HELD,
}

/** A start, off, park or arrival edge produced from [CarSignalsTick]s (Section 4.8.6). */
sealed interface CarSignalEvent {
    /** Wall-clock time of the event in milliseconds. */
    val atMs: Long

    /** A counted drive start; [firstDriveOfDay] is the first start after 04:00 local. */
    data class Start(override val atMs: Long, val firstDriveOfDay: Boolean) : CarSignalEvent

    /** The car powered off (after the off hold or the quickboot shutdown marker). */
    data class Off(override val atMs: Long) : CarSignalEvent

    /** The park trigger fired with [cause] (Section 4.5.3). */
    data class Park(override val atMs: Long, val cause: ParkCause) : CarSignalEvent

    /**
     * Arrival at the destination: a route ended `arrived`, or the car parked after a route
     * ([afterRoute] true when a route was seen in this drive).
     */
    data class Arrival(
        override val atMs: Long,
        val afterRoute: Boolean,
        val destination: String? = null,
    ) : CarSignalEvent
}

/**
 * The car state [CarSignalsTracker] derives from the signal feed (Sections 4.5.3, 4.8.6):
 * the two ignition meanings, first start of the day (after 04:00 local), the drive clock
 * (moving above 5 km/h, reset after a stop of at least 15 minutes), park, arrival, the newest
 * location with accuracy, SOC, odometer and the driver's seat belt.
 */
data class CarSignals(
    val atWallMs: Long = 0L,
    val driveReady: Boolean = false,
    val powered: Boolean = false,
    val firstDriveOfDay: Boolean = false,
    /** Accumulated driving milliseconds since the last stop of at least 15 minutes. */
    val driveMillis: Long = 0L,
    val speedKmh: Double? = null,
    val gear: Int? = null,
    val inReverse: Boolean = false,
    val socPercent: Int? = null,
    val odometerKm: Double? = null,
    /** True when the driver's belt is buckled, false unbuckled, null unknown. */
    val driverSeatbeltBelted: Boolean? = null,
    val location: CarLocation? = null,
    val routeActive: Boolean = false,
    val parked: Boolean = false,
)

/**
 * Read-only car signals for the initiative engine, proactive monitors and reminder engine
 * (Section 4.8.6). [signals] is the latest derived state; [events] carries start, off, park and
 * arrival edges. Provided by `AssistantV3InitiativeModule`.
 */
interface CarSignalsPort {
    /** Latest derived car state. */
    val signals: StateFlow<CarSignals>

    /** Start, off, park and arrival edges in order. */
    val events: SharedFlow<CarSignalEvent>

    /** Current derived car state. */
    fun current(): CarSignals = signals.value
}
