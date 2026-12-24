package com.bydmate.app.assistant.signals

import com.bydmate.app.assistant.testkit.FakeIgnitionSource
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.trips.HybridIgnitionEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
