package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.routeDestinationLabel
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * [RouteStatusPort] over the `navdata` guidance hub and [NavigationStateStore] (Section 4.13).
 *
 * A route is active when the hub reports guidance or route facts, or when the route store holds
 * a live tracked route (INV-327; see [liveForGuidance]). [current] never throws: an unexpected
 * failure is [PortFailure.FAILED].
 *
 * The service also watches the route end in [scope], for the lifetime of the service: when the
 * navdata sources stop reporting a route, the next turn receives
 * `route to <destination> ended: arrived | cancelled`, with `arrived` when the arrival maneuver
 * ([NavManeuverCodes.GAODE_ARRIVE]) was seen during the route and `cancelled` otherwise. The
 * tracked route is cleared when the route it belongs to ended, so status and `add_stop` do not
 * keep a finished route alive until the store's four-hour ceiling.
 *
 * Plain class: the P3 integration round provides it. Neither [events] nor [scope] has a default,
 * so a forgotten wire is a compile error instead of a silently missing route-end event: [events]
 * is the engine's event-queue sink ([NavigationEventSink.None] only in tests) and [scope] is the
 * application scope the watcher runs in. [nowMs] is the seam for deterministic tests.
 */
@Suppress("TooManyFunctions") // one small helper per status field of the active route
class RouteStatusService(
    private val state: NavigationStateStore,
    private val rangeAssessor: RangeAssessor,
    private val events: NavigationEventSink,
    scope: CoroutineScope,
) : RouteStatusPort {

    /** Test seam: wall clock for route age, ETA computation and event timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private var routeActive = false
    private var arrived = false
    private var destination: String? = null
    private var family: NavGuidanceHub.GuidanceFamily? = null

    init {
        scope.launch { watchLoop() }
    }

    @Suppress("TooGenericExceptionCaught") // a failed status read is reported as a typed failure
    override suspend fun current(): RouteStatusOutcome = try {
        readRouteStatus()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "route status failed: ${error.javaClass.simpleName}")
        RouteStatusOutcome.Failure(PortFailure.FAILED)
    }

    private suspend fun readRouteStatus(): RouteStatusOutcome {
        val now = nowMs()
        val hub = NavGuidanceHub.snapshot(now)
        val facts = hub.routeFacts
        val tracked = state.current().liveForGuidance(now, NavGuidanceHub.activeFamily())
        if (!isRouteActive(hub, facts, tracked)) return RouteStatusOutcome.None
        return RouteStatusOutcome.Active(activeRoute(now, hub, facts, tracked))
    }

    private fun isRouteActive(
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
        tracked: NavigationStateStore.Route?,
    ): Boolean = hub.active || facts.hasData || tracked != null

    private suspend fun activeRoute(
        now: Long,
        hub: NavGuidanceHub.Snapshot,
        facts: NavRouteFacts,
        tracked: NavigationStateStore.Route?,
    ): ActiveRoute {
        val remainingKm = remainingDistanceKm(hub, facts)
        val remainingSec = remainingTimeSec(hub, facts)
        val verdict = rangeVerdict(remainingKm)
        return ActiveRoute(
            destination = routeDestinationLabel(tracked?.destination, facts.destination) ?: UNKNOWN_DESTINATION,
            eta = arrivalEta(now, facts, remainingSec),
            remainingMin = remainingMinutes(remainingSec),
            remainingKm = remainingKm,
            nextManeuver = nextManeuver(hub),
            stops = tracked?.waypoints?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            arrivalBatteryPct = verdict?.arrivalBatteryPct,
            rangeOk = verdict?.enough,
        )
    }

    /** Remaining distance reported by navdata: live guidance first, route facts second; null when unknown. */
    private fun remainingDistanceKm(hub: NavGuidanceHub.Snapshot, facts: NavRouteFacts): Double? {
        val meters = when {
            hub.active && hub.totalDistMeters > 0 -> hub.totalDistMeters
            facts.remainingDistanceMeters > 0 -> facts.remainingDistanceMeters
            else -> return null
        }
        return round1(meters / 1000.0)
    }

    /** Remaining driving time in seconds: route facts first, the live guidance ETA second; null when unknown. */
    private fun remainingTimeSec(hub: NavGuidanceHub.Snapshot, facts: NavRouteFacts): Int? {
        if (facts.remainingTimeSec > 0) return facts.remainingTimeSec
        if (!hub.active) return null
        return hub.etaSeconds.takeIf { it > 0 }
    }

    /** Arrival clock from route facts when they carry one, else computed from [remainingSec] at [now]. */
    private fun arrivalEta(now: Long, facts: NavRouteFacts, remainingSec: Int?): String? {
        facts.arrivalTime.trim().takeIf { it.isNotEmpty() }?.let { return it }
        if (remainingSec == null) return null
        return Instant.ofEpochMilli(now + remainingSec * 1000L).atZone(ZoneId.systemDefault()).format(ETA_FORMAT)
    }

    private fun remainingMinutes(remainingSec: Int?): Int? =
        remainingSec?.let { (it / 60.0).roundToInt().coerceAtLeast(1) }

    private fun nextManeuver(hub: NavGuidanceHub.Snapshot): String? =
        if (hub.active) maneuverInstruction(hub.maneuverGaode) else null

    /** Range verdict for the remaining distance; null when the distance is unknown or the car has no data. */
    private suspend fun rangeVerdict(remainingKm: Double?): RangeAssessor.RangeVerdict? {
        if (remainingKm == null || remainingKm <= 0.0) return null
        return assessRange(remainingKm)
    }

    @Suppress("TooGenericExceptionCaught") // a failed assessment leaves the range fields null
    private suspend fun assessRange(remainingKm: Double): RangeAssessor.RangeVerdict? = try {
        rangeAssessor.forDistance(remainingKm)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "range assessment failed: ${error.javaClass.simpleName}")
        null
    }

    @Suppress("TooGenericExceptionCaught") // one failing watch tick is logged; the watcher keeps running
    private suspend fun watchLoop() {
        while (true) {
            delay(WATCH_INTERVAL_MS)
            try {
                watchTick()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "route watch failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun watchTick() {
        val now = nowMs()
        val hub = NavGuidanceHub.snapshot(now)
        val facts = hub.routeFacts
        if (!hub.active && !facts.hasData) {
            if (routeActive) endRoute(now)
            return
        }
        val hubFamily = NavGuidanceHub.activeFamily()
        val tracked = state.current().liveForGuidance(now, hubFamily)
        if (!routeActive) {
            routeActive = true
            arrived = false
            destination = null
        }
        family = hubFamily ?: tracked?.guidanceFamily()
        if (hub.maneuverGaode == NavManeuverCodes.GAODE_ARRIVE) arrived = true
        destination = routeDestinationLabel(tracked?.destination, facts.destination) ?: destination
    }

    private fun endRoute(now: Long) {
        routeActive = false
        val label = destination ?: UNKNOWN_DESTINATION
        val wasArrived = arrived
        val endedFamily = family
        arrived = false
        destination = null
        family = null
        events.emitSafely(ConversationEvent.of(ConversationEvents.routeEnded(label, wasArrived), atMs = now))
        clearTrackedRoute(endedFamily)
    }

    private fun clearTrackedRoute(endedFamily: NavGuidanceHub.GuidanceFamily?) {
        val tracked = state.current() ?: return
        if (endedFamily != null && tracked.guidanceFamily() != endedFamily) return
        state.clear()
    }

    /**
     * Model-facing English instruction for a GAODE maneuver code (AV-11), or null when the code
     * is unknown or carries no instruction. Roundabout exits encode the exit number as
     * [NavManeuverCodes.GAODE_ROUNDABOUT_EXIT] plus the exit number.
     */
    private fun maneuverInstruction(code: Int): String? {
        val exitLast = NavManeuverCodes.GAODE_ROUNDABOUT_EXIT + MAX_ROUNDABOUT_EXIT
        if (code in NavManeuverCodes.GAODE_ROUNDABOUT_EXIT..exitLast) {
            val exit = code - NavManeuverCodes.GAODE_ROUNDABOUT_EXIT
            return if (exit in 1..MAX_ROUNDABOUT_EXIT) "take exit $exit from the roundabout" else "leave the roundabout"
        }
        return MANEUVER_INSTRUCTIONS[code]
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0

    companion object {
        /** How often the route-end watcher reads the navdata hub (its guidance updates once a second). */
        const val WATCH_INTERVAL_MS: Long = 1_000L

        /** Destination label used when neither the navdata sources nor the route store knows one. */
        const val UNKNOWN_DESTINATION: String = "unknown destination"

        private const val TAG = "RouteStatusService"
        private const val MAX_ROUNDABOUT_EXIT = 10
        private val ETA_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

        // English instructions for the GAODE maneuver codes. The v1 phrase table was Russian
        // (gaodePhrase) and stays out of the model-facing assistant layer (AV-11).
        private val MANEUVER_INSTRUCTIONS: Map<Int, String> = mapOf(
            NavManeuverCodes.GAODE_LEFT to "turn left",
            NavManeuverCodes.GAODE_RIGHT to "turn right",
            NavManeuverCodes.GAODE_SLIGHT_LEFT to "keep left",
            NavManeuverCodes.GAODE_SLIGHT_RIGHT to "keep right",
            NavManeuverCodes.GAODE_HARD_LEFT to "turn sharp left",
            NavManeuverCodes.GAODE_HARD_RIGHT to "turn sharp right",
            NavManeuverCodes.GAODE_UTURN to "make a U-turn",
            NavManeuverCodes.GAODE_UTURN_RIGHT to "make a U-turn",
            NavManeuverCodes.GAODE_STRAIGHT to "go straight",
            NavManeuverCodes.GAODE_ROUNDABOUT_ENTER to "enter the roundabout",
            NavManeuverCodes.GAODE_WAYPOINT to "via waypoint",
            NavManeuverCodes.GAODE_FERRY to "take the ferry",
            NavManeuverCodes.GAODE_TOLL to "toll road",
            NavManeuverCodes.GAODE_ARRIVE to "arrive at destination",
            NavManeuverCodes.GAODE_TUNNEL to "through the tunnel",
        )
    }
}
