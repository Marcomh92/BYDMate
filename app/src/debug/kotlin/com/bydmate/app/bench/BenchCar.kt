package com.bydmate.app.bench

import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Mutable fake vehicle of the bench mode; every field is a plain car fact, never phone content. */
internal data class BenchCarState(
    val powerState: Int = POWER_OFF,
    val gear: Int = GEAR_PARK,
    val speedKmh: Int = 0,
    val socPercent: Int = DEFAULT_SOC,
    val beltBuckled: Boolean = true,
    val mileageKm: Double = DEFAULT_MILEAGE_KM,
    val latitude: Double = DEFAULT_LAT,
    val longitude: Double = DEFAULT_LON,
    val gpsAccuracyMeters: Float = DEFAULT_GPS_ACCURACY_M,
    val navActive: Boolean = false,
    val navManeuver: Int = 0,
    val navDistanceMeters: Int = 0,
    val navDestination: String = "",
    val navEtaSeconds: Int = 0,
    val navTotalMeters: Int = 0,
) {
    companion object {
        /** `DiParsData.powerState` 0: car off. */
        const val POWER_OFF = 0

        /** `DiParsData.gear` 1: park. */
        const val GEAR_PARK = 1
        private const val DEFAULT_SOC = 80
        private const val DEFAULT_MILEAGE_KM = 1000.0
        private const val DEFAULT_LAT = 52.370216
        private const val DEFAULT_LON = 4.895168
        private const val DEFAULT_GPS_ACCURACY_M = 5f
    }
}

/**
 * Process-wide fake car of the bench mode (W-01).
 *
 * It feeds the same hooks the real car uses: [CarSignalsFeed.onSample] for the poll snapshot
 * (which [com.bydmate.app.assistant.signals.IgnitionSource], [com.bydmate.app.assistant.signals.CarSignalsTracker]
 * and [com.bydmate.app.assistant.initiative.InitiativeEngine] read) and [CarSignalsFeed.onLocation]
 * for the GPS fix. Navigation facts go into the shared [NavGuidanceHub], which the feed reads on
 * every sample. A one-second ticker repeats the current snapshot so time-based rules (ignition
 * start hold, park hold, drive clock) progress without a vehicle.
 */
internal object BenchCar {
    private val lock = Any()
    private var feed: CarSignalsFeed? = null
    private var scope: CoroutineScope? = null
    private var ticker: Job? = null
    private var state = BenchCarState()
    private var elapsedOffsetMs = 0L
    private var navPromptUntilElapsedMs = 0L

    /**
     * Applies the fake-signal extras of [intent] (see [BenchControl]) and emits one snapshot
     * immediately, then keeps ticking once a second.
     */
    fun onSignals(intent: Intent, signalFeed: CarSignalsFeed) {
        synchronized(lock) {
            feed = signalFeed
            state = applyExtras(state, intent)
            optionalLong(intent, EXTRA_GAP_MS)?.takeIf { it > 0 }?.let { gap ->
                elapsedOffsetMs += gap
                Log.i(BenchControlReceiver.TAG, "BENCH sleep_gap ms=$gap totalOffsetMs=$elapsedOffsetMs")
            }
            optionalLong(intent, EXTRA_NAV_PROMPT_MS)?.let(::markNavPrompt)
            val emitLocation = intent.hasExtra(EXTRA_LAT) || intent.hasExtra(EXTRA_LON)
            val emitNav = hasNavExtra(intent)
            emitLocked(signalFeed, emitLocation, emitNav)
            ensureTickerLocked()
            Log.i(BenchControlReceiver.TAG, "BENCH signals ${describeLocked()}")
        }
    }

    /** True while the bench marks a navigation prompt as playing for the production audio activity seam. */
    fun isNavigationPromptPlaying(): Boolean = synchronized(lock) {
        navPromptUntilElapsedMs > 0L && SystemClock.elapsedRealtime() < navPromptUntilElapsedMs
    }

    /** Current fake car state, for the benchmark log line and the dump. */
    fun snapshotDescription(): String = synchronized(lock) { describeLocked() }

    /** Clears the fake car, stops ticking and resets the navigation hub. */
    fun reset() {
        synchronized(lock) {
            ticker?.cancel()
            ticker = null
            state = BenchCarState()
            elapsedOffsetMs = 0L
            navPromptUntilElapsedMs = 0L
            NavGuidanceHub.reset()
            Log.i(BenchControlReceiver.TAG, "BENCH car_reset")
        }
    }

