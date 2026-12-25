package com.bydmate.app.ui.debug

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.bydmate.app.assistant.signals.CarSignalsTick
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Check 10 (W-25: H3): a persistent watch that answers whether the unit sleeps when the car is
 * off, how long it stays awake after the car is off, and what it reports after waking
 * (REM-01, HAR-10).
 *
 * The old check only compared anchors saved while the spike screen was visible, so it could not
 * observe a sleep at all. This watch runs in the process from the moment it is armed from the
 * screen and is resumed at process start by the debug-only `SpikeWakeInstaller` provider while it
 * stays armed. It samples the car feed and the clocks once a second:
 *
 * - a **car-off anchor** is kept from the first sample with `powerState == 0` (the car is off);
 * - a **heartbeat anchor** is committed to disk every [HEARTBEAT_MS], so the last moment the
 *   process was awake after the car went off is known even if the unit then sleeps or reboots;
 * - on the first sample after a gap (sleep, reboot, or the process not running), the gap is
 *   classified — the unit slept (elapsed real time advanced but uptime did not), rebooted (elapsed
 *   reset or the boot count changed), or stayed awake (both advanced together) — and one
 *   observation is recorded with the state before the gap, the state after waking, and the
 *   verdict;
 * - every change of `powerState`, READY, gear, belt and the ignition state is appended to the
 *   watch's own event log, so the P → READY off → power off sequence around parking is captured
 *   even while the screen is closed.
 *
 * Bench note: `BenchCar` shifts the sample's `measuredAtElapsedMs` by its simulated gap, so a
 * `signals gapMs=…` command produces the same elapsed jump the watch reads on a sleeping unit.
 */
@Suppress("TooManyFunctions") // one wake-watch object: arm/disarm, sample loop, anchor diffing and observation verdict
internal object HeadUnitSpikeWakeWatch {
    private const val SAMPLE_MS = 1_000L
    private const val HEARTBEAT_MS = 5_000L
    private const val OFF_POWER_STATE = 0
    private const val WAKE_MIN_SLEEP_MS = 5_000L
    private const val GAP_MIN_MS = 60_000L
    private const val MIN_JUDGE_OFF_MS = 120_000L
    /** Awake this long after the car went off, with no gap, counts as "does not sleep". */
    private const val STAYED_AWAKE_MS = 15 * 60_000L
    private const val FRESH_TICK_MS = 5_000L
    private const val MAX_STALE_WAKE_SAMPLES = 30

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var job: Job? = null

    /** Off anchor that already has a verdict, so one off period is not judged as awake afterwards. */
    private var judgedOffElapsedMs: Long? = null
    private var staleWakeSamples = 0

    /** Arms the watch (persisted) and starts its sampling loop in this process. */
    fun arm(context: Context, entry: HeadUnitSpikeEntryPoint) {
        val appContext = context.applicationContext
        HeadUnitSpikeStore.open(appContext).setWatchArmed(true)
        start(appContext, entry)
    }

    /** Disarms the watch and stops the sampling loop; recorded anchors and observations stay. */
    fun disarm(context: Context) {
        val appContext = context.applicationContext
        HeadUnitSpikeStore.open(appContext).setWatchArmed(false)
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    /**
     * Called at process start by the debug-only `SpikeWakeInstaller` provider: restarts the
     * sampling loop when the watch was armed, so the first sample after a quickboot is taken
     * with the spike screen closed.
     */
    fun resumeIfArmed(context: Context) {
        val appContext = context.applicationContext
        if (!HeadUnitSpikeStore.open(appContext).watchArmed()) return
        val entry = runCatching {
            EntryPointAccessors.fromApplication(appContext, HeadUnitSpikeEntryPoint::class.java)
        }.getOrNull() ?: return
        start(appContext, entry)
    }

    /** True while the sampling loop runs in this process. */
    fun isRunning(): Boolean = synchronized(lock) { job?.isActive == true }

    private fun start(appContext: Context, entry: HeadUnitSpikeEntryPoint) {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch { loop(appContext, entry, HeadUnitSpikeStore.open(appContext)) }
        }
    }

