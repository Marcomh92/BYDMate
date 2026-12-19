package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** Earlier-today digests: cap of three, twelve hour window, disabled by setting layer (Section 4.14). */
class EarlierTodayStoreTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val t0: Long = 1_700_000_000_000L

    @Test
    fun `keeps at most three entries dropping the oldest`() {
        val prefs = FakeSharedPreferences()
        val store = EarlierTodayStore(prefs, clock = { t0 }, timeZone = utc)
        repeat(4) { index ->
            store.remember(
                EarlierTodayEntry(atMs = t0 + index * 60_000L, driver = "question $index", answer = "answer $index"),
            )
        }
        val entries = store.entries(nowMs = t0 + 4 * 60_000L)
        assertEquals(3, entries.size)
        assertEquals("question 1", entries.first().driver)
        assertEquals("question 3", entries.last().driver)
    }

    @Test
    fun `entries older than twelve hours expire`() {
        val prefs = FakeSharedPreferences()
        val store = EarlierTodayStore(prefs, clock = { t0 }, timeZone = utc)
        store.remember(EarlierTodayEntry(atMs = t0, driver = "morning question", answer = "morning answer"))

        assertEquals(1, store.entries(nowMs = t0 + 11 * 3_600_000L).size)
        assertEquals(0, store.entries(nowMs = t0 + 12 * 3_600_000L + 1).size)
        assertEquals("", store.promptBlock(nowMs = t0 + 13 * 3_600_000L))
    }

    @Test
    fun `prompt block renders digests and clear removes them`() {
        val prefs = FakeSharedPreferences()
        val store = EarlierTodayStore(prefs, clock = { t0 }, timeZone = utc)
        store.remember(EarlierTodayEntry(atMs = t0, driver = "Is the shop open?", answer = "Yes, until ten."))

        val block = store.promptBlock(nowMs = t0 + 60_000L)
        assertTrue(block.contains("EARLIER TODAY"))
        assertTrue(block.contains("Is the shop open?"))
        assertTrue(block.contains("Yes, until ten."))

        store.clear()
        assertEquals("", store.promptBlock(nowMs = t0))
        assertTrue(store.entries(nowMs = t0).isEmpty())
    }

    @Test
    fun `quotes are sanitized so digests cannot forge lines`() {
        val prefs = FakeSharedPreferences()
        val store = EarlierTodayStore(prefs, clock = { t0 }, timeZone = utc)
        store.remember(EarlierTodayEntry(atMs = t0, driver = "say \"hi\"\nnow", answer = "ok"))
        val block = store.promptBlock(nowMs = t0)
        assertTrue(block.contains("say 'hi' now"))
    }

    @Test
    fun `null prefs store is a safe no-op`() {
        val store = EarlierTodayStore(null, clock = { t0 }, timeZone = utc)
        store.remember(EarlierTodayEntry(atMs = t0, driver = "q", answer = "a"))
        assertEquals("", store.promptBlock(nowMs = t0))
        assertTrue(store.entries(nowMs = t0).isEmpty())
    }
}
