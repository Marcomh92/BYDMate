package com.bydmate.app.assistant.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The opaque image registry behind card images (D4): monotonic `i<n>` refs, http/https-only
 * registration, a 32-entry bound with oldest-first eviction, and refs that are never reused
 * after eviction or [ImageRefStore.clear].
 */
class ImageRefStoreTest {

    @Test
    fun `register returns i1 and resolve returns the stored entry fields`() {
        val store = ImageRefStore()

        val ref = store.register(
            url = "https://img.example.com/cat.jpg",
            sourceHost = "www.Example.COM",
            title = "  Sleeping cat  ",
            fetchedAtMs = 123L,
        )

        assertEquals("i1", ref)
        val entry = store.resolve("i1")
        assertNotNull(entry)
        assertEquals("i1", entry!!.ref)
        assertEquals("https://img.example.com/cat.jpg", entry.url)
        assertEquals("example.com", entry.sourceHost)
        assertEquals("Sleeping cat", entry.title)
        assertEquals(123L, entry.fetchedAtMs)
    }

    @Test
    fun `blank source host falls back to the url host without www`() {
        val store = ImageRefStore()

        val ref = store.register(url = "https://www.cdn.example.org/a.jpg")

        assertEquals("cdn.example.org", store.resolve(ref!!)!!.sourceHost)
    }

    @Test
    fun `refs increase monotonically and resolve trims the ref`() {
        val store = ImageRefStore()

        assertEquals("i1", store.register("https://img.example.com/a.jpg"))
        assertEquals("i2", store.register("http://img.example.com/b.jpg"))

        assertNotNull(store.resolve("  i2  "))
        assertNull(store.resolve("i3"))
        assertNull(store.resolve("nope"))
    }

    @Test
    fun `non http or malformed urls are rejected and consume no ref number`() {
        val store = ImageRefStore()
        val rejected = listOf(
            "",
            "   ",
            "ftp://img.example.com/a.jpg",
            "data:image/png;base64,AAAA",
            "/images/a.jpg",
            "img.example.com/a.jpg",
            "https:///a.jpg",
            "https://exa mple.com/a.jpg",
            "//img.example.com/a.jpg",
        )

        for (url in rejected) {
            assertNull("url <$url> must be rejected", store.register(url))
        }

        assertEquals("i1", store.register("https://img.example.com/ok.jpg"))
    }

    @Test
    fun `store holds at most 32 entries and evicts the oldest first`() {
        assertEquals(32, ImageRefStore.MAX_ENTRIES)
        val store = ImageRefStore()
        repeat(ImageRefStore.MAX_ENTRIES) { index ->
            store.register("https://img.example.com/$index.jpg")
        }
        assertNotNull("i1 still present at exactly the bound", store.resolve("i1"))
        assertNotNull("i32 present at the bound", store.resolve("i32"))

        assertEquals("i33", store.register("https://img.example.com/new.jpg"))

        assertNull("oldest ref evicted by the 33rd registration", store.resolve("i1"))
        assertNotNull(store.resolve("i2"))
        assertNotNull(store.resolve("i33"))

        // A rejected URL at the bound stores nothing, evicts nothing, and consumes no ref.
        assertNull(store.register("ftp://img.example.com/rejected.jpg"))
        assertNotNull("oldest live ref survives a rejected registration at the bound", store.resolve("i2"))
        assertNotNull(store.resolve("i33"))

        assertEquals("i34", store.register("https://img.example.com/newer.jpg"))

        assertNull("second-oldest ref evicted by the 34th registration", store.resolve("i2"))
        assertNotNull(store.resolve("i3"))
        assertNotNull(store.resolve("i34"))
    }

    @Test
    fun `clear drops every entry but refs are never reused`() {
        val store = ImageRefStore()
        val first = store.register("https://img.example.com/a.jpg")
        assertEquals("i1", first)

        store.clear()

        assertNull(store.resolve("i1"))
        val next = store.register("https://img.example.com/b.jpg")
        assertEquals("i2", next)
        assertNull("a cleared ref must not resolve to the later image", store.resolve("i1"))
        assertEquals("https://img.example.com/b.jpg", store.resolve("i2")!!.url)
    }

    @Test
    fun `two store instances do not share entries`() {
        val a = ImageRefStore()
        val b = ImageRefStore()
        val ref = a.register("https://img.example.com/a.jpg")

        assertNotNull(a.resolve(ref!!))
        assertNull("a fresh default store must not resolve another instance's ref", b.resolve(ref))
    }

    @Test
    fun `concurrent registrations stay unique and bounded`() {
        val store = ImageRefStore()
        val threadCount = 8
        val perThread = 8
        val refs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = (0 until threadCount).map { t ->
            Thread {
                repeat(perThread) { n ->
                    store.register("https://img.example.com/t$t-$n.jpg")?.let { refs += it }
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach {
            it.join(5_000L)
            assertFalse("worker did not finish", it.isAlive)
        }

        assertEquals(threadCount * perThread, refs.size)
        assertEquals("every registration got a distinct ref", refs.size, refs.toSet().size)
        val live = refs.count { store.resolve(it) != null }
        assertTrue("at most MAX_ENTRIES live, was $live", live <= ImageRefStore.MAX_ENTRIES)
        assertEquals(ImageRefStore.MAX_ENTRIES, live)
    }
}