    private suspend fun loop(appContext: Context, entry: HeadUnitSpikeEntryPoint, store: HeadUnitSpikeStore) {
        val clock = HeadUnitSpikeClockProbe(appContext)
        var lastSavedAtMs = 0L
        while (currentCoroutineContext().isActive) {
            lastSavedAtMs = runCatching { tick(appContext, entry, store, clock, lastSavedAtMs) }
                .getOrDefault(lastSavedAtMs)
            delay(SAMPLE_MS)
        }
    }

    private fun tick(
        appContext: Context,
        entry: HeadUnitSpikeEntryPoint,
        store: HeadUnitSpikeStore,
        clock: HeadUnitSpikeClockProbe,
        lastSavedAtMs: Long,
    ): Long {
        val carTick = runCatching { entry.carSignalsFeed().latest.value }.getOrNull()
        val sample = sample(appContext, entry, clock, carTick)
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val previous = store.watchAnchor()
        val (merged, offChanged) = withOffAnchor(previous, sample)
        val changes = transitions(previous, merged)
        val observation = previous?.let { wakeObservation(it, merged) }
        // Right after a wake the feed still holds the pre-sleep tick: judge on the first new one.
        val isStale = carTick != null && nowElapsedMs - carTick.measuredAtElapsedMs > FRESH_TICK_MS
        if (observation != null && isStale && staleWakeSamples < MAX_STALE_WAKE_SAMPLES) {
            staleWakeSamples++
            return lastSavedAtMs
        }
        staleWakeSamples = 0
        if (observation != null) judgedOffElapsedMs = previous.offElapsedMs
        appendSampleEvents(store, previous, merged, offChanged, changes)
        if (observation != null) {
            recordObservation(store, sample, observation)
        }
        val shouldSave = previous == null || offChanged || changes.isNotEmpty() || observation != null ||
            nowElapsedMs - lastSavedAtMs >= HEARTBEAT_MS
        if (shouldSave) {
            store.saveWatchAnchor(merged)
        }
        return if (shouldSave) nowElapsedMs else lastSavedAtMs
    }

    /** Writes the timeline entries of one sample: watch start, off-anchor change and field changes. */
    private fun appendSampleEvents(
        store: HeadUnitSpikeStore,
        previous: SpikeWatchAnchor?,
        merged: SpikeWatchAnchor,
        offChanged: Boolean,
        changes: List<Pair<String, String>>,
    ) {
        val events = ArrayList<Pair<String, String>>()
        if (previous == null) events += "watch" to "start ${merged.describe()}"
        if (offChanged) {
            val detail = if (merged.offElapsedMs != null) {
                "off anchor elapsedMs=${merged.elapsedMs} power=${merged.powerState}"
            } else {
                "off cleared power=${merged.powerState} lastPower=${previous?.powerState}"
            }
            events += "off" to detail
        }
        for ((source, detail) in events + changes) {
            store.appendWatchEvent(SpikeTimelineEvent(merged.wallMs, merged.elapsedMs, source, detail))
        }
    }

    private fun recordObservation(store: HeadUnitSpikeStore, sample: SpikeWatchAnchor, observation: SpikeWakeObservation) {
        val text = observation.describe()
        store.saveLastWake(SpikeWakeSnapshot(sample.wallMs, observation.verdict, text))
        store.addResult("10 wake", text, observation.verdict, sample.wallMs)
        store.appendWatchEvent(
            SpikeTimelineEvent(
                sample.wallMs,
                sample.elapsedMs,
                "wake",
                "verdict=${observation.verdict.name} sleepMs=${observation.sleepMs} " +
                    "rebooted=${observation.rebooted} awakeAfterOffMs=${observation.awakeAfterOffMs} " +
                    "offGapMs=${observation.offGapMs} reason=${observation.reason}",
            ),
        )
    }