    private fun applyExtras(base: BenchCarState, intent: Intent): BenchCarState {
        var next = base
        optionalInt(intent, EXTRA_POWER)?.let { next = next.copy(powerState = it.coerceIn(0, 2)) }
        optionalInt(intent, EXTRA_GEAR)?.let { next = next.copy(gear = it) }
        optionalInt(intent, EXTRA_SPEED)?.let { next = next.copy(speedKmh = it.coerceAtLeast(0)) }
        optionalInt(intent, EXTRA_SOC)?.let { next = next.copy(socPercent = it.coerceIn(0, 100)) }
        optionalInt(intent, EXTRA_BELT)?.let { next = next.copy(beltBuckled = it != 0) }
        optionalDouble(intent, EXTRA_LAT)?.let { next = next.copy(latitude = it) }
        optionalDouble(intent, EXTRA_LON)?.let { next = next.copy(longitude = it) }
        optionalFloat(intent, EXTRA_ACC)?.let { next = next.copy(gpsAccuracyMeters = it.coerceAtLeast(0f)) }
        return applyNavExtras(next, intent)
    }

    private fun applyNavExtras(base: BenchCarState, intent: Intent): BenchCarState {
        var next = base
        optionalInt(intent, EXTRA_NAV)?.let { next = next.copy(navActive = it != 0) }
        optionalInt(intent, EXTRA_MANEUVER)?.let { next = next.copy(navActive = true, navManeuver = it) }
        optionalInt(intent, EXTRA_NAV_DIST)?.let {
            next = next.copy(navActive = true, navDistanceMeters = it.coerceAtLeast(0))
        }
        intent.getStringExtra(EXTRA_DEST)?.let { next = next.copy(navActive = true, navDestination = it) }
        optionalInt(intent, EXTRA_ETA)?.let { next = next.copy(navActive = true, navEtaSeconds = it.coerceAtLeast(0)) }
        optionalInt(intent, EXTRA_NAV_TOTAL)?.let {
            next = next.copy(navActive = true, navTotalMeters = it.coerceAtLeast(0))
        }
        return next
    }

    private fun hasNavExtra(intent: Intent): Boolean = listOf(
        EXTRA_NAV, EXTRA_MANEUVER, EXTRA_NAV_DIST, EXTRA_DEST, EXTRA_ETA, EXTRA_NAV_TOTAL,
    ).any { intent.hasExtra(it) }

    private fun emitLocked(signalFeed: CarSignalsFeed, emitLocation: Boolean, emitNav: Boolean) {
        val current = state
        val nowWall = System.currentTimeMillis()
        if (emitNav) updateNav(current, nowWall)
        if (emitLocation) {
            signalFeed.onLocation(locationOf(current, nowWall))
            Log.i(
                BenchControlReceiver.TAG,
                "BENCH gps lat=${current.latitude} lon=${current.longitude} acc=${current.gpsAccuracyMeters}",
            )
        }
        signalFeed.onSample(diParsDataOf(current), SystemClock.elapsedRealtime() + elapsedOffsetMs, nowWall)
    }

    private fun updateNav(current: BenchCarState, nowWall: Long) {
        if (!current.navActive) {
            NavGuidanceHub.reset()
            return
        }
        val guidance = NavGuidance(
            maneuverGaode = current.navManeuver,
            distanceMeters = current.navDistanceMeters,
            etaSeconds = current.navEtaSeconds,
            totalDistMeters = current.navTotalMeters,
            routeFacts = NavRouteFacts(
                destination = current.navDestination,
                remainingTimeSec = current.navEtaSeconds,
                remainingDistanceMeters = current.navTotalMeters,
                source = "bench",
                updatedAtMs = nowWall,
            ),
        )
        NavGuidanceHub.update(guidance, NavGuidanceHub.Source.A11Y, nowWall)
    }

