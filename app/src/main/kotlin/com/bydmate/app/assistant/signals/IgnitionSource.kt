package com.bydmate.app.assistant.signals

import android.os.SystemClock
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.remote.DiParsData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** An ignition transition published on [IgnitionSource.edges]. */
enum class IgnitionEdge {
    /** `driveReady` came on and held for the minimum start hold; counts as a new start. */
    START,

    /** `powered` went off and stayed off or the quickboot shutdown marker fired. */
    OFF,
}

/** One ignition edge and the wall-clock time it was observed. */
data class IgnitionTransition(val edge: IgnitionEdge, val atWallMs: Long)

/** Result of applying one snapshot to [IgnitionSource.onTick]. */
data class IgnitionSignals(
    val driveReady: Boolean,
    val powered: Boolean,
    val start: Boolean,
    val off: Boolean,
    /** Three-state car power after this snapshot (D-10). */
    val powerState: PowerState = PowerState.UNKNOWN,
)

/**
 * Car ignition state with the two "on" meanings of Section 4.8.6:
 *
 * - [driveReady] uses the trip semantics supplied by [driveReadyProvider] (EV `powerState == 2`,
 *   DM-i [com.bydmate.app.data.trips.HybridIgnitionEdge], null fallback): it drives car start,
 *   the briefing, park and the car-start reminders. It also drops on the first sample that shows
 *   READY or power going off, ahead of the DM-i edge's 90 s silence window, so park can speak
 *   while the driver is still seated; trip recording is not affected;
 * - [powered] uses the session semantics (`powerState >= 1`): its falling edge is "car off"
 *   (AV-16 clearing, pending reminder delivery, the last-off time). It is true only for
 *   [PowerState.ON] callers.
 * - [powerState] is the three-state view (D-10): ON, OFF, or UNKNOWN when the car reports no
 *   `powerState` and [motionEvidence] is false. UNKNOWN never counts as off. A sample gap
 *   longer than [POWER_SAMPLE_GAP_MS] (2 h) counts as off then on, and a counted START is
 *   limited to one per power-on cycle, so READY dropping while power stays on is not a new drive.
 *
 * `driveReady` turns off immediately and on only after it held for [START_HOLD_MS] (3 s). A start
 * counts when it is a fresh drive after a cold start (first on this uptime with a last-on older
 * than [COLD_START_GAP_MS] or a quickboot wake since) or any later on in the same uptime once a
 * start was recorded or a real off was persisted; a process restart mid-drive therefore produces
 * no start. `powered` turns on immediately and
 * off only after it stayed off for [OFF_HOLD_MS] (10 s) or the quickboot shutdown marker fired;
 * the last-off wall time is persisted through [storeLastOff], and the same instant on the
 * phone-aligned clock ([phoneOffsetMs], null while unknown) through [storeLastOffPhone]. After a
 * slept-through off both stamps are those of the last sample before the gap, so the off period has
 * its real length and what the phone posted during it counts as new. A START that fires on the same tick
 * as the powered-off hold would complete suppresses that OFF edge until the next off tick
 * ([IgnitionEdge.START] takes precedence).
 *
 * The last-on time is seeded at [start] from [lastOnAt] and the persisted last-state row's `onTs`
 * (never its periodic `ts` heartbeat) and persisted through [storeLastOn] at a counted start, on
 * the OFF clamp, and at most every [LAST_ON_STORE_INTERVAL_MS] while [powered] is on (never after
 * the OFF edge, even if `driveReady` lingers). The cold-start rule compares against the seeded
 * value only; live tracking while [powered] never moves it, so the first `driveReady` transition
 * of an uptime still sees the persisted last-on. That first-on evaluation consumes the baseline:
 * later transitions count only when a start was recorded or a real off was persisted.
 * [lastBootAt] is a real-boot timestamp only, so a
 * process start without a boot does not look like a quickboot wake. [lastOffAt]/[storeLastOff]
 * persist the last-off time through [com.bydmate.app.assistant.core.AssistantSettings.lastOffAtMs]
 * (excluded from backup).
 */