    private fun sample(
        appContext: Context,
        entry: HeadUnitSpikeEntryPoint,
        clock: HeadUnitSpikeClockProbe,
        tick: CarSignalsTick?,
    ): SpikeWatchAnchor {
        val systemElapsedMs = SystemClock.elapsedRealtime()
        val clockState = clock.read()
        val data = tick?.data
        // BenchCar shifts measuredAtElapsedMs by its simulated gap; on the car the offset is 0.
        val benchOffsetMs = tick?.let { (it.measuredAtElapsedMs - systemElapsedMs).coerceAtLeast(0L) } ?: 0L
        val ignition = runCatching { entry.ignitionSource() }.getOrNull()
        return SpikeWatchAnchor(
            wallMs = clockState.nowMs,
            elapsedMs = clockState.elapsedMs + benchOffsetMs,
            uptimeMs = clockState.uptimeMs,
            bootCount = bootCount(appContext),
            powerState = data?.powerState,
            gear = data?.gear,
            belt = data?.seatbeltFL,
            ignitionReady = ignition?.let { runCatching { it.driveReady.value }.getOrNull() },
            ignitionPowered = ignition?.let { runCatching { it.powered.value }.getOrNull() },
            ignitionPower = ignition?.let { runCatching { it.powerState.value.name }.getOrNull() },
            zone = clockState.timeZoneId,
            offsetMs = clockState.offsetMs,
        )
    }

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    /**
     * Carries the car-off anchor across samples: set at the first sample with `powerState == 0`,
     * kept while the car stays off, cleared once a sample reports a non-zero `powerState`. A
     * missing `powerState` (null) leaves the anchor as it was.
     */
    private fun withOffAnchor(previous: SpikeWatchAnchor?, sample: SpikeWatchAnchor): Pair<SpikeWatchAnchor, Boolean> {
        val isOff = sample.powerState == OFF_POWER_STATE
        val isOn = sample.powerState != null && sample.powerState != OFF_POWER_STATE
        val previousOff = previous?.offElapsedMs
        val (offElapsed, offWall, changed) = when {
            isOff && previousOff == null -> Triple(sample.elapsedMs, sample.wallMs, true)
            isOff -> Triple(previousOff, previous?.offWallMs, false)
            isOn -> Triple(null, null, previousOff != null)
            else -> Triple(previousOff, previous?.offWallMs, false)
        }
        return sample.copy(offElapsedMs = offElapsed, offWallMs = offWall) to changed
    }

    private fun transitions(previous: SpikeWatchAnchor?, sample: SpikeWatchAnchor): List<Pair<String, String>> {
        if (previous == null) return emptyList()
        val list = ArrayList<Pair<String, String>>()
        if (previous.powerState != sample.powerState) {
            list += "power" to "${previous.powerState} -> ${sample.powerState}"
        }
        if (previous.ignitionReady != sample.ignitionReady) {
            list += "ready" to "${previous.ignitionReady} -> ${sample.ignitionReady}"
        }
        if (previous.ignitionPowered != sample.ignitionPowered) {
            list += "powered" to "${previous.ignitionPowered} -> ${sample.ignitionPowered}"
        }
        if (previous.ignitionPower != sample.ignitionPower) {
            list += "ignition" to "${previous.ignitionPower} -> ${sample.ignitionPower}"
        }
        if (previous.gear != sample.gear) {
            list += "gear" to "${previous.gear} -> ${sample.gear}"
        }
        if (previous.belt != sample.belt) {
            list += "belt" to "${previous.belt} -> ${sample.belt}"
        }
        return list
    }

