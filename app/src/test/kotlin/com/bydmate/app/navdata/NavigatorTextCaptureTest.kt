package com.bydmate.app.navdata

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * D4.4 holder contract: off by default, opt-in recording with lazy 15-minute auto-off, a
 * 200-entry ring that drops the oldest, per-entry text/char caps, one-line folding, and
 * snapshots that never alias the live ring. The only output is the dump lines.
 */
class NavigatorTextCaptureTest {

    private var fakeNow = 1_700_000_000_000L

    @Before
    fun setUp() {
        NavigatorTextCapture.resetForTest()
        NavigatorTextCapture.nowMs = { fakeNow }
    }

    @After
    fun tearDown() {
        NavigatorTextCapture.resetForTest()
    }

    @Test
    fun `capture is off by default and drops records`() {
        assertFalse(NavigatorTextCapture.isActive())
        assertFalse(NavigatorTextCapture.record("notification_extras", listOf("k" to "v")))
        assertTrue(NavigatorTextCapture.entries().isEmpty())
        assertTrue(NavigatorTextCapture.lines().isEmpty())
    }

    @Test
    fun `start enables recording and lines render the header and indented texts`() {
        NavigatorTextCapture.start()
        assertTrue(NavigatorTextCapture.isActive())
        assertTrue(
            NavigatorTextCapture.record("notification_extras", listOf("android.title" to "Damrak 12")),
        )

        assertEquals(
            listOf("[1700000000000] notification_extras", "  android.title=Damrak 12"),
            NavigatorTextCapture.lines(),
        )
        assertEquals(1, NavigatorTextCapture.entries().size)
        assertEquals("notification_extras", NavigatorTextCapture.entries().single().source)
    }

    @Test
    fun `stop keeps the entries for a later dump but drops new records`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record("a11y_panel_texts", listOf("node_1" to "aankomst 19:42"))
        NavigatorTextCapture.stop()

        assertFalse(NavigatorTextCapture.isActive())
        assertFalse(NavigatorTextCapture.record("a11y_panel_texts", listOf("node_2" to "later")))
        assertEquals(
            listOf("[1700000000000] a11y_panel_texts", "  node_1=aankomst 19:42"),
            NavigatorTextCapture.lines(),
        )
    }

    @Test
    fun `auto-off fires exactly at the fifteen minute deadline`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record("notification_extras", listOf("k" to "v"))

        fakeNow += NavigatorTextCapture.AUTO_OFF_MS - 1
        assertTrue("one millisecond before the deadline capture is still on", NavigatorTextCapture.isActive())

        fakeNow += 1
        assertFalse("at the deadline the lazy auto-off has fired", NavigatorTextCapture.isActive())
        assertFalse(NavigatorTextCapture.record("notification_extras", listOf("k" to "late")))
        assertEquals("entries survive auto-off so a dump still shows them", 1, NavigatorTextCapture.entries().size)
    }

    @Test
    fun `lines settles the lazy auto-off before rendering`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record("notification_extras", listOf("k" to "v"))

        fakeNow += NavigatorTextCapture.AUTO_OFF_MS
        // isActive() has NOT been called since the deadline passed; lines() must settle it.
        assertEquals(
            listOf("[1700000000000] notification_extras", "  k=v"),
            NavigatorTextCapture.lines(),
        )
        assertFalse("lines() settled the auto-off", NavigatorTextCapture.isActive())
        assertFalse(NavigatorTextCapture.record("notification_extras", listOf("k" to "late")))
    }

    @Test
    fun `start begins a fresh session and clears the previous ring`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record("notification_extras", listOf("k" to "first"))
        NavigatorTextCapture.start()

        assertTrue(NavigatorTextCapture.entries().isEmpty())
        assertTrue(NavigatorTextCapture.lines().isEmpty())
    }

    @Test
    fun `the ring is capped at capacity and drops the oldest entry`() {
        NavigatorTextCapture.start()
        repeat(NavigatorTextCapture.CAPACITY + 1) { index ->
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "$index"))
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals("oldest entry 0 was dropped", "1", entries.first().texts.single().second)
        assertEquals("200", entries.last().texts.single().second)
    }

    @Test
    fun `texts per entry and characters per text are capped`() {
        NavigatorTextCapture.start()
        val longKey = "k".repeat(NavigatorTextCapture.MAX_TEXT_CHARS + 40)
        val longValue = "v".repeat(NavigatorTextCapture.MAX_TEXT_CHARS + 40)
        val texts = listOf(longKey to longValue) + (1..30).map { "k$it" to "v$it" }

        NavigatorTextCapture.record("notification_extras", texts)

        val kept = NavigatorTextCapture.entries().single().texts
        assertEquals(NavigatorTextCapture.MAX_TEXTS_PER_ENTRY, kept.size)
        assertEquals(NavigatorTextCapture.MAX_TEXT_CHARS, kept.first().first.length)
        assertEquals(NavigatorTextCapture.MAX_TEXT_CHARS, kept.first().second.length)
    }

    @Test
    fun `keys and values fold line breaks to one line`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record(
            "notification_extras",
            listOf("  android.text  " to "line one\r\n\r\nline two\nline three"),
        )

        val (key, value) = NavigatorTextCapture.entries().single().texts.single()
        assertEquals("android.text", key)
        assertEquals("line one line two line three", value)
    }

    @Test
    fun `an entry with no texts renders only its header line`() {
        NavigatorTextCapture.start()
        assertTrue(NavigatorTextCapture.record("notification_extras", emptyList()))

        assertEquals(listOf("[1700000000000] notification_extras"), NavigatorTextCapture.lines())
    }

    @Test
    fun `snapshots do not alias the live ring`() {
        NavigatorTextCapture.start()
        NavigatorTextCapture.record("notification_extras", listOf("k" to "v"))
        val snapshot = NavigatorTextCapture.entries()
        val linesSnapshot = NavigatorTextCapture.lines()

        NavigatorTextCapture.record("notification_extras", listOf("k" to "v2"))

        assertEquals(1, snapshot.size)
        assertEquals(2, linesSnapshot.size)
        assertEquals(2, NavigatorTextCapture.entries().size)
        // Deep-copy note: Entry is an immutable data class and the snapshot texts are a
        // copied list, so mutating a returned list (via cast) cannot reach the ring; the
        // size/content pins above are the observable part of that guarantee.
    }
}
