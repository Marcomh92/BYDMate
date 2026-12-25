package com.bydmate.app.assistant.signals

import android.location.Location
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidanceHub
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Newest GPS fix (Section 4.8.6): coordinates, accuracy and the wall time it was received. */
data class CarLocation(
    val latitude: Double,
    val longitude: Double,
    /** Horizontal accuracy in metres from `Location.getAccuracy()`, or null when the fix reports none. */
    val accuracyMeters: Float? = null,
    val atWallMs: Long = 0L,
    /** True for a live fix; restored locations use false. */
    val isLive: Boolean = true,
)

/** Navigation facts captured with one poll snapshot (Section 4.8.6). */
data class NavSignals(
    val guidanceActive: Boolean = false,
    val maneuverGaode: Int = 0,
    /** Distance in metres to the next maneuver; 0 when unknown. */
    val maneuverDistanceMeters: Int = 0,
    val destination: String = "",
    val etaSeconds: Int = 0,
    val totalDistanceMeters: Int = 0,
)

/** One polled snapshot with its timing, newest GPS fix and navigation facts (Section 4.8.6). */
data class CarSignalsTick(
    val data: DiParsData,
    val measuredAtElapsedMs: Long,
    val receivedAtWallMs: Long,
    val location: CarLocation? = null,
    val nav: NavSignals = NavSignals(),
)

/**
 * The single additive feed hook of `TrackingService` (Section 4.8.6).
 *
 * `SharedAdaptiveLoop.samples` already carries every polling snapshot, so this feed subscribes
 * there and the `TrackingService` hook publishes only the GPS fix ([onLocation]). Consumers such
 * as [IgnitionSource], [CarSignalsTracker] and the later proactive monitors subscribe to [ticks]
 * and [locations]; no other unit edits `TrackingService`. Provided as a singleton by
 * `AssistantV3InitiativeModule`.
 */
class CarSignalsFeed constructor(
    private val loop: SharedAdaptiveLoop,
    private val nowWall: () -> Long = System::currentTimeMillis,
    exceptionHandler: CoroutineContext = EmptyCoroutineContext,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    private val _ticks = MutableSharedFlow<CarSignalsTick>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Every poll snapshot after the latest GPS fix and navigation facts were merged in. */
    val ticks: SharedFlow<CarSignalsTick> = _ticks.asSharedFlow()

    private val _latest = MutableStateFlow<CarSignalsTick?>(null)

    /** The newest snapshot, or null before the first poll after start. */
    val latest: StateFlow<CarSignalsTick?> = _latest.asStateFlow()

    private val _locations = MutableSharedFlow<CarLocation>(
        replay = 1,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** GPS fixes in the order `TrackingService.onLocationChanged` published them. */
    val locations: SharedFlow<CarLocation> = _locations.asSharedFlow()

    @Volatile
    private var latestFix: CarLocation? = null

    init {
        scope.launch {
            loop.samples.collect { sample ->
                onSample(sample.data, sample.measuredAtElapsedMs, nowWall())
            }
        }
    }

    /**
     * Publishes one GPS fix; called only from the `TrackingService` location hook and usable by
     * tests. Never blocks the main thread on subscribers.
     */
    fun onLocation(location: Location) {
        val fix = CarLocation(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
            atWallMs = nowWall(),
            isLive = true,
        )
        latestFix = fix
        _locations.tryEmit(fix)
    }

    /** The newest GPS fix seen through [onLocation], or null before the first one. */
    fun latestLocation(): CarLocation? = latestFix

    /**
     * Publishes one poll snapshot with the newest GPS fix and the navigation facts at
     * [receivedAtWallMs]. Called from the loop subscription; public so a test can drive the feed.
     */
    fun onSample(data: DiParsData, measuredAtElapsedMs: Long, receivedAtWallMs: Long = nowWall()) {
        val snapshot = NavGuidanceHub.snapshot(receivedAtWallMs)
        val nav = NavSignals(
            guidanceActive = snapshot.active,
            maneuverGaode = snapshot.maneuverGaode,
            maneuverDistanceMeters = snapshot.distanceMeters,
            destination = snapshot.routeFacts.destination,
            etaSeconds = snapshot.routeFacts.remainingTimeSec.takeIf { it > 0 } ?: snapshot.etaSeconds,
            totalDistanceMeters = snapshot.totalDistMeters,
        )
        val tick = CarSignalsTick(
            data = data,
            measuredAtElapsedMs = measuredAtElapsedMs,
            receivedAtWallMs = receivedAtWallMs,
            location = latestFix,
            nav = nav,
        )
        _latest.value = tick
        _ticks.tryEmit(tick)
    }
}