    /**
     * Classifies the span between [previous] and [sample]; null when the span is an ordinary
     * sampling interval (no sleep, reboot or missing process), unless the car has now been off for
     * [STAYED_AWAKE_MS] with the unit awake, which is reported once per off period.
     */
    private fun wakeObservation(previous: SpikeWatchAnchor, sample: SpikeWatchAnchor): SpikeWakeObservation? {
        val elapsedDelta = sample.elapsedMs - previous.elapsedMs
        val wallDelta = sample.wallMs - previous.wallMs
        val uptimeDelta = sample.uptimeMs - previous.uptimeMs
        val rebooted = isRebooted(previous, sample, elapsedDelta)
        val sleepMs = if (rebooted) 0L else (elapsedDelta - uptimeDelta).coerceAtLeast(0L)
        val offElapsed = previous.offElapsedMs
        val isGap = isGap(rebooted, elapsedDelta, wallDelta, sleepMs)
        val isLongAwake = !isGap && isStayedAwakeDue(offElapsed, sample)
        if (!isGap && !isLongAwake) return null
        val offGapMs = if (rebooted) wallDelta.coerceAtLeast(0L) else maxOf(elapsedDelta, wallDelta)
        // When the unit slept, the last moment it was known awake is the previous heartbeat;
        // the wake sample is after the sleep gap and would count the sleep as awake time.
        val stayedAwake = isLongAwake ||
            (!rebooted && sleepMs == 0L && sample.powerState == OFF_POWER_STATE)
        val lastAwakeElapsed = if (stayedAwake) sample.elapsedMs else previous.elapsedMs
        val awakeAfterOffMs = offElapsed?.let { (lastAwakeElapsed - it).coerceAtLeast(0L) }
        val observation = SpikeWakeObservation(
            detectedWallMs = sample.wallMs,
            previousWallMs = previous.wallMs,
            previousElapsedMs = previous.elapsedMs,
            previousUptimeMs = previous.uptimeMs,
            wallDeltaMs = wallDelta,
            elapsedDeltaMs = elapsedDelta,
            uptimeDeltaMs = uptimeDelta,
            sleepMs = sleepMs,
            rebooted = rebooted,
            bootCountBefore = previous.bootCount,
            bootCountAfter = sample.bootCount,
            offGapMs = offGapMs,
            awakeAfterOffMs = awakeAfterOffMs,
            lastPowerState = previous.powerState,
            lastGear = previous.gear,
            lastBelt = previous.belt,
            lastIgnitionReady = previous.ignitionReady,
            lastIgnitionPowered = previous.ignitionPowered,
            wakePowerState = sample.powerState,
            wakeGear = sample.gear,
            wakeBelt = sample.belt,
            wakeIgnitionReady = sample.ignitionReady,
            wakeIgnitionPowered = sample.ignitionPowered,
            wakeIgnitionPower = sample.ignitionPower,
            wakeZone = sample.zone,
            wakeOffsetMs = sample.offsetMs,
            verdict = SpikeVerdict.CANNOT_MEASURE,
            reason = "",
        )
        val (verdict, reason) = judge(observation, isLongAwake)
        return observation.copy(verdict = verdict, reason = reason)
    }

    /** Verdict and reason of the gap or long-awake span described by [observation]. */
    private fun judge(observation: SpikeWakeObservation, isLongAwake: Boolean): Pair<SpikeVerdict, String> =
        when {
            observation.awakeAfterOffMs == null -> SpikeVerdict.CANNOT_MEASURE to "the car was not seen off before the gap"
            isLongAwake -> SpikeVerdict.FAIL to
                "unit stayed awake after the car was off (no sleep or reboot for ${observation.awakeAfterOffMs} ms)"
            observation.rebooted -> SpikeVerdict.PASS to
                "unit rebooted (bootCount ${observation.bootCountBefore}->${observation.bootCountAfter}, " +
                    "elapsedDelta=${observation.elapsedDeltaMs}): it did not stay awake"
            observation.sleepMs >= WAKE_MIN_SLEEP_MS -> SpikeVerdict.PASS to
                "unit slept (elapsed advanced ${observation.elapsedDeltaMs} ms, uptime only ${observation.uptimeDeltaMs} ms)"
            observation.offGapMs < MIN_JUDGE_OFF_MS -> SpikeVerdict.CANNOT_MEASURE to "gap too short to judge (${observation.offGapMs} ms)"
            else -> SpikeVerdict.FAIL to
                "unit stayed awake after the car was off " +
                    "(elapsed and uptime advanced together for ${observation.offGapMs} ms)"
        }

    private fun isStayedAwakeDue(offElapsed: Long?, sample: SpikeWatchAnchor): Boolean =
        offElapsed != null &&
            offElapsed != judgedOffElapsedMs &&
            sample.powerState == OFF_POWER_STATE &&
            sample.elapsedMs - offElapsed >= STAYED_AWAKE_MS

    private fun isRebooted(previous: SpikeWatchAnchor, sample: SpikeWatchAnchor, elapsedDelta: Long): Boolean {
        val bootChanged = previous.bootCount >= 0 && sample.bootCount >= 0 && previous.bootCount != sample.bootCount
        return bootChanged || elapsedDelta < 0L
    }

    private fun isGap(rebooted: Boolean, elapsedDelta: Long, wallDelta: Long, sleepMs: Long): Boolean {
        if (rebooted) return true
        val clockGap = elapsedDelta >= GAP_MIN_MS || wallDelta >= GAP_MIN_MS
        return clockGap || sleepMs >= WAKE_MIN_SLEEP_MS
    }
}
