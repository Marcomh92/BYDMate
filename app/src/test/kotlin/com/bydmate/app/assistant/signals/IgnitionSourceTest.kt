package com.bydmate.app.assistant.signals

import android.content.Context
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.testkit.FakeIgnitionSource
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.trips.HybridIgnitionEdge
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.di.AssistantV3InitiativeModule
import com.bydmate.app.domain.tracker.TripTracker
import com.bydmate.app.phonelink.LinkClockSync
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import javax.inject.Provider
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * P8-U1 ignition rules (plan Section 4.8.6): EV `powerState` 1 vs 2, null fallbacks, the DM-i
 * edge, cold start, process restart mid-drive, quickboot and the 3 s minimum hold.
 */
class IgnitionSourceTest {

    private fun evSource(
        lastOffMs: Long? = null,
        lastOnSeedMs: Long? = null,
        lastBootMs: Long = 0L,
    ) = FakeIgnitionSource(
        driveReadyProvider = FakeIgnitionSource.evProvider,
        lastOffMs = lastOffMs,
        lastOnSeedMs = lastOnSeedMs,
        lastBootMs = lastBootMs,
    )

    private fun tick(source: IgnitionSource, elapsedMs: Long, wallMs: Long, data: DiParsData) =
        source.onTick(data, elapsedMs, wallMs)

    /** Drives an EV source to drive-ready with a 3 s hold and returns the ready tick result. */
    private fun driveToReady(source: IgnitionSource, startWallMs: Long): IgnitionSignals {
        tick(source, 0L, startWallMs, fakeDiPars(powerState = 2))
        tick(source, 1_000L, startWallMs + 1_000L, fakeDiPars(powerState = 2))
        return tick(source, IgnitionSource.START_HOLD_MS, startWallMs + 3_000L, fakeDiPars(powerState = 2))
    }

    @Test
    fun `powerState 1 is powered but never drive-ready on EV`() {
        val fake = evSource()
        tick(fake.source, 0L, 10_000L, fakeDiPars(powerState = 1))
        val signals = tick(fake.source, 10_000L, 20_000L, fakeDiPars(powerState = 1))

        assertTrue(signals.powered)
        assertFalse(signals.driveReady)
        assertFalse(signals.start)
        assertTrue(fake.source.isPowered())
        assertFalse(fake.source.isDriveReady())
    }

    @Test
    fun `powerState 2 becomes drive-ready only after the three second hold`() {
        // Regression test for BUG-044 (FIXED): powered last-on tracking must not overwrite the
        // seeded last-on before the cold-start check, so the first-ever on counts as a start.
        // See: known_issues/fixed/BUG-044-ignition-cold-start-defeated-by-last-on-tracking.md
        val fake = evSource()

        val early = tick(fake.source, 0L, 10_000L, fakeDiPars(powerState = 2))
        assertFalse(early.driveReady)
        val justShort = tick(fake.source, 2_999L, 12_999L, fakeDiPars(powerState = 2))
        assertFalse("2.999s must not count as on", justShort.driveReady)
        assertFalse(justShort.start)

        val ready = tick(fake.source, 3_000L, 13_000L, fakeDiPars(powerState = 2))
        assertTrue(ready.driveReady)
        assertTrue(ready.powered)
        assertTrue("first-ever on counts as a start", ready.start)
    }

    @Test
    fun `a flicker shorter than the hold never becomes drive-ready`() {
        val fake = evSource()
        tick(fake.source, 0L, 10_000L, fakeDiPars(powerState = 2))
        tick(fake.source, 1_000L, 11_000L, fakeDiPars(powerState = 0))
        val signals = tick(fake.source, 5_000L, 15_000L, fakeDiPars(powerState = 2))

        assertFalse(signals.driveReady)
        assertFalse(signals.start)
    }

