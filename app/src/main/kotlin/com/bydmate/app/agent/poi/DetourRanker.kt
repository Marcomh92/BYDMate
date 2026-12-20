package com.bydmate.app.agent.poi

import com.bydmate.app.data.automation.PlaceGeometry

/**
 * Ranks candidates by the extra distance their stop adds to the route.
 *
 * The route is the chain of known anchors (start, the stops the app added, destination), not the
 * driven polyline: Maps exposes no active-route geometry, so the measurement is the triangle excess
 * `|a→c| + |c→b| − |a→b|` over the straight line between two anchors. That *underestimates* a real
 * detour and is therefore labelled [DetourBasis.ESTIMATE] — the tool must present it as an
 * estimate and must never print it as traffic-aware. A traffic-aware backend replaces this ranking with real route
 * times (U9b) and keeps the same result shape.
 *
 * Pure and deterministic: no Android types, no clock, no I/O, so the contract is unit-testable.
 */
object DetourRanker {

    /**
     * Candidates sorted by detour for [request], capped to its limit. Fewer than two anchors yields
     * an empty list: without a segment there is no detour to report.
     */
    fun rank(request: PoiSearchRequest, candidates: List<PoiCandidate>): List<RankedPoi> {
        if (request.anchors.size < 2) return emptyList()
        return candidates
            .mapNotNull { candidate -> measure(candidate, request.anchors, request.maxDetourMeters) }
            .sortedWith(compareBy<RankedPoi> { it.detourMeters }.thenBy { it.progressFraction })
            .take(request.limit)
    }

    private fun measure(candidate: PoiCandidate, anchors: List<RouteAnchor>, maxDetour: Int): RankedPoi? {
        val segments = anchors.size - 1
        var bestDetour = Int.MAX_VALUE
        var bestProgress = 0.0
        for (index in 0 until segments) {
            val from = anchors[index]
            val to = anchors[index + 1]
            val direct = distanceMeters(from, to)
            val viaCandidate = distanceMeters(from, candidate) + distanceMeters(candidate, to)
            val detour = (viaCandidate - direct).coerceAtLeast(0.0)
            if (detour < bestDetour) {
                bestDetour = detour.toInt()
                bestProgress = (index + projection(candidate, from, to)) / segments
            }
        }
        if (bestDetour > maxDetour) return null
        return RankedPoi(
            candidate = candidate,
            detourMeters = bestDetour,
            progressFraction = bestProgress.coerceIn(0.0, 1.0),
            basis = DetourBasis.ESTIMATE,
        )
    }

    /** Where the candidate falls between [from] and [to], 0..1, by its projection on the segment. */
    private fun projection(candidate: PoiCandidate, from: RouteAnchor, to: RouteAnchor): Double {
        val dx = to.lon - from.lon
        val dy = to.lat - from.lat
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared == 0.0) return 0.0
        val t = ((candidate.lon - from.lon) * dx + (candidate.lat - from.lat) * dy) / lengthSquared
        return t.coerceIn(0.0, 1.0)
    }

    private fun distanceMeters(from: RouteAnchor, to: RouteAnchor): Double =
        PlaceGeometry.distanceMeters(from.lat, from.lon, to.lat, to.lon)

    private fun distanceMeters(from: RouteAnchor, to: PoiCandidate): Double =
        PlaceGeometry.distanceMeters(from.lat, from.lon, to.lat, to.lon)

    private fun distanceMeters(from: PoiCandidate, to: RouteAnchor): Double =
        PlaceGeometry.distanceMeters(from.lat, from.lon, to.lat, to.lon)
}
