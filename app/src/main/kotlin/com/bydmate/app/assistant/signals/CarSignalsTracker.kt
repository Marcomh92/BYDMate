package com.bydmate.app.assistant.signals

import com.bydmate.app.navdata.NavManeuverCodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Derives [CarSignals] and [CarSignalEvent]s from the polling ticks and ignition edges
 * (Sections 4.5.3, 4.8.6):
 *
 * - **First drive of the day**: the first start after 04:00 local time; the day key is the local
 *   date of `atMs - 4 h`, so starts between midnight and 04:00 belong to the previous day. The
 *   day is persisted through [firstDriveDate]/[storeFirstDriveDate], so a process restart on the
 *   same service day does not report the next start as the first drive again.
 * - **Drive clock**: time accumulates while `speed > 5 km/h`; a stop of at least 15 minutes resets
 *   it. An off period resets it the same way at the next start, and so does a hole of that length
 *   between samples (the unit slept).
 * - **Park**: in gear P after at least 2 minutes of driving, at the first of READY going off
 *   (D-15), ignition off, P held for 60 seconds, or the driver's seat belt unbuckled (behind
 *   [beltRuleEnabled], off until P8-S2 confirms the encoding). Leaving P resets the candidate, so
 *   short pick-up stops use no park event.
 * - **Arrival**: a route reaches the navigation arrive maneuver, or the car parks after a route
 *   was seen in this drive.
 */
