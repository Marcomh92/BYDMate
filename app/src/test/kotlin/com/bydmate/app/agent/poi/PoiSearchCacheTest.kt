package com.bydmate.app.agent.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * TTL + LRU contract of [PoiSearchCache]: a repeated search within three minutes is free, then
 * it expires; the map stays bounded no matter how many corridors are visited.
 */
class PoiSearchCacheTest {

    private lateinit var cache: PoiSearchCache

    @Before
    fun setup() {
        cache = PoiSearchCache()
    }

    @Test
    fun `miss on empty cache`() {
        assertNull(cache.get("osm:box:5", 1_000L))
    }

    @Test
    fun `hit within the ttl`() {
        val value = listOf(PoiCandidate("id", "Лукойл", PoiKind.FUEL, 55.0, 37.0))

        cache.put("osm:box:5", 1_000L, value)

        assertEquals(value, cache.get("osm:box:5", 1_000L + 180_000L))
    }

    @Test
    fun `expired entries are dropped on read`() {
        cache.put("osm:box:5", 1_000L, listOf(PoiCandidate("id", "Лукойл", PoiKind.FUEL, 55.0, 37.0)))

        assertNull(cache.get("osm:box:5", 1_000L + 180_001L))
        assertNull(cache.get("osm:box:5", 1_000L + 180_001L))
    }

    @Test
    fun `overwrite wins`() {
        val first = listOf(PoiCandidate("id-1", "Лукойл", PoiKind.FUEL, 55.0, 37.0))
        val second = listOf(PoiCandidate("id-2", "Садко", PoiKind.FUEL, 55.1, 37.1))

        cache.put("key", 1_000L, first)
        cache.put("key", 2_000L, second)

        assertEquals(second, cache.get("key", 3_000L))
    }

    @Test
    fun `eldest entry is evicted past the bound`() {
        repeat(33) { index ->
            cache.put("key-$index", 1_000L + index, listOf(candidate(index)))
        }

        assertNull(cache.get("key-0", 2_000L))
        assertEquals(listOf(candidate(32)), cache.get("key-32", 2_000L))
    }

    @Test
    fun `recently read entry survives eviction`() {
        repeat(32) { index ->
            cache.put("key-$index", 1_000L + index, listOf(candidate(index)))
        }
        cache.get("key-0", 2_000L)
        cache.put("key-32", 3_000L, listOf(candidate(32)))

        assertEquals(listOf(candidate(0)), cache.get("key-0", 4_000L))
        assertNull(cache.get("key-1", 4_000L))
    }

    @Test
    fun `clear forgets everything`() {
        cache.put("key", 1_000L, listOf(candidate(1)))
        cache.clear()

        assertNull(cache.get("key", 1_001L))
    }

    private fun candidate(index: Int) =
        PoiCandidate("id-$index", "Place $index", PoiKind.FUEL, 55.0, 37.0)
}
