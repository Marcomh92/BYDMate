package com.bydmate.app.ui.assistant

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * In-memory LRU contract of [CardImageMemoryCache]: at most 8 bitmaps and 4 MB of pixels,
 * least-recently-used eviction in access order (reads refresh recency, re-put refreshes and
 * updates), and an entry larger than the whole byte budget is never retained. Bitmaps are
 * Robolectric shadow bitmaps sized by their pixel dimensions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CardImageCacheTest {

    private fun ready(widthPx: Int, heightPx: Int, description: String? = "cat"): CardImageState.Ready =
        CardImageState.Ready(
            bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).asImageBitmap(),
            description = description,
        )

    @Test
    fun `put then get returns the stored state and a miss returns null`() {
        val cache = CardImageMemoryCache()
        val state = ready(16, 16, description = "A cat")

        assertNull(cache.get("https://example.com/cat.jpg"))
        cache.put("https://example.com/cat.jpg", state)

        assertEquals(state, cache.get("https://example.com/cat.jpg"))
        assertEquals("A cat", cache.get("https://example.com/cat.jpg")?.description)
    }

    @Test
    fun `the ninth bitmap evicts the least recently used entry and reads refresh recency`() {
        val cache = CardImageMemoryCache()
        for (index in 1..8) {
            cache.put("https://example.com/$index.jpg", ready(16, 16))
        }
        // Reading entry 1 makes it most-recently-used, so entry 2 is now the eviction victim.
        cache.get("https://example.com/1.jpg")
        cache.put("https://example.com/9.jpg", ready(16, 16))

        assertNull("entry 2 was least recently used after the read refresh", cache.get("https://example.com/2.jpg"))
        assertEquals("cat", cache.get("https://example.com/1.jpg")?.description)
        assertEquals("cat", cache.get("https://example.com/9.jpg")?.description)
    }

    @Test
    fun `the byte budget evicts oldest entries while the bitmap count stays within its limit`() {
        val cache = CardImageMemoryCache()
        // Each bitmap is 1024*512*4 = 2 MB; two fit the 4 MB budget exactly, the third evicts the first.
        // The sanity read of big1 happens before big2 is put, so big1 stays the eldest entry
        // (an access-order get after big2 would refresh big1 and make big2 the victim instead).
        cache.put("https://example.com/big1.jpg", ready(1024, 512))
        assertEquals("cat", cache.get("https://example.com/big1.jpg")?.description)
        cache.put("https://example.com/big2.jpg", ready(1024, 512))

        cache.put("https://example.com/big3.jpg", ready(1024, 512))

        assertNull(cache.get("https://example.com/big1.jpg"))
        assertEquals("cat", cache.get("https://example.com/big2.jpg")?.description)
        assertEquals("cat", cache.get("https://example.com/big3.jpg")?.description)
    }

    @Test
    fun `re-putting a key updates its state and moves it to the newest position`() {
        val cache = CardImageMemoryCache()
        for (index in 1..8) {
            cache.put("https://example.com/$index.jpg", ready(16, 16))
        }
        cache.put("https://example.com/1.jpg", ready(16, 16, description = "updated"))

        cache.put("https://example.com/9.jpg", ready(16, 16))

        assertNull("entry 2 became least recently used after entry 1 was re-put", cache.get("https://example.com/2.jpg"))
        assertEquals("updated", cache.get("https://example.com/1.jpg")?.description)
    }

    @Test
    fun `an entry larger than the whole byte budget is not retained`() {
        val cache = CardImageMemoryCache()

        cache.put("https://example.com/huge.jpg", ready(1025, 1024))

        assertNull(cache.get("https://example.com/huge.jpg"))
    }

    @Test
    fun `cache limits stay at eight bitmaps and four megabytes`() {
        assertEquals(8, CardImageMemoryCache.MAX_BITMAPS)
        assertEquals(4 * 1024 * 1024, CardImageMemoryCache.MAX_BYTES)
    }
}

/*
 * Logic Verified: CardImageMemoryCache stores and returns the exact Ready state (bitmap and
 * description) by key and misses return null; the ninth distinct bitmap evicts the
 * least-recently-used entry in access order, where a get refreshes recency and a re-put both
 * updates the stored state and refreshes recency (the remove-then-put pin); the 4 MB pixel
 * budget evicts oldest entries independently of the 8-bitmap count cap (two 2 MB bitmaps fit
 * exactly, a third evicts the first); a single entry larger than the whole budget is trimmed
 * away immediately; the limit constants remain 8 and 4*1024*1024. The cache holds decoded
 * bitmaps in process memory only - it has no disk API, verified by the class surface.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none (Robolectric shadow bitmaps only).
 * Review Status: pending dedicated test review.
 */
