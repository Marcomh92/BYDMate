package com.bydmate.app.phonelink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Clock offset and skew rules (plan section 4.3.2): offset from hello/ping now_ms, a skew
 * above 60 s logged once (and again when it grows by another 60 s), and writes refused
 * (isClockMismatch) above 5 minutes.
 *
 * Logic verified: offset/phoneNow arithmetic in both directions, the 60 s log threshold at
 * its boundary and on growth, the 5-minute mismatch boundary on both sides, no mismatch
 * before the first sync, and reset clearing the state.
 * Bugs documented: none.
 */
class LinkClockSyncTest {

    private var now = 1_000_000L
    private val logs = mutableListOf<String>()
    private val sync = LinkClockSync(wallClock = { now }, logWarn = { logs += it })

    @Test
    fun `offset is phone now minus local wall clock and phoneNow converts back`() {
        sync.onPhoneTime(now + 5_000, "Europe/Amsterdam")
        val state = sync.state.value
        assertEquals(5_000L, state.offsetMs)
        assertEquals("Europe/Amsterdam", state.phoneTz)
        assertEquals("Europe/Amsterdam", sync.phoneTz())
        assertTrue(state.synced)
        assertFalse(state.skewed)
        now += 10_000
        assertEquals(1_015_000L, sync.phoneNowMs())
        assertEquals(1_010_000L, sync.localNowMs())
    }

    @Test
    fun `a negative offset (phone clock behind) is kept signed`() {
        sync.onPhoneTime(now - 30_000, "UTC")
        assertEquals(-30_000L, sync.state.value.offsetMs)
        assertFalse(sync.state.value.skewed)
        assertFalse(sync.isClockMismatch())
    }

    @Test
    fun `no mismatch before the first sync`() {
        assertFalse(sync.state.value.synced)
        assertFalse(sync.isClockMismatch())
        assertNull(sync.phoneTz())
    }

    @Test
    fun `skew above 60 s is logged once, not on every sync`() {
        sync.onPhoneTime(now + 61_000, "UTC")
        assertTrue(sync.state.value.skewed)
        assertEquals(1, logs.size)
        sync.onPhoneTime(now + 62_000, "UTC")
        assertEquals("same skew band must not log again", 1, logs.size)
        sync.onPhoneTime(now + 500, "UTC")
        assertFalse(sync.state.value.skewed)
        sync.onPhoneTime(now + 61_000, "UTC")
        assertEquals("a fresh excursion above 60 s logs again", 2, logs.size)
    }

    @Test
    fun `growth of another 60 s logs again even while already skewed`() {
        sync.onPhoneTime(now + 70_000, "UTC")
        assertEquals(1, logs.size)
        sync.onPhoneTime(now + 135_000, "UTC")
        assertEquals(2, logs.size)
    }

    @Test
    fun `exactly 60 s is not skewed and exactly 5 minutes is not a mismatch`() {
        sync.onPhoneTime(now + 60_000, "UTC")
        assertFalse(sync.state.value.skewed)
        assertTrue(logs.isEmpty())
        sync.onPhoneTime(now + 5 * 60_000L, "UTC")
        assertFalse(sync.isClockMismatch())
        sync.onPhoneTime(now + 5 * 60_000L + 1, "UTC")
        assertTrue(sync.isClockMismatch())
        sync.onPhoneTime(now - 5 * 60_000L - 1, "UTC")
        assertTrue("negative skew beyond 5 minutes must also mismatch", sync.isClockMismatch())
    }

    @Test
    fun `reset drops offset, zone and mismatch`() {
        sync.onPhoneTime(now + 400_000, "UTC")
        assertTrue(sync.isClockMismatch())
        sync.reset()
        assertFalse(sync.state.value.synced)
        assertFalse(sync.isClockMismatch())
        assertEquals(0L, sync.state.value.offsetMs)
    }
}