    @Test
    fun `drive-ready falls off immediately while powered needs the off hold`() {
        val fake = evSource()
        driveToReady(fake.source, 100_000L)

        val offAt = tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 0))
        assertFalse(offAt.driveReady)
        assertTrue("powered off is debounced", offAt.powered)
        assertFalse(offAt.off)

        val stillHeld = tick(fake.source, 13_999L, 113_999L, fakeDiPars(powerState = 0))
        assertFalse(stillHeld.off)
        val off = tick(fake.source, 14_000L, 114_000L, fakeDiPars(powerState = 0))
        assertTrue(off.off)
        assertFalse(off.powered)
        assertEquals(listOf(114_000L), fake.storedLastOff)
    }

    @Test
    fun `null powerState is neither powered nor drive-ready`() {
        val fake = evSource()
        val signals = tick(fake.source, 10_000L, 20_000L, fakeDiPars(powerState = null))

        assertFalse(signals.powered)
        assertFalse(signals.driveReady)
        assertFalse(signals.start)
        assertFalse(signals.off)
    }

    @Test
    fun `cold start with no last-on history counts the first on as a start`() {
        val fake = evSource(lastOnSeedMs = null)
        val signals = driveToReady(fake.source, 1_000_000L)

        assertTrue("first-ever on must fire the start edge, not only persist last-on", signals.start)
        assertTrue(fake.storedLastOn.isNotEmpty())
    }

    @Test
    fun `a second start in the same uptime counts after a real off`() {
        val fake = evSource()
        val first = driveToReady(fake.source, 100_000L)
        assertTrue(first.start)

        // Real off: powered falls after the 10 s hold and persists the last-off.
        tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 0))
        val off = tick(fake.source, 14_000L, 114_000L, fakeDiPars(powerState = 0))
        assertTrue(off.off)
        assertEquals(listOf(114_000L), fake.storedLastOff)

        // On again in the same uptime: a fresh 3 s hold, then a second START.
        tick(fake.source, 15_000L, 115_000L, fakeDiPars(powerState = 2))
        val justShort = tick(fake.source, 17_999L, 117_999L, fakeDiPars(powerState = 2))
        assertFalse(justShort.driveReady)
        assertFalse(justShort.start)
        val second = tick(fake.source, 18_000L, 118_000L, fakeDiPars(powerState = 2))
        assertTrue(second.driveReady)
        assertTrue("on after a real off in the same uptime counts as a new start", second.start)
    }

    @Test
    fun `process restart mid-drive does not count a new start`() {
        // Last-on is recent (seeded from the persisted row), no boot since, no off since:
        // the restart sees an already-running drive, so driveReady turns on without START.
        val fake = evSource(lastOnSeedMs = 1_900_000L, lastBootMs = 1_000_000L)
        tick(fake.source, 0L, 2_000_000L, fakeDiPars(powerState = 2))
        val signals = tick(fake.source, 3_000L, 2_003_000L, fakeDiPars(powerState = 2))

        assertTrue(signals.driveReady)
        assertFalse("mid-drive restart must not replay a start", signals.start)
    }

    @Test
    fun `mid-drive restart re-rise past the cold gap does not reuse the seeded baseline but a real off counts`() {
        // Seeded baseline consumed by the first on: a later driveReady re-rise more than the
        // 10 min cold gap after the seeded last-on must NOT fire a spurious START (the baseline
        // is not re-compared). A real off->on afterwards counts, because the off persisted a
        // new last-off after the first-on snapshot.
        val fake = evSource(lastOnSeedMs = 1_900_000L, lastBootMs = 1_000_000L)
        tick(fake.source, 0L, 2_000_000L, fakeDiPars(powerState = 2))
        val firstOn = tick(fake.source, 3_000L, 2_003_000L, fakeDiPars(powerState = 2))
        assertTrue(firstOn.driveReady)
        assertFalse(firstOn.start)

        // driveReady drops and re-rises at a wall time >10 min past the seeded last-on,
        // without any persisted off in between.
        tick(fake.source, 4_000L, 2_004_000L, fakeDiPars(powerState = 0))
        tick(fake.source, 5_000L, 2_504_000L, fakeDiPars(powerState = 2))
        val reRise = tick(fake.source, 8_000L, 2_507_000L, fakeDiPars(powerState = 2))
        assertTrue(reRise.driveReady)
        assertFalse("seeded baseline is consumed; a bare re-rise must not count as a start", reRise.start)

        // A real off persists a new last-off; the next on is a genuine new start.
        tick(fake.source, 9_000L, 2_508_000L, fakeDiPars(powerState = 0))
        val off = tick(fake.source, 19_000L, 2_518_000L, fakeDiPars(powerState = 0))
        assertTrue(off.off)
        assertEquals(listOf(2_518_000L), fake.storedLastOff)

        tick(fake.source, 20_000L, 2_519_000L, fakeDiPars(powerState = 2))
        val secondOn = tick(fake.source, 23_000L, 2_522_000L, fakeDiPars(powerState = 2))
        assertTrue(secondOn.driveReady)
        assertTrue("on after a persisted real off counts as a start", secondOn.start)
    }

    @Test
    fun `D10 two READY samples hours apart count one off and one start`() {
        val fake = evSource()
        val first = driveToReady(fake.source, 100_000L)
        assertTrue(first.start)

        // The unit sleeps through an off: the next sample lands more than the 2 h sample
        // gap later, still READY. That is exactly one Off edge and one fresh Start edge,
        // not one continuous drive and not two starts.
        val gapElapsed = IgnitionSource.START_HOLD_MS + IgnitionSource.POWER_SAMPLE_GAP_MS + 1_000L
        val wall = 100_000L + IgnitionSource.POWER_SAMPLE_GAP_MS + 4_000L
        val woke = tick(fake.source, gapElapsed, wall, fakeDiPars(powerState = 2))
        assertTrue("the slept-through off counts", woke.off)
        assertTrue("the wake sample counts as a new start", woke.start)
        assertTrue(woke.powered)
        assertTrue(woke.driveReady)
        assertEquals(
            "off is stamped at the last sample before the gap, so the off period keeps its real length",
            listOf(100_000L + IgnitionSource.START_HOLD_MS),
            fake.storedLastOff,
        )

        // The following ordinary sample is neither a second off nor a second start.
        val next = tick(fake.source, gapElapsed + 1_000L, wall + 1_000L, fakeDiPars(powerState = 2))
        assertFalse(next.off)
        assertFalse("one start per wake, not one per sample", next.start)
    }

    @Test
    fun `D10 null powerState mid-drive is unknown and never counts off or a new start`() {
        val fake = evSource()
        val ready = driveToReady(fake.source, 100_000L)
        assertTrue(ready.start)

        // One glitchy null sample while powered and drive-ready: unknown keeps the last
        // known powered value and fires neither edge.
        val glitch = tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = null))
        assertTrue("unknown never counts as off", glitch.powered)
        assertFalse(glitch.off)
        assertFalse(glitch.start)
        assertEquals(PowerState.UNKNOWN, glitch.powerState)

        // READY re-rises after the hold, still in the same power-on cycle: no new start.
        tick(fake.source, 5_000L, 105_000L, fakeDiPars(powerState = 2))
        val reRise = tick(fake.source, 8_000L, 108_000L, fakeDiPars(powerState = 2))
        assertTrue(reRise.driveReady)
        assertTrue(reRise.powered)
        assertFalse("a null sample mid-drive must not re-arm a start", reRise.start)
        assertFalse(reRise.off)
    }

    @Test
    fun `D10 READY dropping while power stays on does not count a new start`() {
        val fake = evSource()
        val ready = driveToReady(fake.source, 100_000L)
        assertTrue(ready.start)

        // powerState 1: powered but not drive-ready (READY drops, power stays on).
        val dropped = tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 1))
        assertFalse(dropped.driveReady)
        assertTrue(dropped.powered)

        tick(fake.source, 5_000L, 105_000L, fakeDiPars(powerState = 2))
        val reRise = tick(fake.source, 8_000L, 108_000L, fakeDiPars(powerState = 2))
        assertTrue(reRise.driveReady)
        assertFalse("one counted start per power-on cycle (D-10)", reRise.start)
        assertFalse(reRise.off)
    }

    // IR-D2: the DM-i edge stays on for 90 s after the last sign of life; park needs READY off now.
    @Test
    fun `IR-D2 drive-ready drops on the first standing non-READY sample of a latched edge`() {
        val edge = HybridIgnitionEdge()
        var latched = false
        val fake = FakeIgnitionSource(driveReadyProvider = { data -> edge.update(data, 0L).also { latched = it } })
        driveToReady(fake.source, 100_000L)

        val off = tick(
            fake.source, 4_000L, 104_000L,
            fakeDiPars(powerState = 0, engineRpm = 0, speed = 0),
        )

        assertTrue("setup: the DM-i edge itself still says on", latched)
        assertFalse(off.driveReady)

        // Back in READY it counts again after the usual hold.
        tick(fake.source, 5_000L, 105_000L, fakeDiPars(powerState = 2))
        assertTrue(tick(fake.source, 8_000L, 108_000L, fakeDiPars(powerState = 2)).driveReady)
    }

    @Test
    fun `IR-D2 a moving car or a powerState that never reported READY keeps the latched edge`() {
        fun latchedSource(): FakeIgnitionSource {
            val edge = HybridIgnitionEdge()
            return FakeIgnitionSource(driveReadyProvider = { data -> edge.update(data, 0L) })
        }

        val rolling = latchedSource()
        driveToReady(rolling.source, 100_000L)
        assertTrue(
            tick(rolling.source, 4_000L, 104_000L, fakeDiPars(powerState = 1, speed = 30)).driveReady,
        )

        val untrusted = latchedSource()
        tick(untrusted.source, 0L, 10_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))
        tick(untrusted.source, 3_000L, 13_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))
        assertTrue(
            tick(untrusted.source, 4_000L, 14_000L, fakeDiPars(powerState = 0, engineRpm = 0)).driveReady,
        )
    }

    // IR-L8
    @Test
    fun `isPoweringOff is true only during the off hold`() {
        val fake = evSource()
        driveToReady(fake.source, 100_000L)
        assertFalse(fake.source.isPoweringOff())

        tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 0))
        assertTrue(fake.source.isPoweringOff())

        tick(fake.source, 14_000L, 114_000L, fakeDiPars(powerState = 0))
        assertFalse(fake.source.isPoweringOff())
    }

    // C3: the car-off time is also kept on the phone clock, null while the offset is unknown.
    @Test
    fun `C3 the off edge stores the phone-aligned time and forgets it while unsynced`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        var offset: Long? = 60_000L
        val source = IgnitionSource(
            driveReadyProvider = FakeIgnitionSource.evProvider,
            phoneOffsetMs = { offset },
            storeLastOffPhone = settings::setLastOffPhoneMs,
        )
        driveToReady(source, 100_000L)
        tick(source, 4_000L, 104_000L, fakeDiPars(powerState = 0))
        tick(source, 14_000L, 114_000L, fakeDiPars(powerState = 0))
        assertEquals(174_000L, settings.lastOffPhoneMs())

        offset = null
        driveToReady(source, 200_000L) // elapsed restarts below the gap limit
        tick(source, 20_000L, 220_000L, fakeDiPars(powerState = 0))
        tick(source, 30_000L, 230_000L, fakeDiPars(powerState = 0))
        assertNull("a stale phone stamp must not survive an unsynced off", settings.lastOffPhoneMs())
    }

    /** An EV source and what was stored about the last off at the moment each OFF edge arrived. */
    private class OffEdgeRecorder {
        val settings = AssistantSettings(FakeSharedPreferences())
        private var lastOffWallMs: Long? = null
        val seenAtEdge = mutableListOf<Pair<Long?, Long?>>()
        val source = IgnitionSource(
            driveReadyProvider = FakeIgnitionSource.evProvider,
            phoneOffsetMs = { 60_000L },
            storeLastOff = { lastOffWallMs = it },
            storeLastOffPhone = settings::setLastOffPhoneMs,
        )

        // Unconfined: the collector runs inside the emit, so it sees what was stored by then.
        val scope = CoroutineScope(Dispatchers.Unconfined).also { scope ->
            scope.launch {
                source.edges.collect { transition ->
                    if (transition.edge == IgnitionEdge.OFF) {
                        seenAtEdge += lastOffWallMs to settings.lastOffPhoneMs()
                    }
                }
            }
        }
    }

    // The message mutes read the off time when the edge reaches them (M-3).
    @Test
    fun `the off times are stored before the off edge is emitted`() {
        val recorder = OffEdgeRecorder()

        driveToReady(recorder.source, 100_000L)
        val wakeElapsed = 3_000L + IgnitionSource.POWER_SAMPLE_GAP_MS + 1_000L
        tick(recorder.source, wakeElapsed, 9_000_000L, fakeDiPars(powerState = 0))
        recorder.scope.cancel()

        assertEquals(listOf<Pair<Long?, Long?>>(103_000L to 163_000L), recorder.seenAtEdge)
    }

    // KNOWN BUG, open: the ordinary car-off (off hold or quickboot marker) sets `off` but publishes
    // no OFF transition on `edges`; only the slept-through path does. Trip mutes watch `powered`
    // as well; the car signals tracker and the queued message events still miss an ordinary off.
    // Do not remove this test: enable it with the fix.
    @Ignore("Known bug: an ordinary car off publishes no OFF edge")
    @Test
    fun `an ordinary car off publishes the off edge after storing its times`() {
        val recorder = OffEdgeRecorder()

        driveToReady(recorder.source, 100_000L)
        tick(recorder.source, 4_000L, 104_000L, fakeDiPars(powerState = 0))
        val signals = tick(recorder.source, 14_000L, 114_000L, fakeDiPars(powerState = 0))
        recorder.scope.cancel()

        assertTrue(signals.off)
        assertEquals(listOf<Pair<Long?, Long?>>(114_000L to 174_000L), recorder.seenAtEdge)
    }

    // C3 + MW-L3, through the production wiring: a slept-through off and the wake arrive in one
    // sample, so only the edge (not the conflated power state) can clear the queued messages.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `slept-through off stamps the pre-gap phone time and clears queued message events`() = runTest {
        val samples = MutableSharedFlow<CarSignalsTick>(extraBufferCapacity = 16)
        val settings = AssistantSettings(FakeSharedPreferences())
        val assistant = mockk<AssistantEngine>(relaxed = true)
        val clockSync = LinkClockSync(wallClock = { 1_000_000L })
        clockSync.onPhoneTime(1_060_000L, "Europe/Amsterdam")
        AssistantV3InitiativeModule.provideIgnitionSource(
            context = mockk<Context>(relaxed = true),
            tripRecorder = mockk<TripRecorder> {
                every { driveReady(any()) } answers { firstArg<DiParsData>().powerState == 2 }
            },
            settings = settings,
            feed = mockk<CarSignalsFeed> { every { this@mockk.ticks } returns samples },
            lastStateDao = mockk<LastStateDao> { coEvery { getCurrent() } returns null },
            callState = mockk<CallStatePort>(relaxed = true),
            tripTrackerProvider = Provider<TripTracker> { mockk(relaxed = true) },
            engineProvider = Provider<AssistantEngine> { assistant },
            clockSync = clockSync,
            scope = backgroundScope,
        )
        runCurrent()

        val wakeElapsed = 3_000L + IgnitionSource.POWER_SAMPLE_GAP_MS + 1_000L
        for ((elapsed, wall) in listOf(0L to 1_000_000L, 3_000L to 1_003_000L, wakeElapsed to 9_000_000L)) {
            samples.emit(CarSignalsTick(fakeDiPars(powerState = 2), elapsed, wall))
            runCurrent()
        }

        verify(exactly = 1) { assistant.clearQueuedMessageEvents() }
        assertEquals(1_063_000L, settings.lastOffPhoneMs())
    }

    @Test
    fun `quickboot wake after the last on counts as a start`() {
        // Regression test for BUG-044 (FIXED):
        // See: known_issues/fixed/BUG-044-ignition-cold-start-defeated-by-last-on-tracking.md
        // Boot happened after the persisted last-on: a wake since that on is a new drive.
        val fake = evSource(lastOnSeedMs = 1_900_000L, lastBootMs = 1_950_000L)
        tick(fake.source, 0L, 2_000_000L, fakeDiPars(powerState = 2))
        val signals = tick(fake.source, 3_000L, 2_003_000L, fakeDiPars(powerState = 2))

        assertTrue(signals.driveReady)
        assertTrue(signals.start)
    }

    @Test
    fun `a last-on older than the cold-start gap counts again after restart`() {
        // Regression test for BUG-044 (FIXED):
        // See: known_issues/fixed/BUG-044-ignition-cold-start-defeated-by-last-on-tracking.md
        val fake = evSource(
            lastOnSeedMs = 1_000_000L,
            lastBootMs = 0L,
        )
        val now = 1_000_000L + IgnitionSource.COLD_START_GAP_MS + 60_000L
        tick(fake.source, 0L, now, fakeDiPars(powerState = 2))
        val signals = tick(fake.source, 3_000L, now + 3_000L, fakeDiPars(powerState = 2))

        assertTrue(signals.start)
    }

    @Test
    fun `quickboot shutdown marker fires the off edge without the ten second hold`() {
        val fake = evSource()
        driveToReady(fake.source, 100_000L)
        fake.quickBootOff = true

        val signals = tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 0))

        assertTrue(signals.off)
        assertFalse(signals.powered)
    }

    @Test
    fun `dm-i edge becomes drive-ready on engine rpm alone`() {
        val edge = HybridIgnitionEdge()
        val fake = FakeIgnitionSource(driveReadyProvider = { data -> edge.update(data, 0L) })

        tick(fake.source, 0L, 10_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))
        val signals = tick(fake.source, 3_000L, 13_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))

        assertTrue(signals.driveReady)
        assertTrue(signals.start)
    }

    @Test
    fun `dm-i last-on never moves past the off edge while drive-ready lingers`() {
        val edge = HybridIgnitionEdge()
        val fake = FakeIgnitionSource(driveReadyProvider = { data -> edge.update(data, 0L) })
        tick(fake.source, 0L, 100_000L, fakeDiPars(powerState = 2, engineRpm = 1_200))
        tick(fake.source, 3_000L, 103_000L, fakeDiPars(powerState = 2, engineRpm = 1_200))

        // Power falls; the DM-i edge can linger, but last-on must stop at the off tick.
        fake.quickBootOff = true
        val off = tick(fake.source, 4_000L, 104_000L, fakeDiPars(powerState = 0, engineRpm = 0))
        assertTrue(off.off)
        assertEquals(listOf(104_000L), fake.storedLastOff)

        // The lingering state itself: drive-ready true again (rpm back, held 3 s per the
        // provider timeline) while powered stays off. Last-on tracking must not resume past
        // the off edge. (No START assertion: the KDoc counts any later on in an uptime that
        // already recorded a start, so a start edge here is by-design, not spurious.)
        fake.quickBootOff = false
        tick(fake.source, 20_000L, 120_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))
        val lingering = tick(fake.source, 23_000L, 123_000L, fakeDiPars(powerState = 0, engineRpm = 1_500))
        assertTrue("setup must actually linger drive-ready", lingering.driveReady)
        assertFalse(lingering.powered)
        val lastStoredOn = fake.storedLastOn.maxOrNull() ?: 0L
        assertTrue(
            "last-on $lastStoredOn must not be after last-off 104000",
            lastStoredOn <= 104_000L,
        )
    }
}