@Suppress("LongParameterList") // one signal or persistence seam per clock/callback for cold-start tests
class IgnitionSource(
    private val driveReadyProvider: (DiParsData) -> Boolean,
    private val lastOffAt: () -> Long? = { null },
    private val storeLastOff: (Long) -> Unit = {},
    private val quickBootOffNow: () -> Boolean = { false },
    private val lastBootAt: () -> Long = { 0L },
    private val nowWall: () -> Long = System::currentTimeMillis,
    private val lastOnAt: () -> Long? = { null },
    private val storeLastOn: (Long) -> Unit = {},
    private val motionEvidence: () -> Boolean = { false },
    private val phoneOffsetMs: () -> Long? = { null },
    private val storeLastOffPhone: (Long?) -> Unit = {},
) {
    private val lock = Any()

    private val _driveReady = MutableStateFlow(false)

    /** Debounced trip-semantics ignition; see the class KDoc for the hold rules. */
    val driveReady: StateFlow<Boolean> = _driveReady.asStateFlow()

    private val _powered = MutableStateFlow(false)

    /** Session-semantics car power (`powerState >= 1`), debounced off for [OFF_HOLD_MS]. */
    val powered: StateFlow<Boolean> = _powered.asStateFlow()

    private val _powerState = MutableStateFlow(PowerState.UNKNOWN)

    /** Three-state car power (D-10); [PowerState.UNKNOWN] until a usable sample arrives. */
    val powerState: StateFlow<PowerState> = _powerState.asStateFlow()

    // Replay the latest edge so the tracker (created after IgnitionSource started its collector)
    // cannot miss a transition emitted during startup.
    private val _edges = MutableSharedFlow<IgnitionTransition>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** [IgnitionEdge.START] and [IgnitionEdge.OFF] transitions in order; the latest is replayed. */
    val edges: SharedFlow<IgnitionTransition> = _edges.asSharedFlow()

    private var driveReadyOnSinceElapsedMs: Long? = null
    private var poweredOffSinceElapsedMs: Long? = null
    private var lastOnAtWallMs: Long = 0L
    private var lastTickElapsedMs: Long? = null
    private var lastTickWallMs: Long? = null

    // READY or power was seen going off after READY had been reported, and the car has shown no
    // sign of running since.
    private var readyDropped = false
    private var readyPowerSeen = false

    // One counted START per power-on cycle: a READY drop and re-rise while power stays on is
    // not a new drive (D-10, HAR-10).
    private var startCountedForPower = false

    // Seeded last-on baseline for the cold-start rule. Live powered tracking below must not move
    // it: the ticks before a `driveReady` hold completes would otherwise overwrite it with the
    // current wall time and the first on of an uptime would never count as a start. Consumed by
    // the first-on evaluation; later rises compare the persisted last-off against its snapshot.
    private var seededLastOnWallMs: Long = 0L
    private var lastStoredOnWallMs: Long = 0L
    private var startRecordedThisUptime: Boolean = false
    private var firstOnEvaluated: Boolean = false
    private var lastOffAtFirstOnMs: Long = 0L
    private var offSinceFirstOn: Boolean = false

    /** Seeds the last-on wall time from persistent state (last_state row or reconcile). */
    fun seedLastOnWall(atWallMs: Long) {
        synchronized(lock) {
            if (atWallMs > seededLastOnWallMs) seededLastOnWallMs = atWallMs
            if (atWallMs > lastOnAtWallMs) lastOnAtWallMs = atWallMs
        }
    }

    fun isDriveReady(): Boolean = driveReady.value

    fun isPowered(): Boolean = powered.value

    /**
     * True while the car reports power off but [powered] is still inside its off hold. The hold
     * can outlast the idle polling interval, so nothing should be spoken during it.
     */
    fun isPoweringOff(): Boolean = synchronized(lock) {
        poweredOffSinceElapsedMs != null && !_driveReady.value
    }

    /**
     * Seeds the last-on wall time from persistent state (the settings last-on value or the
     * last-state row's `onTs`) and then applies every [CarSignalsFeed.ticks] snapshot. The
     * collector lives in [scope] for the process lifetime; the suspend DAO read runs inside it
     * before the replayed tick is collected. The row's `ts` heartbeat is deliberately not used:
     * a heartbeat continues while the unit sleeps.
     */
    fun start(scope: CoroutineScope, feed: CarSignalsFeed, lastStateDao: LastStateDao? = null) {
        runCatching { lastOnAt() }.getOrNull()?.let(::seedLastOnWall)
        scope.launch {
            runCatching { lastStateDao?.getCurrent() }.getOrNull()?.onTs?.let(::seedLastOnWall)
            feed.ticks.collect { tick ->
                onTick(tick.data, tick.measuredAtElapsedMs, tick.receivedAtWallMs)
            }
        }
    }

    /**
     * Applies one snapshot at [measuredAtElapsedMs] (monotonic, [SystemClock.elapsedRealtime]) and
     * [wallMs]. Returns the resulting state and whether a START or OFF edge fired on this tick.
     * Public so a test can drive the ignition rules without the polling loop.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // one linear tick pass: debounce, persist last-on/off
    fun onTick(data: DiParsData, measuredAtElapsedMs: Long, wallMs: Long = nowWall()): IgnitionSignals {
        val providerReady = driveReadyProvider(data)
        val rawPower = classifyPower(data)
        var start = false
        var off = false
        var offSeenAtWallMs = wallMs
        var persistLastOn: Long? = null
        val transitions = mutableListOf<IgnitionTransition>()
        synchronized(lock) {
            updateReadyDroppedLocked(data)
            val rawDriveReady = providerReady && !readyDropped
            val previousElapsed = lastTickElapsedMs
            val previousWall = lastTickWallMs
            lastTickElapsedMs = measuredAtElapsedMs
            lastTickWallMs = wallMs
            if (previousElapsed != null && measuredAtElapsedMs - previousElapsed > POWER_SAMPLE_GAP_MS) {
                // The unit slept through an off: count it as off, then evaluate this sample as a
                // fresh on (D-10, HAR-10).
                val wasOn = _powered.value || _powerState.value == PowerState.ON
                if (wasOn) {
                    off = true
                    offSeenAtWallMs = previousWall ?: wallMs
                    offSinceFirstOn = true
                    transitions += IgnitionTransition(IgnitionEdge.OFF, wallMs)
                    _powered.value = false
                    _powerState.value = PowerState.OFF
                }
                poweredOffSinceElapsedMs = null
                if (_driveReady.value) _driveReady.value = false
                driveReadyOnSinceElapsedMs = if (rawDriveReady) measuredAtElapsedMs - START_HOLD_MS else null
                startCountedForPower = false
            }

            when (rawPower) {
                PowerState.ON -> {
                    poweredOffSinceElapsedMs = null
                    if (!_powered.value) {
                        _powered.value = true
                        startCountedForPower = false
                    }
                    _powerState.value = PowerState.ON
                }
                PowerState.UNKNOWN -> {
                    // Unknown never counts as off and keeps powered at its last known value (D-10).
                    _powerState.value = PowerState.UNKNOWN
                    poweredOffSinceElapsedMs = null
                }
                PowerState.OFF -> Unit // debounced below, after a START on the same tick wins
            }

            if (rawDriveReady) {
                val onSince = driveReadyOnSinceElapsedMs
                    ?: measuredAtElapsedMs.also { driveReadyOnSinceElapsedMs = it }
                if (!_driveReady.value && measuredAtElapsedMs - onSince >= START_HOLD_MS) {
                    _driveReady.value = true
                    if (!startCountedForPower) {
                        startCountedForPower = true
                        if (countsAsStartLocked(wallMs)) {
                            lastOnAtWallMs = maxOf(lastOnAtWallMs, wallMs)
                            persistLastOn = lastOnAtWallMs
                            lastStoredOnWallMs = lastOnAtWallMs
                            startRecordedThisUptime = true
                            start = true
                        }
                    }
                }
            } else {
                driveReadyOnSinceElapsedMs = null
                if (_driveReady.value) _driveReady.value = false
            }

            if (rawPower == PowerState.OFF) {
                if (_powered.value && !start) {
                    val offSince = poweredOffSinceElapsedMs
                        ?: measuredAtElapsedMs.also { poweredOffSinceElapsedMs = it }
                    if (quickBootOffNow() || measuredAtElapsedMs - offSince >= OFF_HOLD_MS) {
                        _powered.value = false
                        _powerState.value = PowerState.OFF
                        poweredOffSinceElapsedMs = null
                        offSinceFirstOn = true
                        off = true
                    }
                } else if (_powered.value) {
                    // START wins the tick: keep powered on and restart its off hold next tick.
                    poweredOffSinceElapsedMs = null
                } else {
                    _powerState.value = PowerState.OFF
                    poweredOffSinceElapsedMs = null
                }
            }

            // Track last-on while the session is powered or at a counted start only: on DM-i
            // `driveReady` can linger for up to 90 s after `powered` fell, and refreshing after
            // the OFF edge would persist a last-on later than last-off.
            if (_powered.value && wallMs > lastOnAtWallMs) {
                lastOnAtWallMs = wallMs
                if (wallMs - lastStoredOnWallMs >= LAST_ON_STORE_INTERVAL_MS) {
                    lastStoredOnWallMs = wallMs
                    persistLastOn = wallMs
                }
            }
            if (off && lastOnAtWallMs > wallMs) {
                lastOnAtWallMs = wallMs
                lastStoredOnWallMs = wallMs
                persistLastOn = wallMs
            }

            if (start) transitions += IgnitionTransition(IgnitionEdge.START, wallMs)
        }
        // Stored before the edges go out: a collector of the OFF edge reads when the car went off.
        if (off) {
            storeLastOff(offSeenAtWallMs)
            storeLastOffPhone(phoneOffsetMs()?.let { offSeenAtWallMs + it })
        }
        transitions.forEach { _edges.tryEmit(it) }
        persistLastOn?.let { storeLastOn(it) }
        return IgnitionSignals(_driveReady.value, _powered.value, start, off, _powerState.value)
    }

    /**
     * Tracks a READY or power drop the DM-i edge would only report after its silence window: once
     * `powerState` 2 was seen, a non-2 sample with the engine stopped and the car standing counts
     * as off until the car shows it is running again. A `powerState` that never reports 2 is not
     * trusted and changes nothing.
     */
    private fun updateReadyDroppedLocked(data: DiParsData) {
        val running = (data.engineRpm ?: 0) > 0 || (data.speed ?: 0) > 0
        if (data.powerState == POWER_STATE_READY) {
            readyPowerSeen = true
            readyDropped = false
        } else if (running) {
            readyDropped = false
        } else if (data.powerState != null && readyPowerSeen) {
            readyDropped = true
        }
    }

    /** Raw power sample of [data]: a missing `powerState` falls back to [motionEvidence] (D-10). */
    private fun classifyPower(data: DiParsData): PowerState {
        val reported = data.powerState
        if (reported == null) return if (motionEvidence()) PowerState.ON else PowerState.UNKNOWN
        return if (reported >= 1) PowerState.ON else PowerState.OFF
    }

    /**
     * Cold-start rule (Section 4.8.6): the first on of this uptime counts when the seeded last-on
     * time is absent or older than [COLD_START_GAP_MS], the car was seen off since the last on,
     * or a boot happened after the last on (quickboot wake). That first evaluation consumes the
     * seeded baseline; a later on counts only when a start was already recorded in this uptime or
     * a real off was persisted since the first on. The first-on comparison uses
     * [seededLastOnWallMs], not the live-tracked [lastOnAtWallMs].
     */
    private fun countsAsStartLocked(wallMs: Long): Boolean {
        if (startRecordedThisUptime) return true
        val lastOff = lastOffAt() ?: 0L
        if (firstOnEvaluated) return offSinceFirstOn || lastOff > lastOffAtFirstOnMs
        firstOnEvaluated = true
        offSinceFirstOn = false
        lastOffAtFirstOnMs = lastOff
        val lastOn = maxOf(seededLastOnWallMs, lastOff)
        if (lastOn == 0L) return true
        if (lastOff > seededLastOnWallMs) return true
        if (wallMs - lastOn > COLD_START_GAP_MS) return true
        return lastBootAt() > lastOn
    }

    companion object {
        /** `driveReady` off/unknown to on must hold at least this long to count as on. */
        const val START_HOLD_MS = 3_000L

        /** `powered` must stay off at least this long before the OFF edge fires. */
        const val OFF_HOLD_MS = 10_000L

        /** A last-on older than this is a cold start on the first on after a process start. */
        const val COLD_START_GAP_MS = 10 * 60_000L

        /** Persist last-on at most this often while powered; starts and offs persist immediately. */
        const val LAST_ON_STORE_INTERVAL_MS = 15_000L

        /** A gap between samples longer than this counts as off, then on (D-10). */
        const val POWER_SAMPLE_GAP_MS = 2 * 60 * 60_000L

        /** `powerState` value of a car in READY. */
        private const val POWER_STATE_READY = 2
    }
}