    private fun ensureTickerLocked() {
        if (ticker?.isActive == true) return
        val runScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope = it }
        ticker = runScope.launch {
            while (isActive) {
                delay(TICK_MS)
                tickOnce()
            }
        }
    }

    private fun tickOnce(): Unit = synchronized(lock) {
        val signalFeed = feed ?: return
        val current = state
        val travelledKm = current.speedKmh / 3.6 * (TICK_MS / 1000.0) / 1000.0
        state = current.copy(mileageKm = current.mileageKm + travelledKm)
        val nowWall = System.currentTimeMillis()
        if (state.navActive) updateNav(state, nowWall)
        signalFeed.onSample(diParsDataOf(state), SystemClock.elapsedRealtime() + elapsedOffsetMs, nowWall)
        checkNavPromptExpiryLocked()
    }

    private fun markNavPrompt(durationMs: Long) {
        if (durationMs <= 0L) {
            navPromptUntilElapsedMs = 0L
            Log.i(BenchControlReceiver.TAG, "BENCH nav_prompt active=false")
            return
        }
        navPromptUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs
        Log.i(BenchControlReceiver.TAG, "BENCH nav_prompt active=true ms=$durationMs")
    }

    private fun checkNavPromptExpiryLocked() {
        if (navPromptUntilElapsedMs > 0L && SystemClock.elapsedRealtime() >= navPromptUntilElapsedMs) {
            navPromptUntilElapsedMs = 0L
            Log.i(BenchControlReceiver.TAG, "BENCH nav_prompt active=false")
        }
    }

    private fun describeLocked(): String =
        "power=${state.powerState} gear=${state.gear} speed=${state.speedKmh} soc=${state.socPercent} " +
            "belt=${if (state.beltBuckled) 1 else 0} nav=${state.navActive} " +
            "navPrompt=${isNavigationPromptPlaying()} elapsedOffsetMs=$elapsedOffsetMs"

    private fun locationOf(current: BenchCarState, nowWall: Long): Location {
        val location = Location(LocationManager.GPS_PROVIDER)
        location.latitude = current.latitude
        location.longitude = current.longitude
        location.accuracy = current.gpsAccuracyMeters
        location.time = nowWall
        location.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        return location
    }

    // Only the required DiParsData fields are set; the optional sensor fields stay null, as on a
    // car that does not report them.
    @Suppress("LongMethod") // one flat named-argument construction of the 45 required fields
    private fun diParsDataOf(current: BenchCarState): DiParsData = DiParsData(
        soc = current.socPercent,
        speed = current.speedKmh,
        mileage = current.mileageKm,
        power = 0.0,
        chargeGunState = 0,
        maxBatTemp = 25,
        avgBatTemp = 25,
        minBatTemp = 24,
        chargingStatus = 0,
        batteryCapacityKwh = 60.0,
        totalElecConsumption = 15.0,
        voltage12v = 12.6,
        maxCellVoltage = 3.3,
        minCellVoltage = 3.2,
        exteriorTemp = 18,
        gear = current.gear,
        powerState = current.powerState,
        insideTemp = 21,
        acStatus = 0,
        acTemp = 21,
        fanLevel = 0,
        acCirc = 0,
        doorFL = 0,
        doorFR = 0,
        doorRL = 0,
        doorRR = 0,
        windowFL = 0,
        windowFR = 0,
        windowRL = 0,
        windowRR = 0,
        sunroof = 0,
        trunk = 2,
        hood = 0,
        seatbeltFL = if (current.beltBuckled) 1 else 0,
        lockFL = 2,
        tirePressFL = 240,
        tirePressFR = 240,
        tirePressRL = 240,
        tirePressRR = 240,
        driveMode = 3,
        workMode = 1,
        autoPark = 0,
        rain = 0,
        lightLow = 0,
        drl = 2,
    )

    private const val TICK_MS = 1_000L
    private const val EXTRA_POWER = "power"
    private const val EXTRA_GEAR = "gear"
    private const val EXTRA_SPEED = "speed"
    private const val EXTRA_SOC = "soc"
    private const val EXTRA_BELT = "belt"
    private const val EXTRA_LAT = "lat"
    private const val EXTRA_LON = "lon"
    private const val EXTRA_ACC = "acc"
    private const val EXTRA_NAV = "nav"
    private const val EXTRA_MANEUVER = "maneuver"
    private const val EXTRA_NAV_DIST = "navDist"
    private const val EXTRA_DEST = "dest"
    private const val EXTRA_ETA = "eta"
    private const val EXTRA_NAV_TOTAL = "navTotal"
    private const val EXTRA_NAV_PROMPT_MS = "navPromptMs"
    private const val EXTRA_GAP_MS = "gapMs"
}

// `am broadcast` passes --ei/--ed/--ef/--el as typed extras and --es as strings; these readers
// accept both so the lab may pass any extra as a string.
private fun rawExtra(intent: Intent, name: String): Any? = if (intent.hasExtra(name)) intent.extras?.get(name) else null

private fun optionalInt(intent: Intent, name: String): Int? = when (val raw = rawExtra(intent, name)) {
    is Int -> raw
    is Long -> raw.toInt()
    is String -> raw.trim().toIntOrNull()
    else -> null
}

private fun optionalLong(intent: Intent, name: String): Long? = when (val raw = rawExtra(intent, name)) {
    is Long -> raw
    is Int -> raw.toLong()
    is String -> raw.trim().toLongOrNull()
    else -> null
}

private fun optionalDouble(intent: Intent, name: String): Double? = when (val raw = rawExtra(intent, name)) {
    is Double -> raw
    is Float -> raw.toDouble()
    is Int -> raw.toDouble()
    is Long -> raw.toDouble()
    is String -> raw.trim().toDoubleOrNull()
    else -> null
}

private fun optionalFloat(intent: Intent, name: String): Float? = when (val raw = rawExtra(intent, name)) {
    is Float -> raw
    is Int -> raw.toFloat()
    is Long -> raw.toFloat()
    is Double -> raw.toFloat()
    is String -> raw.trim().toFloatOrNull()
    else -> null
}
