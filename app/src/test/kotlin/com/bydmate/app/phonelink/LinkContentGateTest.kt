package com.bydmate.app.phonelink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AV-16 clearing rules through [LinkContentGate] on virtual time.
 *
 * Logic verified: ignition falling edge clears once (rising edge and repeats do not),
 * 10 minutes of link-down clears, reconnecting inside the window cancels the clear,
 * prune passes the 2-hour bound to holders, clearAll (the unpairing path) clears and
 * bumps the epoch, and double registration does not double-clear.
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkContentGateTest {

    private class RecordingHolder : LinkContentHolder {
        var clears = 0
        val prunes = mutableListOf<Pair<Long, Long>>()

        override fun clearLinkContent() {
            clears++
        }

        override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
            prunes += nowWallMs to maxAgeMs
        }
    }

    @Test
    fun `ignition falling edge clears, rising edge and repeats do not`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 9_000_000L })
        val holder = RecordingHolder()
        gate.register(holder)
        val powered = MutableStateFlow(false)
        val connected = MutableStateFlow(true)
        gate.start(powered, connected)
        runCurrent()

        powered.value = true
        runCurrent()
        assertEquals(0, holder.clears)
        powered.value = false
        runCurrent()
        assertEquals(1, holder.clears)
        powered.value = false
        runCurrent()
        assertEquals("the same level must not clear again", 1, holder.clears)
        assertEquals(1L, gate.epoch.value)
    }

    @Test
    fun `link down for ten minutes clears, reconnecting sooner cancels it`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 9_000_000L })
        val holder = RecordingHolder()
        gate.register(holder)
        val powered = MutableStateFlow(true)
        val connected = MutableStateFlow(true)
        gate.start(powered, connected)
        runCurrent()

        connected.value = false
        runCurrent()
        advanceTimeBy(LinkContentGate.LINK_DOWN_CLEAR_MS - 1)
        runCurrent()
        assertEquals(0, holder.clears)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, holder.clears)

        connected.value = true
        runCurrent()
        connected.value = false
        runCurrent()
        advanceTimeBy(LinkContentGate.LINK_DOWN_CLEAR_MS - 1_000)
        runCurrent()
        connected.value = true
        runCurrent()
        advanceTimeBy(LinkContentGate.LINK_DOWN_CLEAR_MS + 1_000)
        runCurrent()
        assertEquals("reconnect inside the window must cancel the pending clear", 1, holder.clears)
    }

    @Test
    fun `L1 ten minutes down during deep sleep clears on the next read while delay stood still`() = runTest {
        var elapsedMs = 1_000L
        val gate = LinkContentGate(backgroundScope, wallClock = { 9_000_000L }, elapsedClock = { elapsedMs })
        val holder = RecordingHolder()
        gate.register(holder)
        val content = gate.guarded(MutableStateFlow("content"))
        val connected = MutableStateFlow(true)
        gate.start(MutableStateFlow(true), connected)
        runCurrent()
        connected.value = false
        runCurrent()

        // Elapsed real time moves (the unit slept), virtual `delay` time does not.
        elapsedMs += LinkContentGate.LINK_DOWN_CLEAR_MS - 1
        content.value
        assertEquals(0, holder.clears)

        elapsedMs += 1
        content.value
        assertEquals(1, holder.clears)

        content.value
        assertEquals("one drop clears once", 1, holder.clears)
    }

    @Test
    fun `prune passes the wall clock and the two-hour bound to every holder`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 42_000L })
        val holder = RecordingHolder()
        gate.register(holder)
        gate.prune()
        assertEquals(listOf(42_000L to LinkContentGate.MAX_ITEM_AGE_MS), holder.prunes)
        assertEquals(2 * 60 * 60_000L, LinkContentGate.MAX_ITEM_AGE_MS)
        assertEquals(10 * 60_000L, LinkContentGate.LINK_DOWN_CLEAR_MS)
    }

    @Test
    fun `clearAll is the unpairing path - clears holders and bumps the epoch`() {
        val gate = LinkContentGate(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        val holder = RecordingHolder()
        gate.register(holder)
        gate.register(holder)
        assertEquals(0L, gate.epoch.value)
        gate.clearAll()
        assertEquals(1, holder.clears)
        assertEquals(1L, gate.epoch.value)
        gate.clearAll()
        assertEquals(2, holder.clears)
        assertTrue(gate.epoch.value == 2L)
    }
}
