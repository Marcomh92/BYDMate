package com.bydmate.app.agent.poi

import android.util.Log
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Picks the POI backend for a search and owns the honest-labelling rule.
 *
 * Settings decide, with one exception that keeps the feature usable: `auto` prefers Google when a
 * Maps Platform key is set, because only Google can measure a detour in real traffic, but falls back
 * to OSM when Google fails — the result is then labelled [DetourBasis.ESTIMATE], which is exactly
 * what a geometric ranking is. A user who chose `google` explicitly gets the failure instead: an
 * explicit setting is a promise, not a preference.
 *
 * The Google path spends two Routes calls per verified candidate (direct leg + via leg). Verification
 * is capped at [VERIFY_LIMIT] candidates picked by the cheap geometric ranking first, so one search
 * costs at most 1 Places + 8 Routes requests, and the direct legs are cached per segment for the
 * duration of that search.
 *
 * `brave` is an explicit-only source: the Brave place lookup ranks geometrically ([DetourBasis.ESTIMATE])
 * and never falls back to another provider, so a missing key fails with a hint instead of silently
 * switching. `auto` keeps its published contract: Google when a Maps key is set, else OSM.
 */
@Singleton
class PoiBackendResolver @Inject constructor(
    private val settings: SettingsRepository,
    private val overpass: OverpassPoiClient,
    private val places: GooglePlacesPoiClient,
    private val routes: GoogleRoutesDetourClient,
) {
    // Same method-injection reason as AgentTools: keeps existing constructor call sites in tests
    // intact. Null until Hilt injects it; the explicit brave source then fails with BRAVE_HINT.
    private var bravePlaces: BravePlacePoiClient? = null

    /** Called by Hilt after construction; call manually in unit tests of the explicit brave source. */
    @Inject
    internal fun injectBravePlaces(client: BravePlacePoiClient) {
        bravePlaces = client
    }

    /**
     * Runs [request] through the configured backend. [language] is the app's language code, used for
     * the place names Google/Brave return; OSM names are whatever the map holds.
     */
    suspend fun search(request: PoiSearchRequest, language: String): PoiSearchResult {
        // A corridor needs two anchors: with one there is no "on the way".
        if (request.anchors.size < 2) return PoiSearchResult.NoRoute
        settings.migrateLegacyPlaceDetailsToggle()
        return when (settings.getString(SettingsRepository.KEY_POI_SOURCE, "").trim().lowercase()) {
            SOURCE_OSM -> osm(request)
            SOURCE_GOOGLE -> {
                val apiKey = settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "").trim()
                if (apiKey.isEmpty()) PoiSearchResult.Failed(KEY_MISSING) else google(request, language, apiKey)
            }
            SOURCE_BRAVE, SOURCE_BRAVE_ALIAS -> brave(request, language)
            // auto (blank or unknown value): Google when a Maps key is set, else OSM.
            else -> {
                val apiKey = settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "").trim()
                if (apiKey.isEmpty()) osm(request) else autoSearch(request, language, apiKey)
            }
        }
    }

    private suspend fun brave(request: PoiSearchRequest, language: String): PoiSearchResult {
        val apiKey = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        if (apiKey.isEmpty()) return PoiSearchResult.Failed(BRAVE_KEY_MISSING)
        val client = bravePlaces ?: return PoiSearchResult.Failed(BRAVE_HINT)
        val candidates = client.search(request, apiKey, language)
            .getOrElse { return PoiSearchResult.Failed(reasonOf(it, BRAVE_HINT)) }
        val ranked = DetourRanker.rank(request, candidates)
        return if (ranked.isEmpty()) PoiSearchResult.NoCandidates
        else PoiSearchResult.Found(ranked, DetourBasis.ESTIMATE, source = SOURCE_BRAVE)
    }

    private suspend fun autoSearch(request: PoiSearchRequest, language: String, apiKey: String): PoiSearchResult {
        val googleResult = google(request, language, apiKey)
        if (googleResult !is PoiSearchResult.Failed) return googleResult
        // Auto is a preference, not a promise: a broken key or a quota must not remove the feature.
        Log.i(TAG, "google poi failed (${googleResult.reason}); falling back to OSM")
        return osm(request)
    }

    private suspend fun osm(request: PoiSearchRequest): PoiSearchResult =
        overpass.search(request).fold(
            onSuccess = { candidates ->
                val ranked = DetourRanker.rank(request, candidates)
                if (ranked.isEmpty()) PoiSearchResult.NoCandidates
                else PoiSearchResult.Found(ranked, DetourBasis.ESTIMATE, source = SOURCE_OSM)
            },
            onFailure = { PoiSearchResult.Failed(reasonOf(it, OSM_HINT)) },
        )

    private suspend fun google(
        request: PoiSearchRequest,
        language: String,
        apiKey: String,
    ): PoiSearchResult {
        val candidates = places.search(request, apiKey, language)
            .getOrElse { return PoiSearchResult.Failed(reasonOf(it, GOOGLE_HINT)) }
        // Cheap sort first: the traffic-aware verification is the expensive part.
        val estimated = DetourRanker.rank(request, candidates)
        if (estimated.isEmpty()) return PoiSearchResult.NoCandidates

        val verification = verify(estimated, request, apiKey)
        // Four different answers, four different messages: within budget, nothing measured, every
        // candidate unreachable, or the measurement failed / ran out of time.
        if (verification.verified.isEmpty()) return verification.outcome()
        val ranked = verification.verified
            .sortedBy { it.detourSeconds ?: Int.MAX_VALUE }
            .take(request.limit)
        return PoiSearchResult.Found(ranked, DetourBasis.TRAFFIC_AWARE, source = SOURCE_GOOGLE)
    }

    /**
     * Measures the traffic-aware detour for the geometric top few. The whole pass has a wall-clock
     * cap: a voice turn must answer, not wait out eight 8 s routes calls.
     *
     * Each candidate legitimately ends in one of four ways (unmeasurable segment, failed call, no
     * route at all, over budget), which is why the loop is a triage with `continue` rather than a
     * pipeline.
     */
    @Suppress("LoopWithTooManyJumpStatements")
    private suspend fun verify(
        estimated: List<RankedPoi>,
        request: PoiSearchRequest,
        apiKey: String,
    ): Verification {
        val directLegs = HashMap<Int, Result<MeasuredLeg?>>()
        val verified = ArrayList<RankedPoi>()
        var measured = 0
        var failures = 0
        var unreachable = 0
        val completed = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
            for (poi in estimated.take(VERIFY_LIMIT)) {
                currentCoroutineContext().ensureActive()
                val segment = segmentFor(request.anchors, poi.progressFraction) ?: continue
                // getOrPut is inline: the suspend call is legal here, and one direct leg serves
                // every candidate that falls on the same stretch of the route.
                val directResult = directLegs.getOrPut(segment.index) {
                    routes.measure(segment.from, segment.to, via = null, apiKey)
                }
                if (directResult.isFailure) {
                    failures++
                    continue
                }
                // null = the route has no driving connection on this segment, which is not a failure.
                val direct = directResult.getOrNull()
                if (direct == null) {
                    unreachable++
                    continue
                }
                val viaResult = routes.measure(
                    segment.from,
                    segment.to,
                    via = RouteAnchor(poi.candidate.lat, poi.candidate.lon),
                    apiKey,
                )
                if (viaResult.isFailure) {
                    failures++
                    continue
                }
                val viaLeg = viaResult.getOrNull()
                if (viaLeg == null) {
                    unreachable++
                    continue
                }
                measured++
                val extraMeters = (viaLeg.meters - direct.meters).coerceAtLeast(0)
                if (extraMeters > request.maxDetourMeters) continue
                verified += poi.copy(
                    detourMeters = extraMeters,
                    detourSeconds = (viaLeg.seconds - direct.seconds).coerceAtLeast(0),
                    basis = DetourBasis.TRAFFIC_AWARE,
                )
            }
        } != null
        return Verification(verified, measured, failures, unreachable, completed)
    }

    /** What the verification pass learned, and the honest answer when nothing was ranked. */
    private class Verification(
        val verified: List<RankedPoi>,
        private val measured: Int,
        private val failures: Int,
        private val unreachable: Int,
        private val completed: Boolean,
    ) {
        fun outcome(): PoiSearchResult = when {
            measured > 0 -> PoiSearchResult.NoCandidates
            failures > 0 -> PoiSearchResult.Failed(ROUTES_FAILED)
            // "No drivable route" is a claim about every candidate, so only a pass that actually
            // finished may make it; a pass cut short by the deadline reports a timeout instead.
            completed && unreachable > 0 -> PoiSearchResult.Unreachable
            !completed -> PoiSearchResult.Failed(ROUTES_TIMEOUT)
            // Nothing was measured and no branch explained why: that is not "nothing within
            // budget", it is "could not measure".
            else -> PoiSearchResult.Failed(ROUTES_FAILED)
        }
    }

    private class Segment(val index: Int, val from: RouteAnchor, val to: RouteAnchor)

    /** The anchor segment a candidate falls on, from its progress along the chain. */
    private fun segmentFor(anchors: List<RouteAnchor>, progress: Double): Segment? {
        if (anchors.size < 2) return null
        val index = (progress * (anchors.size - 1)).toInt().coerceIn(0, anchors.size - 2)
        return Segment(index, anchors[index], anchors[index + 1])
    }

    private fun reasonOf(error: Throwable, hint: String): String =
        "$hint: ${error.message ?: "network"}"

    companion object {
        /** `poi_source` values; blank means [SOURCE_AUTO]. */
        const val SOURCE_AUTO = "auto"
        const val SOURCE_OSM = "osm"
        const val SOURCE_GOOGLE = "google"
        const val SOURCE_BRAVE = "brave"
        /** Tool-name spelling accepted from restored/edited preferences alongside [SOURCE_BRAVE]. */
        const val SOURCE_BRAVE_ALIAS = "brave_place_search"

        private const val TAG = "PoiBackendResolver"

        /** Paying for a ranking nobody sees is pointless: verify only the geometric top few. */
        private const val VERIFY_LIMIT = 4

        /** Wall-clock cap for the whole verification pass; a voice turn must answer, not wait. */
        private const val VERIFY_TIMEOUT_MS = 12_000L
        private const val KEY_MISSING = "Google Maps Platform key required in settings"
        private const val BRAVE_KEY_MISSING = "Brave Search key required in settings"
        private const val OSM_HINT = "OSM search failed"
        private const val GOOGLE_HINT = "Google search failed"
        private const val BRAVE_HINT = "Brave search failed"
        private const val ROUTES_FAILED = "Routes API did not confirm any option"
        private const val ROUTES_TIMEOUT = "Routes API did not answer in time — repeat the request"
    }
}
