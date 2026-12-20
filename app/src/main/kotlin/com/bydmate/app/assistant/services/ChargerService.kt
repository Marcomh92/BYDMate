package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.CorridorBounds
import com.bydmate.app.agent.poi.PoiKind
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.ChargerPort
import com.bydmate.app.assistant.ports.ChargerQuery
import com.bydmate.app.assistant.ports.ChargerRecord
import com.bydmate.app.assistant.ports.ChargerSearchOutcome
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.charging.ChargerSelection
import com.bydmate.app.data.charging.ChargerStation
import com.bydmate.app.voice.VoiceLanguage
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [ChargerPort] over the existing charger search chain (Section 4.7; P3-U2).
 *
 * The search is anchored around the car (`near=here`), a geocoded `area` (which wins over
 * `near`), the destination of the assistant-tracked route, or the corridor of that route: the
 * bounding-box centre with a covering radius clamped to [DEFAULT_RADIUS_METERS]..[MAX_RADIUS_METERS]
 * (the old 30–100 km limits). The charger client takes one circle, so on a long route the 100 km
 * cap covers the middle of the corridor only. Its stations are then ranked and filtered by
 * [com.bydmate.app.agent.poi.DetourRanker], so only stations inside the 4 km detour budget are
 * returned as "along the route".
 *
 * A text destination or stop of the stored route is re-anchored through [GeocodeChain] (Places
 * text search, then the Android Geocoder), never the city-level weather geocoder that only
 * serves `area`. A route-relative request fails with [PortFailure.NO_ROUTE] only when neither
 * the route store nor the navdata hub (a route the driver started in a navigation app) reports
 * a route; when a route exists but no corridor can be built, the search falls back to a
 * [DEFAULT_RADIUS_METERS] circle around the destination or the car (nearest first, no detour
 * ranking), and [PortFailure.NO_LOCATION] when neither point is known.
 *
 * The car's configured connector (`charge_connector`) filters stations whose connectors the
 * source reports: a station without a fitting connector is dropped, and power and free
 * connectors are read from the fitting connectors only. Sources that report no connectors (the
 * Malanka gateway, OpenStreetMap) cannot be checked, so their stations stay in with
 * [ChargerRecord.powerKw] and [ChargerRecord.freeConnectors] null instead of guessed. `network`
 * matches the operator or the station name (case-insensitive) and `minKw` drops stations whose
 * power is below it or unknown.
 *
 * Stations are ordered nearest first, or by detour for a route search, and capped at
 * [MAX_MATCHES] with [ChargerSearchOutcome.Matches.totalFound] taken before the cap. Context
 * resolution (geocoding a text route destination or an area) and the charger lookup share
 * [SEARCH_BUDGET_MS], just under [AssistantBudgets.TOOL_TIMEOUT_MS]: the lookup gets what the
 * resolution left, at least [MIN_FETCH_BUDGET_MS], so a stalled chain answers
 * [PortFailure.TIMEOUT] itself; outcomes carry typed values only.
 */
