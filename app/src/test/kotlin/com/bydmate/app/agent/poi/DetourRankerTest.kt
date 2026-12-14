package com.bydmate.app.agent.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-geometry contract of [DetourRanker]: ranking, the detour-budget filter and the honest
 * labelling (every ranked candidate is an [DetourBasis.ESTIMATE] with no traffic time attached).
 */
class DetourRankerTest {

    private val a = RouteAnchor(0.0, 0.0)
    private val b = RouteAnchor(0.0, 0.1)

    @Test
    fun `on-segment candidate ranks first with zero detour`() {
        val near = candidate("near", 0.0, 0.05)
        val far = candidate("far", 0.02, 0.05)

        val ranked = DetourRanker.rank(request(listOf(a, b)), listOf(far, near))

        assertEquals(listOf("near", "far"), ranked.map { it.candidate.id })
        assertEquals(0, ranked.first().detourMeters)
    }

    @Test
    fun `candidates beyond the detour budget are dropped`() {
        val near = candidate("near", 0.0, 0.05)
        val far = candidate("far", 0.5, 0.05)

        val ranked = DetourRanker.rank(request(listOf(a, b), maxDetour = 100), listOf(near, far))

        assertEquals(listOf("near"), ranked.map { it.candidate.id })
    }

    @Test
    fun `zero budget still keeps the on-route candidate`() {
        val near = candidate("near", 0.0, 0.05)
        val far = candidate("far", 0.02, 0.05)

        val ranked = DetourRanker.rank(request(listOf(a, b), maxDetour = 0), listOf(near, far))

        assertEquals(listOf("near"), ranked.map { it.candidate.id })
    }

    @Test
    fun `fewer than two anchors yields no ranking`() {
        val candidates = listOf(candidate("near", 0.0, 0.05))

        assertTrue(DetourRanker.rank(request(emptyList()), candidates).isEmpty())
        assertTrue(DetourRanker.rank(request(listOf(a)), candidates).isEmpty())
    }

    @Test
    fun `empty candidates yield empty ranking`() {
        assertTrue(DetourRanker.rank(request(listOf(a, b)), emptyList()).isEmpty())
    }

    @Test
    fun `limit caps the ranking after sorting`() {
        val far = candidate("far", 0.03, 0.05)
        val mid = candidate("mid", 0.01, 0.05)
        val near = candidate("near", 0.0, 0.05)

        val ranked = DetourRanker.rank(request(listOf(a, b), limit = 2), listOf(far, mid, near))

        assertEquals(listOf("near", "mid"), ranked.map { it.candidate.id })
    }

    @Test
    fun `ranking is sorted by ascending detour`() {
        val far = candidate("far", 0.03, 0.05)
        val mid = candidate("mid", 0.01, 0.05)
        val near = candidate("near", 0.0, 0.05)

        val ranked = DetourRanker.rank(request(listOf(a, b)), listOf(far, near, mid))

        assertEquals(listOf("near", "mid", "far"), ranked.map { it.candidate.id })
    }

    @Test
    fun `equal detours break by progress along the chain`() {
        val anchors = listOf(RouteAnchor(0.0, 0.0), RouteAnchor(0.0, 0.1), RouteAnchor(0.0, 0.2))
        // Mirror images on the two segments: identical geometric detours, different progress.
        val first = candidate("first", 0.01, 0.05)
        val second = candidate("second", 0.01, 0.15)

        val ranked = DetourRanker.rank(request(anchors), listOf(second, first))

        assertEquals(2, ranked.size)
        assertEquals(ranked[0].detourMeters, ranked[1].detourMeters)
        assertEquals(listOf("first", "second"), ranked.map { it.candidate.id })
        assertTrue(ranked[0].progressFraction < ranked[1].progressFraction)
        assertTrue(ranked.all { it.progressFraction in 0.0..1.0 })
    }

    @Test
    fun `every ranked candidate is an estimate with no traffic time`() {
        val ranked = DetourRanker.rank(
            request(listOf(a, b)),
            listOf(candidate("near", 0.0, 0.05), candidate("mid", 0.01, 0.05)),
        )

        assertTrue(ranked.isNotEmpty())
        assertTrue(ranked.all { it.basis == DetourBasis.ESTIMATE })
        assertTrue(ranked.all { it.detourSeconds == null })
    }

    private fun candidate(id: String, lat: Double, lon: Double) =
        PoiCandidate(id, "Place $id", PoiKind.FUEL, lat, lon)

    private fun request(
        anchors: List<RouteAnchor>,
        maxDetour: Int = PoiSearchRequest.DEFAULT_MAX_DETOUR_METERS,
        limit: Int = PoiSearchRequest.DEFAULT_LIMIT,
    ) = PoiSearchRequest(PoiKind.FUEL, anchors, maxDetour, limit)
}
