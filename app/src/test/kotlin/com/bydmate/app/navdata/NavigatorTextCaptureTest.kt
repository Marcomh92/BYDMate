package com.bydmate.app.navdata

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * D4.4 holder contract: off by default, opt-in recording with lazy 15-minute auto-off, a
 * 200-entry ring that pins the first ten entries per source and then evicts the oldest
 * unpinned a11y panel entry first, else the oldest unpinned entry, else the oldest entry
 * overall when all are pinned, per-source duplicate suppression on cleaned texts,
 * per-entry text/char caps, one-line folding, and snapshots that never alias the live ring.
 * The only output is the dump lines.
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
    fun `the ring is capped at capacity and evicts the eleventh entry before the pinned first ten`() {
        NavigatorTextCapture.start()
        repeat(NavigatorTextCapture.CAPACITY + 1) { index ->
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "$index"))
        }

        val entries = NavigatorTextCapture.entries()
        val values = entries.map { it.texts.single().second }
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals("first entry 0 is pinned and survives", "0", values.first())
        assertEquals("9", values[9])
        assertFalse("the eleventh entry is the first unpinned one and evicts", values.contains("10"))
        assertEquals("11 follows the pinned entries", "11", values[10])
        assertEquals("200", entries.last().texts.single().second)
    }

    @Test
    fun `flooding one source past capacity keeps its first ten entries and the newest entry in order`() {
        NavigatorTextCapture.start()
        repeat(250) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "countdown-$index")),
            )
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals("capacity stays at the frozen 200", 200, entries.size)
        assertEquals("pin count is the frozen ten per source", 10, NavigatorTextCapture.PINNED_PER_SOURCE)
        // 250 distinct snapshots, 50 evictions of the oldest unpinned entries
        // (countdown-10..countdown-59): the pinned first ten survive verbatim, then the
        // retained suffix follows in chronological order up to the newest entry.
        assertEquals(
            (0..9).map { "countdown-$it" } + (60..249).map { "countdown-$it" },
            entries.map { it.texts.single().second },
        )
        assertEquals("countdown-249", entries.last().texts.single().second)
    }

    @Test
    fun `record with identical texts and same source returns false and appends nothing`() {
        NavigatorTextCapture.start()
        val texts = listOf("android.title" to "Damrak 12", "android.text" to "12 min")

        assertTrue(NavigatorTextCapture.record("notification_extras", texts))
        assertFalse(
            "identical same-source snapshot is a duplicate",
            NavigatorTextCapture.record("notification_extras", texts),
        )
        assertEquals(1, NavigatorTextCapture.entries().size)

        // A changed snapshot from the same source is not a duplicate.
        assertTrue(
            NavigatorTextCapture.record(
                "notification_extras",
                listOf("android.title" to "Damrak 12", "android.text" to "14 min"),
            ),
        )
        assertEquals(2, NavigatorTextCapture.entries().size)
    }

    @Test
    fun `record compares cleaned texts so whitespace and line-break folds dedup`() {
        NavigatorTextCapture.start()
        assertTrue(
            NavigatorTextCapture.record(
                "notification_extras",
                listOf("  android.text  " to "line one\r\n\r\nline two"),
            ),
        )

        assertFalse(
            "the folded form cleans to the same key and value",
            NavigatorTextCapture.record(
                "notification_extras",
                listOf("android.text" to "line one line two"),
            ),
        )
        assertEquals(1, NavigatorTextCapture.entries().size)
        assertEquals(
            listOf("android.text" to "line one line two"),
            NavigatorTextCapture.entries().single().texts,
        )
    }

    @Test
    fun `record differing only beyond the character cap cleans to a duplicate`() {
        NavigatorTextCapture.start()
        val prefix = "a".repeat(NavigatorTextCapture.MAX_TEXT_CHARS)
        assertTrue(
            NavigatorTextCapture.record("notification_extras", listOf("k" to prefix + "first-tail")),
        )

        assertFalse(
            "both values clean to the same capped text",
            NavigatorTextCapture.record("notification_extras", listOf("k" to prefix + "other-tail")),
        )
        assertEquals(1, NavigatorTextCapture.entries().size)
    }

    @Test
    fun `identical texts under different sources record independently`() {
        assertEquals("a11y_panel_texts", NavigatorTextCapture.SOURCE_A11Y_PANEL)
        NavigatorTextCapture.start()
        val texts = listOf("k" to "same snapshot")

        assertTrue(NavigatorTextCapture.record("notification_extras", texts))
        assertTrue(NavigatorTextCapture.record(NavigatorTextCapture.SOURCE_A11Y_PANEL, texts))
        assertTrue(NavigatorTextCapture.record("notification_content_view", texts))
        assertFalse(
            "but a repeat under an already-seen source still dedups",
            NavigatorTextCapture.record(NavigatorTextCapture.SOURCE_A11Y_PANEL, texts),
        )

        assertEquals(
            listOf("notification_extras", "a11y_panel_texts", "notification_content_view"),
            NavigatorTextCapture.entries().map { it.source },
        )
    }

    @Test
    fun `start clears duplicates so the same snapshot records again`() {
        NavigatorTextCapture.start()
        val texts = listOf("node_1" to "aankomst 19:42")
        assertTrue(NavigatorTextCapture.record(NavigatorTextCapture.SOURCE_A11Y_PANEL, texts))
        assertFalse(NavigatorTextCapture.record(NavigatorTextCapture.SOURCE_A11Y_PANEL, texts))

        NavigatorTextCapture.start()

        assertTrue(
            "restart cleared the ring, so the snapshot is no longer a duplicate",
            NavigatorTextCapture.record(NavigatorTextCapture.SOURCE_A11Y_PANEL, texts),
        )
        assertEquals(1, NavigatorTextCapture.entries().size)
    }

    @Test
    fun `start clears the ring so the new session pins its own first entries`() {
        NavigatorTextCapture.start()
        repeat(210) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "old-$index")),
            )
        }

        NavigatorTextCapture.start()

        // The fresh session pins fresh-0..fresh-9 again; stale pins from the previous
        // session would leave every fresh entry unpinned and evict fresh-0 first.
        repeat(210) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "fresh-$index")),
            )
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals(
            (0..9).map { "fresh-$it" } + (20..209).map { "fresh-$it" },
            entries.map { it.texts.single().second },
        )
    }

    @Test
    fun `a duplicate on a full ring returns false without evicting`() {
        NavigatorTextCapture.start()
        repeat(NavigatorTextCapture.CAPACITY) { index ->
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "$index"))
        }

        assertFalse(
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "0")),
        )

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals("oldest entry was not evicted for a duplicate", "0", entries.first().texts.single().second)
        assertEquals("199", entries.last().texts.single().second)
    }

    @Test
    fun `a full ring evicts unpinned a11y entries while pinned notification entries survive`() {
        NavigatorTextCapture.start()
        repeat(3) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "notify-$index")),
            )
        }
        repeat(250) { index ->
            assertTrue(
                NavigatorTextCapture.record(
                    NavigatorTextCapture.SOURCE_A11Y_PANEL,
                    listOf("seq" to "a11y-$index"),
                ),
            )
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        // The 3 notification entries and a11y-0..a11y-9 are pinned. The 53 evictions
        // remove the oldest unpinned a11y entries (a11y-10..a11y-62), leaving
        // a11y-63..a11y-249 behind the pinned ones, all in chronological order.
        assertEquals(
            listOf("notify-0", "notify-1", "notify-2") +
                (0..9).map { "a11y-$it" } + (63..249).map { "a11y-$it" },
            entries.map { it.texts.single().second },
        )
        assertEquals(
            listOf("notification_extras", "notification_extras", "notification_extras") +
                List(197) { NavigatorTextCapture.SOURCE_A11Y_PANEL },
            entries.map { it.source },
        )
    }

    @Test
    fun `a notification recorded into a full a11y ring evicts the oldest unpinned a11y entry`() {
        NavigatorTextCapture.start()
        repeat(NavigatorTextCapture.CAPACITY) { index ->
            assertTrue(
                NavigatorTextCapture.record(
                    NavigatorTextCapture.SOURCE_A11Y_PANEL,
                    listOf("seq" to "a11y-$index"),
                ),
            )
        }

        assertTrue(
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "notify-new")),
        )

        val entries = NavigatorTextCapture.entries()
        val values = entries.map { it.texts.single().second }
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        // a11y-0..a11y-9 are pinned and survive; the incoming notification evicts the
        // oldest unpinned a11y entry (a11y-10), and the rest keep chronological order
        // ahead of the appended notification.
        assertEquals(
            (0..9).map { "a11y-$it" } + (11 until NavigatorTextCapture.CAPACITY).map { "a11y-$it" } + "notify-new",
            values,
        )
        assertFalse("a11y-10 was evicted", values.contains("a11y-10"))
        assertEquals("notification_extras", entries.last().source)
    }

    @Test
    fun `interleaved sources each keep their own first ten while unpinned entries evict oldest first`() {
        NavigatorTextCapture.start()
        // Twenty interleaved rounds pin A-0..A-9 and B-0..B-9 independently; A-10..A-19
        // and B-10..B-19 enter the ring unpinned, interleaved oldest-first.
        repeat(20) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "A-$index")),
            )
            assertTrue(
                NavigatorTextCapture.record("notification_content_view", listOf("seq" to "B-$index")),
            )
        }
        // Flooding with A alone triggers 30 evictions: A-10,B-10,..A-19,B-19 (the
        // interleaved unpinned entries, oldest first), then A-20..A-29.
        repeat(190) { offset ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "A-${20 + offset}")),
            )
        }

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertEquals(
            (0..9).flatMap { listOf("A-$it", "B-$it") } + (30..209).map { "A-$it" },
            entries.map { it.texts.single().second },
        )
        assertEquals(
            "the second source retains exactly its own pinned first ten",
            (0..9).map { "B-$it" },
            entries.filter { it.source == "notification_content_view" }.map { it.texts.single().second },
        )
    }

    @Test
    fun `a full ring evicts the oldest unpinned a11y entry before an older unpinned notification entry`() {
        NavigatorTextCapture.start()
        repeat(20) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "notify-$index")),
            )
        }
        repeat(180) { index ->
            assertTrue(
                NavigatorTextCapture.record(
                    NavigatorTextCapture.SOURCE_A11Y_PANEL,
                    listOf("seq" to "a11y-$index"),
                ),
            )
        }

        assertTrue(
            NavigatorTextCapture.record("notification_content_view", listOf("seq" to "new-0")),
        )

        val entries = NavigatorTextCapture.entries()
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        // notify-10 is the oldest unpinned entry overall, but a11y-10 is the oldest
        // unpinned a11y entry and evicts first; only the ten-per-source pins
        // (notify-0..9 and a11y-0..9) are untouchable here.
        assertEquals(
            (0..19).map { "notify-$it" } + (0..9).map { "a11y-$it" } +
                (11..179).map { "a11y-$it" } + "new-0",
            entries.map { it.texts.single().second },
        )
    }

    @Test
    fun `when only pinned a11y entries are present the oldest unpinned notification entry evicts`() {
        NavigatorTextCapture.start()
        repeat(NavigatorTextCapture.PINNED_PER_SOURCE) { index ->
            assertTrue(
                NavigatorTextCapture.record(
                    NavigatorTextCapture.SOURCE_A11Y_PANEL,
                    listOf("seq" to "a11y-$index"),
                ),
            )
        }
        repeat(190) { index ->
            assertTrue(
                NavigatorTextCapture.record("notification_extras", listOf("seq" to "notify-$index")),
            )
        }

        assertTrue(
            NavigatorTextCapture.record("notification_extras", listOf("seq" to "notify-190")),
        )

        val entries = NavigatorTextCapture.entries()
        val values = entries.map { it.texts.single().second }
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        // Every a11y entry is pinned, so the a11y-first branch finds no candidate and
        // eviction falls through to the oldest unpinned entry overall (notify-10);
        // the pinned a11y entries at the head of the ring survive untouched.
        assertEquals(
            (0..9).map { "a11y-$it" } + (0..9).map { "notify-$it" } + (11..190).map { "notify-$it" },
            values,
        )
        assertFalse("notify-10 was evicted", values.contains("notify-10"))
        assertEquals("notify-190", values.last())
    }

    @Test
    fun `when entries from more than twenty sources are all pinned the oldest overall evicts`() {
        NavigatorTextCapture.start()
        // Nineteen sources with ten entries each plus two sources with five each fill
        // the 200-entry ring with pinned entries only (19 * 10 + 5 + 5 = 200).
        for (source in 0..18) {
            repeat(NavigatorTextCapture.PINNED_PER_SOURCE) { index ->
                assertTrue(
                    NavigatorTextCapture.record("source-$source", listOf("seq" to "s$source-$index")),
                )
            }
        }
        for (source in 19..20) {
            repeat(5) { index ->
                assertTrue(
                    NavigatorTextCapture.record("source-$source", listOf("seq" to "s$source-$index")),
                )
            }
        }
        assertEquals(NavigatorTextCapture.CAPACITY, NavigatorTextCapture.entries().size)

        // A twenty-second source evicts the oldest entry overall (s0-0) even though it
        // is pinned; a second arrival evicts the next oldest (s0-1) the same way, so
        // eviction never stalls on an all-pinned ring.
        assertTrue(NavigatorTextCapture.record("source-21", listOf("seq" to "s21-0")))
        assertTrue(NavigatorTextCapture.record("source-21", listOf("seq" to "s21-1")))

        val entries = NavigatorTextCapture.entries()
        val values = entries.map { it.texts.single().second }
        assertEquals(NavigatorTextCapture.CAPACITY, entries.size)
        assertFalse("oldest pinned entry s0-0 evicted", values.contains("s0-0"))
        assertFalse("next oldest pinned entry s0-1 evicted", values.contains("s0-1"))
        assertEquals("s0-2", values.first())
        assertTrue("pinned entries of the last sources survive", values.contains("s20-4"))
        assertEquals(listOf("s21-0", "s21-1"), values.takeLast(2))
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
