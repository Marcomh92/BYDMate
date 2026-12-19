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
 * cap covers the middle of the corridor only. A route-relative request needs a fresh tracked
 * route (INV-310 asks instead of guessing when there is none) and a complete anchor chain, else
 * it fails with [PortFailure.NO_ROUTE]; its stations are then ranked and filtered by
 * [com.bydmate.app.agent.poi.DetourRanker], so only stations inside the 4 km detour budget are
 * returned as "along the route".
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
 * [MAX_MATCHES] with [ChargerSearchOutcome.Matches.totalFound] taken before the cap. The lookup
 * runs inside [SEARCH_BUDGET_MS], just under the tool budget, so a stalled chain answers
 * [PortFailure.TIMEOUT] itself; outcomes carry typed values only.
 */
@Singleton
class ChargerService @Inject constructor(
    private val chargers: ChargerSearchClient,
    private val location: CurrentLocationSource,
    private val navigation: NavigationStateStore,
    private val geocoder: WeatherClient,
    private val settings: AssistantSettings,
) : ChargerPort {

    /** Test seam: wall clock that rejects an active route older than [NavigationStateStore.MAX_ROUTE_AGE_MS]. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override suspend fun search(query: ChargerQuery): ChargerSearchOutcome =
        withTimeoutOrNull(AssistantBudgets.TOOL_TIMEOUT_MS) { searchWithinBudget(query) }
            ?: ChargerSearchOutcome.Failure(PortFailure.TIMEOUT)

    private suspend fun searchWithinBudget(query: ChargerQuery): ChargerSearchOutcome {
        val connector = settings.chargeConnector()
        val language = settings.voiceLanguage()
        val scope = when (val resolved = resolveScope(query, language)) {
            is ScopeOutcome.Rejected -> return ChargerSearchOutcome.Failure(resolved.reason)
            is ScopeOutcome.Ready -> resolved.scope
        }
        val found = withTimeoutOrNull(SEARCH_BUDGET_MS) {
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
        return when (query.near) {
            PlaceNear.ROUTE -> routeScope(origin, language)
            PlaceNear.DESTINATION -> destinationScope(language)
            PlaceNear.HERE -> {
                val here = origin ?: return ScopeOutcome.Rejected(PortFailure.NO_LOCATION)
                ScopeOutcome.Ready(SearchScope(here, DEFAULT_RADIUS_METERS, here, routeAnchors = null))
            }
        }
    }

    private suspend fun routeScope(origin: RouteAnchor?, language: VoiceLanguage): ScopeOutcome {
        val route = navigation.activeRoute(nowMs()) ?: return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
        val geocode: suspend (String) -> RouteAnchor? = { name -> geocodeAny(geocoder, name, language) }
        val anchors = routeAnchorChain(route, origin, geocode) ?: return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
        val bounds = CorridorBounds.of(anchors) ?: return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
        val center = RouteAnchor(bounds.centerLat(), bounds.centerLon())
        val radius = bounds.coveringRadiusMeters().coerceIn(DEFAULT_RADIUS_METERS, MAX_RADIUS_METERS)
        val scope = SearchScope(center, radius, reference = origin ?: anchors.first(), routeAnchors = anchors)
        return ScopeOutcome.Ready(scope)
    }

    private suspend fun destinationScope(language: VoiceLanguage): ScopeOutcome {
        val route = navigation.activeRoute(nowMs()) ?: return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
        val geocode: suspend (String) -> RouteAnchor? = { name -> geocodeAny(geocoder, name, language) }
        val destination = routeDestinationAnchor(route, geocode) ?: return ScopeOutcome.Rejected(PortFailure.NO_ROUTE)
        return ScopeOutcome.Ready(SearchScope(destination, DEFAULT_RADIUS_METERS, destination, routeAnchors = null))
    }

    private sealed interface ScopeOutcome {
        data class Ready(val scope: SearchScope) : ScopeOutcome

        data class Rejected(val reason: PortFailure) : ScopeOutcome
    }

    /**
     * Anchors of one charger search: [center] and [radiusMeters] are handed to the charger
     * client, [reference] measures the straight-line distance on the record and [routeAnchors]
     * is the corridor chain that ranks and annotates a route search by detour.
     */
    private data class SearchScope(
        val center: RouteAnchor,
        val radiusMeters: Int,
        val reference: RouteAnchor,
        val routeAnchors: List<RouteAnchor>?,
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
        return ChargerSearchOutcome.Matches(stations, totalFound = ordered.size, backend = found.source.code)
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

    private fun ChargerStation.matchesNetwork(network: String): Boolean =
        operator.orEmpty().contains(network, ignoreCase = true) || name.contains(network, ignoreCase = true)

    private data class Candidate(val record: ChargerRecord, val lat: Double, val lon: Double)

    private companion object {
        const val TAG = "ChargerService"

        /** The tool asks for at most five stations; a larger request is capped here. */
        const val MAX_MATCHES = 5

        /** Client budget: just under the 10 s tool policy so the service answers `timeout` itself. */
        const val SEARCH_BUDGET_MS = 9_500L

        /** Radius around the car, an area or the destination (the old 30 km default). */
        const val DEFAULT_RADIUS_METERS = 30_000

        /** Cap on a route corridor's covering radius (the old 100 km limit). */
        const val MAX_RADIUS_METERS = 100_000

        const val METERS_PER_KM = 1_000.0

        val DISTANCE_ORDER: Comparator<Candidate> = compareBy<Candidate> { it.record.distanceKm ?: Double.MAX_VALUE }
    }
}