@Suppress("LongParameterList") // signal sources and persistence seams, one per input
class CarSignalsTracker(
    private val ticks: Flow<CarSignalsTick>,
    private val ignitionEdges: Flow<IgnitionTransition>,
    private val ignition: IgnitionSource,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val beltRuleEnabled: Boolean = BELT_UNBUCKLED_RULE_DEFAULT,
    private val firstDriveDate: () -> String? = { null },
    private val storeFirstDriveDate: (String) -> Unit = {},
) : CarSignalsPort {

    private val lock = Any()

    private val _signals = MutableStateFlow(CarSignals())

    override val signals: StateFlow<CarSignals> = _signals.asStateFlow()

    private val _events = MutableSharedFlow<CarSignalEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val events: SharedFlow<CarSignalEvent> = _events.asSharedFlow()

    private var driveMillis: Long = 0L
    private var lastTickWallMs: Long? = null
    private var lastTickElapsedMs: Long? = null
    private var stoppedSinceWallMs: Long? = null
    private var lastGear: Int? = null
    private var lastFirstDriveDate: String? = runCatching(firstDriveDate).getOrNull()

    private var routeSeenThisDrive: Boolean = false
    private var previousRouteActive: Boolean = false
    private var arrivalEmittedForRoute: Boolean = false
    private var lastManeuverGaode: Int = 0
    private var lastRouteDestination: String = ""
    private var parkHeldSinceWallMs: Long? = null
    private var parkedThisStop: Boolean = false

    /** Collects [ignitionEdges] and [ticks] in [scope] for the process lifetime. */
    fun start(scope: CoroutineScope) {
        scope.launch { ignitionEdges.collect { onIgnition(it) } }
        scope.launch { ticks.collect { onTick(it) } }
    }

    /**
     * Applies one ignition edge at [IgnitionTransition.atWallMs]: START resets the per-drive
     * route and park state and sets the first-drive-of-day flag; OFF emits park (when a park
     * condition holds) and the off event. Public for tests and direct drivers.
     */
    @Suppress("LongMethod") // start and off edge application, two branches of one transition
    fun onIgnition(transition: IgnitionTransition) {
        val out = mutableListOf<CarSignalEvent>()
        synchronized(lock) {
            val wall = transition.atWallMs
            val current = _signals.value
            when (transition.edge) {
                IgnitionEdge.START -> {
                    val driveReady = ignition.isDriveReady()
                    val powered = ignition.isPowered()
                    if (stoppedSinceWallMs?.let { wall - it >= STOP_RESET_MS } == true) {
                        driveMillis = 0L
                    }
                    stoppedSinceWallMs = null
                    lastTickWallMs = wall
                    routeSeenThisDrive = false
                    previousRouteActive = false
                    arrivalEmittedForRoute = false
                    lastManeuverGaode = 0
                    lastRouteDestination = ""
                    parkHeldSinceWallMs = null
                    parkedThisStop = false
                    val dayText = serviceDay(wall).toString()
                    val first = dayText != lastFirstDriveDate
                    if (first) {
                        lastFirstDriveDate = dayText
                        runCatching { storeFirstDriveDate(dayText) }
                    }
                    _signals.value = current.copy(
                        atWallMs = wall,
                        driveReady = driveReady,
                        powered = powered,
                        firstDriveOfDay = first,
                        driveMillis = driveMillis,
                        parked = false,
                        routeActive = false,
                    )
                    out += CarSignalEvent.Start(wall, first)
                }
                IgnitionEdge.OFF -> {
                    val wallAtOff = wall
                    if (!parkedThisStop && driveMillis >= MIN_PARK_DRIVE_MS && lastGear == GEAR_PARK) {
                        parkedThisStop = true
                        if (routeSeenThisDrive && !arrivalEmittedForRoute) {
                            arrivalEmittedForRoute = true
                            out += CarSignalEvent.Arrival(
                                atMs = wallAtOff,
                                afterRoute = true,
                                destination = lastRouteDestination.takeIf { it.isNotBlank() },
                            )
                        }
                        out += CarSignalEvent.Park(wallAtOff, ParkCause.IGNITION_OFF)
                    }
                    stoppedSinceWallMs = wallAtOff
                    lastTickWallMs = wallAtOff
                    _signals.value = _signals.value.copy(
                        atWallMs = wallAtOff,
                        driveReady = ignition.isDriveReady(),
                        powered = ignition.isPowered(),
                        parked = parkedThisStop,
                    )
                    out += CarSignalEvent.Off(wallAtOff)
                }
            }
        }
        out.forEach { _events.tryEmit(it) }
    }

    /**
     * Applies one feed snapshot [tick]: updates speed, gear, belt, SOC, odometer, location, the
     * drive clock, navigation route state, park detection and the signal state. Public for tests
     * and direct drivers.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ComplexCondition") // one linear tick pass
    fun onTick(tick: CarSignalsTick) {
        val data = tick.data
        val wall = tick.receivedAtWallMs
        val speed = data.speed?.toDouble()
        val gear = data.gear
        val gearP = gear == GEAR_PARK
        val nav = tick.nav
        val out = mutableListOf<CarSignalEvent>()
        synchronized(lock) {
            val current = _signals.value
            val inReverse = when (gear) {
                null -> current.inReverse
                GEAR_REVERSE -> true
                else -> false
            }
            val driveReady = ignition.isDriveReady()
            val powered = ignition.isPowered()

            val previousElapsed = lastTickElapsedMs
            lastTickElapsedMs = tick.measuredAtElapsedMs
            // No samples for a whole stop's length: the unit slept, so the earlier drive is over.
            // The ignition edges of that gap carry one shared stamp and cannot show it.
            val isAfterHole = previousElapsed != null &&
                tick.measuredAtElapsedMs - previousElapsed >= STOP_RESET_MS
            if (isAfterHole) driveMillis = 0L

            val previousWall = lastTickWallMs
            val delta = if (previousWall == null || isAfterHole) {
                0L
            } else {
                (wall - previousWall).coerceIn(0L, MAX_TICK_DELTA_MS)
            }
            lastTickWallMs = wall
            // A null speed or gear is unknown, not zero: leave the timers and prior state alone.
            if (speed != null) {
                if (speed > MOVE_SPEED_KMH) {
                    driveMillis += delta
                    stoppedSinceWallMs = null
                } else {
                    val since = stoppedSinceWallMs ?: wall.also { stoppedSinceWallMs = it }
                    if (wall - since >= STOP_RESET_MS) driveMillis = 0L
                }
            }

            if (nav.guidanceActive) {
                routeSeenThisDrive = true
                if (nav.maneuverGaode != 0) lastManeuverGaode = nav.maneuverGaode
                if (nav.destination.isNotBlank()) lastRouteDestination = nav.destination
            }
            val arrivedManeuver = nav.guidanceActive && nav.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE
            val endedAfterArrive = !nav.guidanceActive && previousRouteActive &&
                lastManeuverGaode == NavManeuverCodes.GAODE_ARRIVE
            previousRouteActive = nav.guidanceActive
            if ((arrivedManeuver || endedAfterArrive) && !arrivalEmittedForRoute) {
                arrivalEmittedForRoute = true
                out += CarSignalEvent.Arrival(
                    atMs = wall,
                    afterRoute = true,
                    destination = lastRouteDestination.takeIf { it.isNotBlank() },
                )
            }

            val readyWentOff = current.driveReady && !driveReady
            if (gear != null) lastGear = gear
            if (readyWentOff && gearP && driveMillis >= MIN_PARK_DRIVE_MS && !parkedThisStop) {
                parkedThisStop = true
                if (routeSeenThisDrive && !arrivalEmittedForRoute) {
                    arrivalEmittedForRoute = true
                    out += CarSignalEvent.Arrival(
                        atMs = wall,
                        afterRoute = true,
                        destination = lastRouteDestination.takeIf { it.isNotBlank() },
                    )
                }
                out += CarSignalEvent.Park(wall, ParkCause.IGNITION_OFF)
            }
            if (gear != null && !gearP) {
                parkHeldSinceWallMs = null
                parkedThisStop = false
            } else if (gear != null && gearP &&
                (powered || driveReady) && driveMillis >= MIN_PARK_DRIVE_MS && !parkedThisStop
            ) {
                val since = parkHeldSinceWallMs ?: wall.also { parkHeldSinceWallMs = it }
                val parkCause = when {
                    beltRuleEnabled && data.seatbeltFL == SEATBELT_UNBUCKLED ->
                        ParkCause.DRIVER_SEATBELT_UNBUCKLED
                    wall - since >= PARK_HELD_MS -> ParkCause.PARK_HELD
                    else -> null
                }
                if (parkCause != null) {
                    parkedThisStop = true
                    if (routeSeenThisDrive && !arrivalEmittedForRoute) {
                        arrivalEmittedForRoute = true
                        out += CarSignalEvent.Arrival(
                            atMs = wall,
                            afterRoute = true,
                            destination = lastRouteDestination.takeIf { it.isNotBlank() },
                        )
                    }
                    out += CarSignalEvent.Park(wall, parkCause)
                }
            }

            _signals.value = current.copy(
                atWallMs = wall,
                driveReady = driveReady,
                powered = powered,
                driveMillis = driveMillis,
                speedKmh = speed,
                gear = gear ?: current.gear,
                inReverse = inReverse,
                socPercent = data.soc,
                odometerKm = data.mileage,
                driverSeatbeltBelted = when (data.seatbeltFL) {
                    SEATBELT_BUCKLED -> true
                    SEATBELT_UNBUCKLED -> false
                    else -> null
                },
                location = tick.location,
                routeActive = nav.guidanceActive,
                parked = parkedThisStop,
            )
        }
        out.forEach { _events.tryEmit(it) }
    }

    private fun serviceDay(wallMs: Long): LocalDate =
        Instant.ofEpochMilli(wallMs - DAY_START_MS).atZone(zone).toLocalDate()

    companion object {
        /** Speed above which the drive clock accumulates. */
        const val MOVE_SPEED_KMH = 5.0

        /** A stationary period at least this long resets the drive clock. */
        const val STOP_RESET_MS = 15 * 60_000L

        /** Driving required before park can trigger. */
        const val MIN_PARK_DRIVE_MS = 2 * 60_000L

        /** P held this long after the minimum drive counts as park. */
        const val PARK_HELD_MS = 60_000L

        /** The service day starts at 04:00 local time. */
        const val DAY_START_MS = 4 * 60 * 60_000L

        private const val MAX_TICK_DELTA_MS = 60_000L
        private const val GEAR_PARK = 1
        private const val GEAR_REVERSE = 2
        private const val SEATBELT_UNBUCKLED = 0
        private const val SEATBELT_BUCKLED = 1

        /**
         * The seat-belt park rule is off until P8-S2 records the `seatbeltFL` encoding
         * (Section 4.5.3): the trip's 0/1/2 mapping is unverified.
         */
        const val BELT_UNBUCKLED_RULE_DEFAULT = false
    }
}
