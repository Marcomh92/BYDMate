package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.IgnitionSource
import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.assistant.testkit.fakeDiPars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LNK-3/D-10 three-state ignition rules (plan W-06) at the [IgnitionSource] seam, kept in the
 * phonelink test tree because the link consumes `powerState` directly: a missing `powerState`
 * falls back to motion evidence, UNKNOWN never counts as off, a >2 h sample gap counts as off
 * then on, and a READY drop while power stays on is not a new drive.
 *
 * Logic verified: classifyPower motion fallback, UNKNOWN keeping the last powered value,
 * the production UNKNOWN-then-ON sample order, the 2 h gap off edge, and one counted start
 * per power-on cycle. Bugs documented: none.
 */
class LinkReadinessD10Test {

    private fun source(motion: () -> Boolean = { false }) = IgnitionSource(
        driveReadyProvider = { it.powerState == 2 },
        lastOffAt = { null },
        storeLastOff = {},
        quickBootOffNow = { false },
        lastBootAt = { 0L },
        nowWall = { 0L },
        lastOnAt = { null },
        storeLastOn = {},
        motionEvidence = motion,
    )

    private fun tick(source: IgnitionSource, elapsedMs: Long, wallMs: Long, powerState: Int?) =
        source.onTick(fakeDiPars(powerState = powerState), elapsedMs, wallMs)

    @Test
    fun `D-10 powerState null while driving with motion evidence is ON`() {
        val source = source(motion = { true })
        val signals = tick(source, 0L, 10_000L, null)

        assertEquals(PowerState.ON, signals.powerState)
        assertTrue("motion evidence counts as powered while driving", signals.powered)
        assertFalse(signals.off)
    }

    @Test
    fun `D-10 powerState null without motion is UNKNOWN and never counts as off`() {
        val source = source()
        val on = tick(source, 0L, 10_000L, 1)
        assertEquals(PowerState.ON, on.powerState)
        assertTrue(on.powered)

        val unknown = tick(source, 1_000L, 11_000L, null)
        assertEquals(PowerState.UNKNOWN, unknown.powerState)
        assertTrue("UNKNOWN keeps the last known powered value", unknown.powered)
        assertFalse("UNKNOWN must never fire the off edge", unknown.off)
        assertEquals(PowerState.UNKNOWN, source.powerState.value)
    }

    @Test
    fun `D-10 production order unknown sample then on sample`() {
        val source = source()
        val unknown = tick(source, 0L, 10_000L, null)
        assertEquals(PowerState.UNKNOWN, unknown.powerState)
        assertFalse(unknown.powered)
        assertFalse(unknown.off)

        val on = tick(source, 1_000L, 11_000L, 2)
        assertEquals(PowerState.ON, on.powerState)
        assertTrue(on.powered)
    }

    @Test
    fun `D-10 a sample gap over two hours counts as off then on`() {
        val source = source()
        val on = tick(source, 0L, 1_000_000L, 2)
        assertEquals(PowerState.ON, on.powerState)

        val gapMs = IgnitionSource.POWER_SAMPLE_GAP_MS + 1_000L
        val woken = tick(source, gapMs, 1_000_000L + gapMs, 2)
        assertTrue("the >2 h gap fires the off edge", woken.off)
        assertEquals("the fresh sample is evaluated as a new on", PowerState.ON, woken.powerState)
        assertTrue(woken.powered)
    }

    @Test
    fun `D-10 a two hour gap followed by an unknown sample is off then unknown`() {
        val source = source()
        tick(source, 0L, 1_000_000L, 1)

        val gapMs = IgnitionSource.POWER_SAMPLE_GAP_MS + 1_000L
        val woken = tick(source, gapMs, 1_000_000L + gapMs, null)
        assertTrue("the >2 h gap fires the off edge", woken.off)
        assertEquals(PowerState.UNKNOWN, woken.powerState)
    }

    @Test
    fun `D-10 READY dropping while power stays on is not a new drive`() {
        val source = source()
        tick(source, 0L, 100_000L, 2)
        tick(source, 1_000L, 101_000L, 2)
        val ready = tick(source, IgnitionSource.START_HOLD_MS, 103_000L, 2)
        assertTrue(ready.driveReady)
        assertTrue("the first rise counts as a start", ready.start)

        // READY (powerState 2) falls to powered-only (1): power itself stays on.
        val dropped = tick(source, 4_000L, 104_000L, 1)
        assertFalse(dropped.driveReady)
        assertTrue(dropped.powered)
        assertEquals(PowerState.ON, dropped.powerState)
        assertFalse(dropped.off)

        // READY re-rises after its hold: same power-on cycle, so no second start.
        tick(source, 5_000L, 105_000L, 2)
        val reRisen = tick(source, 8_000L, 108_000L, 2)
        assertTrue(reRisen.driveReady)
        assertFalse("READY re-rise within one power-on cycle is not a new drive", reRisen.start)
    }
}

/*
 * Logic verified: see class doc.
 * Bugs documented: none.
 * Fakes updated: none; uses the shared fakeDiPars builder.
 */