@Singleton
class ChargerService @Inject constructor(
    private val chargers: ChargerSearchClient,
    private val location: CurrentLocationSource,
    private val navigation: NavigationStateStore,
    private val geocoder: WeatherClient,
    private val geocodeChain: GeocodeChain,
    private val settings: AssistantSettings,
) : ChargerPort {

    /** Test seam: wall clock for the hub route read. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Test seam: monotonic clock (milliseconds) used to derive the charger lookup window. */
    internal var monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }

    override suspend fun search(query: ChargerQuery): ChargerSearchOutcome =
        withTimeoutOrNull(AssistantBudgets.TOOL_TIMEOUT_MS) { searchWithinBudget(query) }
            ?: ChargerSearchOutcome.Failure(PortFailure.TIMEOUT)

    private suspend fun searchWithinBudget(query: ChargerQuery): ChargerSearchOutcome {
        val startedMs = monotonicMs()
        val connector = settings.chargeConnector()
        val language = settings.voiceLanguage()
        val scope = when (val resolved = resolveScope(query, language)) {
            is ScopeOutcome.Rejected -> return ChargerSearchOutcome.Failure(resolved.reason)
            is ScopeOutcome.Ready -> resolved.scope
        }
        val lookupBudget = backendBudgetMs(monotonicMs() - startedMs)
        val found = withTimeoutOrNull(lookupBudget) {
            chargers.find(scope.center.lat, scope.center.lon, scope.radiusMeters, connector)
        } ?: return ChargerSearchOutcome.Failure(PortFailure.TIMEOUT)
        return found.fold(
            onSuccess = { result -> matches(result, query, connector, scope) },
            onFailure = { error ->
                Log.w(TAG, "charger search failed: ${error.javaClass.simpleName}")
                ChargerSearchOutcome.Failure(PortFailure.FAILED)
            },
        )
    }

    /** Resolves where the charger search is centred; [query.area] wins over [ChargerQuery.near]. */
    private suspend fun resolveScope(query: ChargerQuery, language: VoiceLanguage): ScopeOutcome {
        val area = query.area?.trim().takeUnless { it.isNullOrEmpty() }
        if (area != null) {
            val point = geocodeArea(geocoder, area, language)
            val anchor = point.getOrNull() ?: return ScopeOutcome.Rejected(point.geocodeFailure())
            return ScopeOutcome.Ready(SearchScope(anchor, DEFAULT_RADIUS_METERS, anchor, routeAnchors = null))
        }
        val origin = location.current()
        if (origin == null) Log.i(TAG, "search origin missing: ${describeFixGate()}")
        return when (query.near) {
            PlaceNear.ROUTE -> routeScope(origin)
            PlaceNear.DESTINATION -> destinationScope(origin)
            PlaceNear.HERE -> {
                val here = origin ?: return ScopeOutcome.Rejected(PortFailure.NO_LOCATION)
                ScopeOutcome.Ready(SearchScope(here, DEFAULT_RADIUS_METERS, here, routeAnchors = null))
            }
        }
    }

    /**
     * Scope of an on-route charger search: the corridor box when the route can be anchored, else
     * the destination or car fallback. Only a missing route is `no_route`: one in neither the
     * route store nor the navdata hub. A hub-only route with a destination in its route facts is
     * geocoded like a stored one; without one the search runs around the car with
     * [HUB_DESTINATION_UNKNOWN_HINT]. The route is resolved once within [ROUTE_ANCHOR_BUDGET_MS],
     * and the resolved destination anchor is reused for the fallback.
     */
    private suspend fun routeScope(origin: RouteAnchor?): ScopeOutcome {
        val route = when (val found = navigation.searchRoute(nowMs())) {
            SearchRoute.None -> {
                Log.i(TAG, "route search rejected: no stored route and no route from the navdata hub")
                return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
            }
            SearchRoute.HubDestinationUnknown -> return hubDestinationUnknownScope(origin)
            is SearchRoute.Known -> found.route
        }
        val anchors = withTimeoutOrNull(ROUTE_ANCHOR_BUDGET_MS) {
            resolveRouteAnchors(route, origin, geocodeChain::anchor)
        }
        val chain = anchors?.chain
        val bounds = chain?.let(CorridorBounds::of)
        if (chain != null && bounds != null) {
            val center = RouteAnchor(bounds.centerLat(), bounds.centerLon())
            val radius = bounds.coveringRadiusMeters().coerceIn(DEFAULT_RADIUS_METERS, MAX_RADIUS_METERS)
            val scope = SearchScope(center, radius, reference = origin ?: chain.first(), routeAnchors = chain)
            return ScopeOutcome.Ready(scope)
        }
        if (anchors == null) {
            Log.i(TAG, "route search: route anchor resolution timed out, falling back to destination or car")
        } else {
            Log.i(TAG, "route search: route stored but no corridor, falling back to destination or car")
        }
        val destination = anchors?.destination
        val hint = if (destination != null) ROUTE_FALLBACK_DESTINATION_HINT else ROUTE_FALLBACK_CAR_HINT
        return destinationOrCarScope(destination, origin, hint)
    }

    /** Scope of a near-destination charger search; only a missing route is `no_route`. */
    private suspend fun destinationScope(origin: RouteAnchor?): ScopeOutcome {
        val route = when (val found = navigation.searchRoute(nowMs())) {
            SearchRoute.None -> {
                Log.i(TAG, "destination search rejected: no stored route and no route from the navdata hub")
                return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
            }
            SearchRoute.HubDestinationUnknown -> return hubDestinationUnknownScope(origin)
            is SearchRoute.Known -> found.route
        }
        val destination = withTimeoutOrNull(ROUTE_ANCHOR_BUDGET_MS) {
            routeDestinationAnchor(route, geocodeChain::anchor)
        }
        if (destination != null) return destinationOrCarScope(destination, origin, hint = null)
        Log.i(TAG, "destination search: destination point unknown, falling back to the car")
        return destinationOrCarScope(destination = null, origin = origin, hint = DESTINATION_FALLBACK_CAR_HINT)
    }

    /** Scope for a route only the hub reports, whose destination is not visible: the car, with [HUB_DESTINATION_UNKNOWN_HINT]. */
    private fun hubDestinationUnknownScope(origin: RouteAnchor?): ScopeOutcome {
        Log.i(TAG, "route search: navigation active but destination not visible, searching near the car")
        return destinationOrCarScope(destination = null, origin = origin, hint = HUB_DESTINATION_UNKNOWN_HINT)
    }

    /**
     * Scope for a request whose route point is unavailable: a [DEFAULT_RADIUS_METERS] circle
     * around the resolved [destination], else around the car. `NO_LOCATION` when neither is
     * known; the route is stored, so this is never `no_route`. [hint] tells the model where the
     * stations actually are, or is null when the destination resolved directly.
     */
    private fun destinationOrCarScope(destination: RouteAnchor?, origin: RouteAnchor?, hint: String?): ScopeOutcome {
        val anchor = destination ?: origin ?: return ScopeOutcome.Rejected(PortFailure.NO_LOCATION)
        return ScopeOutcome.Ready(
            SearchScope(anchor, DEFAULT_RADIUS_METERS, anchor, routeAnchors = null, hint = hint),
        )
    }

    private sealed interface ScopeOutcome {
        data class Ready(val scope: SearchScope) : ScopeOutcome

        data class Rejected(val reason: PortFailure) : ScopeOutcome
    }

    /**
     * Anchors of one charger search: [center] and [radiusMeters] are handed to the charger
     * client, [reference] measures the straight-line distance on the record, [routeAnchors]
     * is the corridor chain that ranks and annotates a route search by detour and [hint] is
     * model-facing guidance carried in the outcome when the search fell back to another anchor
     * (null when the request was honored as asked).
     */
    private data class SearchScope(
        val center: RouteAnchor,
        val radiusMeters: Int,
        val reference: RouteAnchor,
        val routeAnchors: List<RouteAnchor>?,
        val hint: String? = null,
    )

    private fun matches(
        found: ChargerSearchClient.Found,
        query: ChargerQuery,
        connector: ChargeConnector,
        scope: SearchScope,
    ): ChargerSearchOutcome {
        val network = query.network?.trim()?.takeIf { it.isNotEmpty() }
        val candidates = found.stations.mapNotNull { station ->
            station.toCandidate(connector, query.minKw, network, scope)
        }
        val anchors = scope.routeAnchors
        val ordered = if (anchors != null) rankOnRoute(candidates, anchors) else candidates.sortedWith(DISTANCE_ORDER)
        val stations = ordered.take(query.limit.coerceIn(0, MAX_MATCHES)).map { it.record }
        Log.i(TAG, "charger search backend=${found.source.code} matches=${stations.size} total=${ordered.size}")
        return ChargerSearchOutcome.Matches(
            stations,
            totalFound = ordered.size,
            backend = found.source.code,
            hint = scope.hint?.takeIf { stations.isNotEmpty() },
        )
    }

    /**
     * Route ranking: [rankByDetour] runs the stations through the shared `DetourRanker` budget
     * and order, so a station off the route is dropped instead of being offered as on the way.
     */
    private fun rankOnRoute(candidates: List<Candidate>, anchors: List<RouteAnchor>): List<Candidate> {
        val indexed = candidates.withIndex().associate { (index, candidate) -> index.toString() to candidate }
        val points = candidates.mapIndexed { index, candidate ->
            DetourPoint(id = index.toString(), name = candidate.record.name, lat = candidate.lat, lon = candidate.lon)
        }
        return rankByDetour(anchors, points, PoiKind.CHARGING).mapNotNull { ranked ->
            val candidate = indexed[ranked.id] ?: return@mapNotNull null
            val detourMin = detourMinutes(seconds = null, meters = ranked.detourMeters)
            candidate.copy(record = candidate.record.copy(detourMin = detourMin))
        }
    }

    /**
     * One station as the model sees it, or null when it fails a filter: no car connector, a
     * network mismatch or too little (or unknown) power. A station whose source reports no
     * connectors is kept with unknown power and occupancy; only a source that reports
     * connectors can prove the station lacks the car's type.
     */
    private fun ChargerStation.toCandidate(
        connector: ChargeConnector,
        minKw: Int?,
        network: String?,
        scope: SearchScope,
    ): Candidate? {
        if (network != null && !matchesNetwork(network)) return null
        val reported = connectors
        val own = when {
            reported == null -> null
            else -> ChargerSelection.summarize(reported, connector) ?: return null
        }
        val powerKw = own?.maxPowerKw
        if (minKw != null && (powerKw == null || powerKw < minKw)) return null
        val freeConnectors = own?.let { summary -> if (summary.unknown < summary.total) summary.free else null }
        val distanceKm = round1(
            PlaceGeometry.distanceMeters(scope.reference.lat, scope.reference.lon, lat, lon) / METERS_PER_KM,
        )
        val record = ChargerRecord(
            name = name,
            address = address?.trim()?.takeIf { it.isNotEmpty() },
            operator = operator?.trim()?.takeIf { it.isNotEmpty() },
            lat = lat,
            lon = lon,
            powerKw = powerKw,
            freeConnectors = freeConnectors,
            distanceKm = distanceKm,
        )
        return Candidate(record, lat, lon)
    }

    private data class Candidate(val record: ChargerRecord, val lat: Double, val lon: Double)

    internal companion object {
        const val TAG = "ChargerService"

        /** The tool asks for at most five stations; a larger request is capped here. */
        const val MAX_MATCHES = 5

        /**
         * Context resolution plus the charger lookup, measured from the start of the search,
         * just under the 10 s tool timeout so the service answers `timeout` itself; the lookup
         * gets what the resolution left, at least [MIN_FETCH_BUDGET_MS].
         */
        const val SEARCH_BUDGET_MS = 9_500L

        /** Smallest charger lookup window granted after context resolution used nearly all of [SEARCH_BUDGET_MS]. */
        const val MIN_FETCH_BUDGET_MS = 1_000L

        /** Radius around the car, an area or the destination (the old 30 km default). */
        const val DEFAULT_RADIUS_METERS = 30_000

        /** Cap on a route corridor's covering radius (the old 100 km limit). */
        const val MAX_RADIUS_METERS = 100_000

        const val METERS_PER_KM = 1_000.0

        /** Outcome hint for an on-route search with no corridor that fell back to the destination. */
        const val ROUTE_FALLBACK_DESTINATION_HINT =
            "No route corridor was available, so these stations are near the destination, not " +
                "along the route. Say where they are; offer to search near the car or in an area."

        /** Outcome hint for an on-route search with no corridor that fell back to the car. */
        const val ROUTE_FALLBACK_CAR_HINT =
            "No route corridor was available, so these stations are near the car, not along the " +
                "route. Say where they are; offer to search near the destination or in an area."

        /** Outcome hint for a near-destination search whose destination point is unknown. */
        const val DESTINATION_FALLBACK_CAR_HINT =
            "The destination point is unknown, so these stations are near the car, not near the " +
                "destination. Say where they are; offer to search in an area."

        private val DISTANCE_ORDER: Comparator<Candidate> = compareBy<Candidate> { it.record.distanceKm ?: Double.MAX_VALUE }
    }
}

/**
 * Charger lookup window left from [ChargerService.SEARCH_BUDGET_MS] after [elapsedMs] of context
 * resolution, never below [ChargerService.MIN_FETCH_BUDGET_MS]. Context resolution and the lookup
 * share the search budget, so the anchor phase always leaves the lookup a workable window inside
 * [AssistantBudgets.TOOL_TIMEOUT_MS].
 */
private fun backendBudgetMs(elapsedMs: Long): Long =
    (ChargerService.SEARCH_BUDGET_MS - elapsedMs.coerceAtLeast(0L))
        .coerceAtLeast(ChargerService.MIN_FETCH_BUDGET_MS)

/** True when the station's operator or name contains [network], ignoring case. */
private fun ChargerStation.matchesNetwork(network: String): Boolean =
    operator.orEmpty().contains(network, ignoreCase = true) || name.contains(network, ignoreCase = true)
