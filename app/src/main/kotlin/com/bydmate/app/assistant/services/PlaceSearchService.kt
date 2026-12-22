@file:Suppress("TooManyFunctions") // the service, its open-hours reader and the shared route helpers stay together

package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.OpeningHoursParser
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.place.PlaceDetailsResolver
import com.bydmate.app.agent.place.PlaceLookupResult
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.braveRefIdOf
import com.bydmate.app.agent.poi.CorridorBounds
import com.bydmate.app.agent.poi.DetourBasis
import com.bydmate.app.agent.poi.DetourRanker
import com.bydmate.app.agent.poi.PoiBackendResolver
import com.bydmate.app.agent.poi.PoiCandidate
import com.bydmate.app.agent.poi.PoiKind
import com.bydmate.app.agent.poi.PoiSearchRequest
import com.bydmate.app.agent.poi.PoiSearchResult
import com.bydmate.app.agent.poi.RankedPoi
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.voice.VoiceLanguage
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.round
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [PlaceSearchPort] over the existing place and POI backends (Section 4.7; P3-U2).
 *
 * The backend policy belongs to the resolvers (`poi_source`, INV-317/322): an explicit source
 * never switches silently, `auto` prefers Google with an OSM fallback, and a missing key comes
 * back as [PortFailure.KEY_MISSING] rather than a silent downgrade. Named places and proximity
 * searches (`area`, `near=HERE|DESTINATION`) run through [PlaceDetailsResolver]. An on-route
 * search for a category ("a pharmacy") runs through [PoiBackendResolver], which ranks corridor
 * candidates by detour; an on-route search for a named place runs through the place resolver
 * anchored on the corridor centre. Both on-route paths rank and filter through [DetourRanker],
 * so only places inside its 4 km detour budget are returned.
 *
 * Records are ordered nearest first, or by detour for route searches, with closed places last;
 * [PlaceSearchRequest.openNow] keeps only places known to be open. [PlaceRecord.distanceKm] is
 * the straight-line distance from the search anchor of the request: the car's live position for
 * `here`, the destination for `destination`, the geocoded `area` point for `area` (a distance
 * inside the area, not from the car) and the car's live position, else the first route anchor,
 * for a route search. [PlaceRecord.travelMin] is added to a single match only when
 * [PlaceTravelTime] returns a measured drive (Routes matrix with a Maps key); without one the
 * field stays null, never an estimate. A single match from `poi_source=brave` (and a Brave ref
 * fallback match in [details]) whose record has no phone but has a provider id is enriched once
 * through [PlaceDetailsResolver.bravePhone] inside [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS];
 * a direct Brave ref read in [details] already returns that place's own record and is never
 * enriched again. Lists and on-route POI corridor searches are never enriched. Every search
 * runs inside [AssistantBudgets.TOOL_TIMEOUT_MS]: context resolution (the area geocode, or a
 * route's text destination and stops — the latter bounded by [ROUTE_ANCHOR_BUDGET_MS]) and the
 * backend lookup share [SEARCH_BUDGET_MS] (the lookup gets what the resolution left,
 * [MIN_FETCH_BUDGET_MS] at least), with [TRAVEL_ENRICHMENT_TIMEOUT_MS] reserved after them for
 * the single-match travel estimate; the Brave phone enrichment gets what is left of the window
 * after that reservation and [BUDGET_MARGIN_MS], never more than
 * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS].
 *
 * A stored route whose text destination or stop has no coordinates yet is re-anchored through
 * [GeocodeChain] (Places text search, then the Android Geocoder), never the city-level weather
 * geocoder that only serves `area`. A route-relative request fails with [PortFailure.NO_ROUTE]
 * only when neither the route store nor the navdata hub (a route the driver started in a
 * navigation app) reports a route; when a route exists but no corridor can be built (an
 * unresolvable stop, or a single anchor with no live fix), the search falls back to the
 * destination or to the car without detour ranking, and [PortFailure.NO_LOCATION] when neither
 * point is known.
 *
 * [PlaceSearchOutcome.Matches.totalFound] is the match count before [PlaceSearchRequest.limit]
 * capped the list; the place and POI backends cap their own answer at five names, so the count
 * stays inside that backend window.
 *
 * [details] prefers the direct Brave ref read: a request whose `providerId` is a real `brave:`
 * id asks [PlaceDetailsResolver.braveRefDetails] for the full details first, inside the
 * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] window, and returns that record with the Brave
 * source without a search; when it returns nothing or its budget runs out (or the id is a
 * synthetic or empty `brave:` ref) the detail falls back to asking the place resolver for the
 * earlier match by name and address. That lookup is anchored at the request's own coordinates
 * when it carries them (where the match was found), else at the car's live position, and the
 * result must be the `providerId` match or the only same-named result; an ambiguous answer is
 * [PortFailure.NOT_FOUND] rather than a guess. Any `brave:` ref's fallback lookup is bounded
 * by what is left of the detail window instead of [SEARCH_BUDGET_MS], so the direct attempt
 * and the fallback share that one window and an ineligible synthetic or empty `brave:` id
 * keeps the whole remaining search budget; other refs keep [SEARCH_BUDGET_MS]. Travel
 * enrichment is skipped because the tools bound the call to
 * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS]; a fallback Brave match lacking a phone is
 * enriched inside what is left of that window. Outcomes carry typed values only; the optional
 * `hours` text is the provider's own "today" string.
 */
@Singleton
@Suppress("LongParameterList") // the place leaves, travel, POI corridor and the route context each do one job
class PlaceSearchService @Inject constructor(
    private val resolver: PlaceDetailsResolver,
    private val travel: PlaceTravelTime,
    private val poiBackend: PoiBackendResolver,
    private val location: CurrentLocationSource,
    private val navigation: NavigationStateStore,
    private val geocoder: WeatherClient,
    private val geocodeChain: GeocodeChain,
    private val settings: AssistantSettings,
) : PlaceSearchPort {

    /** Test seam: wall clock for the hub route read and the route-search timing. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Test seam: minute of the day used to derive open status and closing/opening times. */
    internal var nowMinutes: () -> Int = {
        val calendar = Calendar.getInstance()
        calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }

    /** Test seam: monotonic clock (milliseconds) used to derive the backend lookup window. */
    internal var monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }

    override suspend fun search(request: PlaceSearchRequest): PlaceSearchOutcome =
        withTimeoutOrNull(AssistantBudgets.TOOL_TIMEOUT_MS) { searchWithinBudget(request) }
            ?: PlaceSearchOutcome.Failure(PortFailure.TIMEOUT)

    override suspend fun details(request: PlaceDetailsRequest): PlaceDetailsOutcome =
        withTimeoutOrNull(AssistantBudgets.TOOL_TIMEOUT_MS) { detailsWithinBudget(request) }
            ?: PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT)

    private suspend fun searchWithinBudget(request: PlaceSearchRequest): PlaceSearchOutcome {
        val startedMs = monotonicMs()
        val language = settings.voiceLanguage()
        val area = request.area?.trim().takeUnless { it.isNullOrEmpty() }
        val context = when (val resolved = resolveContext(area, request.near, language)) {
            is ContextOutcome.Rejected -> return PlaceSearchOutcome.Failure(resolved.reason)
            is ContextOutcome.Ready -> resolved.context
        }
        val limit = request.limit.coerceIn(0, MAX_MATCHES)
        val lookupBudget = backendBudgetMs(monotonicMs() - startedMs)
        val fetched = withTimeoutOrNull(lookupBudget) { fetch(request.query, context, language) }
            ?: return PlaceSearchOutcome.Failure(PortFailure.TIMEOUT)
        return when (fetched) {
            is Fetched.Failure -> {
                Log.w(TAG, "place search failed: ${fetched.reason.name}")
                PlaceSearchOutcome.Failure(fetched.reason)
            }
            is Fetched.Places -> finish(fetched, request.openNow, context, limit, startedMs)
        }
    }

    /**
     * Backend lookup window left from [SEARCH_BUDGET_MS] after [elapsedMs] of context
     * resolution, never below [MIN_FETCH_BUDGET_MS]. Context resolution and the lookup share
     * [SEARCH_BUDGET_MS], so [TRAVEL_ENRICHMENT_TIMEOUT_MS] still fits inside
     * [AssistantBudgets.TOOL_TIMEOUT_MS] after a slow anchor phase.
     */
    private fun backendBudgetMs(elapsedMs: Long): Long =
        (SEARCH_BUDGET_MS - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(MIN_FETCH_BUDGET_MS)

    /**
     * Resolves where the search is anchored. [area] wins over [near]; `here` needs a live fix,
     * a route-relative request needs a route from the assistant-tracked store or the navdata hub
     * (`no_route` when neither reports one). A missing origin is logged with the gate that refused
     * the fix.
     */
    private suspend fun resolveContext(
        area: String?,
        near: PlaceNear,
        language: VoiceLanguage,
    ): ContextOutcome {
        val origin = location.current()
        if (origin == null) Log.i(TAG, "search origin missing: ${describeFixGate()}")
        return when {
            area != null -> {
                val point = geocodeArea(geocoder, area, language)
                val anchor = point.getOrNull() ?: return ContextOutcome.Rejected(point.geocodeFailure())
                ContextOutcome.Ready(SearchContext(anchor, anchor, routeAnchors = null, origin = origin))
            }
            near == PlaceNear.ROUTE -> routeContext(origin)
            near == PlaceNear.DESTINATION -> destinationContext(origin)
            else -> {
                val here = origin ?: return ContextOutcome.Rejected(PortFailure.NO_LOCATION)
                ContextOutcome.Ready(SearchContext(here, here, routeAnchors = null, origin = origin))
            }
        }
    }

    /**
     * Context of an on-route search: the corridor chain when the route can be anchored, else the
     * destination or car fallback. Only a missing route is `no_route`: one in neither the route
     * store nor the navdata hub. A hub-only route with a destination in its route facts is
     * geocoded like a stored one; without one the search runs near the car with
     * [HUB_DESTINATION_UNKNOWN_HINT]. The route is geocoded once within [ROUTE_ANCHOR_BUDGET_MS],
     * and the resolved destination anchor is reused for the fallback.
     */
    private suspend fun routeContext(origin: RouteAnchor?): ContextOutcome {
        val route = when (val found = navigation.searchRoute(nowMs())) {
            SearchRoute.None -> {
                Log.i(TAG, "route search rejected: no stored route and no route from the navdata hub")
                return ContextOutcome.Rejected(PortFailure.NO_ROUTE)
            }
            SearchRoute.HubDestinationUnknown -> return hubDestinationUnknownContext(origin)
            is SearchRoute.Known -> found.route
        }
        val anchors = routeAnchorsWithinBudget(route, origin)
        val chain = anchors?.chain
        val bounds = chain?.let(CorridorBounds::of)
        if (chain != null && bounds != null) {
            val center = RouteAnchor(bounds.centerLat(), bounds.centerLon())
            val reference = origin ?: chain.first()
            return ContextOutcome.Ready(SearchContext(center, reference, routeAnchors = chain, origin = origin))
        }
        if (anchors == null) {
            Log.i(TAG, "route search: route anchor resolution timed out, falling back to destination or car")
        } else {
            Log.i(TAG, "route search: route stored but no corridor, falling back to destination or car")
        }
        val destination = anchors?.destination
        val hint = if (destination != null) ROUTE_FALLBACK_DESTINATION_HINT else ROUTE_FALLBACK_CAR_HINT
        return destinationOrCarContext(destination, origin, hint)
    }

    /** Context of a near-destination search; only a missing route is `no_route`. */
    private suspend fun destinationContext(origin: RouteAnchor?): ContextOutcome {
        val route = when (val found = navigation.searchRoute(nowMs())) {
            SearchRoute.None -> {
                Log.i(TAG, "destination search rejected: no stored route and no route from the navdata hub")
                return ContextOutcome.Rejected(PortFailure.NO_ROUTE)
            }
            SearchRoute.HubDestinationUnknown -> return hubDestinationUnknownContext(origin)
            is SearchRoute.Known -> found.route
        }
        val destination = withTimeoutOrNull(ROUTE_ANCHOR_BUDGET_MS) {
            routeDestinationAnchor(route, geocodeChain::anchor)
        }
        if (destination != null) return destinationOrCarContext(destination, origin, hint = null)
        Log.i(TAG, "destination search: destination point unknown, falling back to the car")
        return destinationOrCarContext(destination = null, origin = origin, hint = DESTINATION_FALLBACK_CAR_HINT)
    }

    /** Context for a route only the hub reports, whose destination is not visible: the car, with [HUB_DESTINATION_UNKNOWN_HINT]. */
    private fun hubDestinationUnknownContext(origin: RouteAnchor?): ContextOutcome {
        Log.i(TAG, "route search: navigation active but destination not visible, searching near the car")
        return destinationOrCarContext(destination = null, origin = origin, hint = HUB_DESTINATION_UNKNOWN_HINT)
    }

    private suspend fun routeAnchorsWithinBudget(
        route: NavigationStateStore.Route,
        origin: RouteAnchor?,
    ): RouteAnchors? = withTimeoutOrNull(ROUTE_ANCHOR_BUDGET_MS) {
        resolveRouteAnchors(route, origin, geocodeChain::anchor)
    }

    /**
     * Anchor for a request whose route point is unavailable: the resolved [destination] when
     * known, else the car. `NO_LOCATION` when neither is known; the route is stored, so this is
     * never `no_route`. [hint] tells the model where the results actually are, or is null when
     * the destination resolved directly.
     */
    private fun destinationOrCarContext(destination: RouteAnchor?, origin: RouteAnchor?, hint: String?): ContextOutcome {
        val anchor = destination ?: origin ?: return ContextOutcome.Rejected(PortFailure.NO_LOCATION)
        return ContextOutcome.Ready(SearchContext(anchor, anchor, routeAnchors = null, origin = origin, hint = hint))
    }

    private sealed interface ContextOutcome {
        data class Ready(val context: SearchContext) : ContextOutcome

        data class Rejected(val reason: PortFailure) : ContextOutcome
    }

    /**
     * Anchors of one search: [anchor] biases the backend lookup, [reference] measures the
     * straight-line distance on the record, [routeAnchors] is the chain that turns a route
     * search into detour ranking (null outside a route search) and [origin] is the car's live
     * position when known (the start of the travel-time enrichment). For an `area` search
     * [anchor] and [reference] are both the geocoded area point, so the distance is measured
     * inside the area rather than from the car. [hint] is model-facing guidance carried in the
     * outcome when the search fell back to another anchor (null when the request was honored as
     * asked).
     */
    private data class SearchContext(
        val anchor: RouteAnchor,
        val reference: RouteAnchor,
        val routeAnchors: List<RouteAnchor>?,
        val origin: RouteAnchor?,
        val hint: String? = null,
    )

    private suspend fun fetch(query: String, context: SearchContext, language: VoiceLanguage): Fetched {
        val anchors = context.routeAnchors
        val kind = anchors?.let { poiKindOf(query) }
        return if (anchors != null && kind != null) {
            fetchOnRoute(kind, anchors, context, language)
        } else {
            fetchPlaces(query, context, language)
        }
    }

    private suspend fun fetchOnRoute(
        kind: PoiKind,
        anchors: List<RouteAnchor>,
        context: SearchContext,
        language: VoiceLanguage,
    ): Fetched {
        // The backend window is the tool's maximum (five), so `totalFound` counts the matches
        // before this service's own limit cap.
        val request = PoiSearchRequest(kind, anchors, PoiSearchRequest.DEFAULT_MAX_DETOUR_METERS, MAX_MATCHES)
        return when (val result = poiBackend.search(request, language.code)) {
            is PoiSearchResult.Found -> Fetched.Places(
                records = result.ranked.map { ranked -> ranked.toPlaceRecord(context.reference) },
                backend = result.source ?: if (result.basis == DetourBasis.TRAFFIC_AWARE) {
                    PoiBackendResolver.SOURCE_GOOGLE
                } else {
                    PoiBackendResolver.SOURCE_OSM
                },
                corridor = true,
            )
            PoiSearchResult.NoCandidates, PoiSearchResult.Unreachable ->
                Fetched.Places(emptyList(), configuredBackendLabel(), corridor = true)
            // The corridor was built before this call, so a missing one here is a backend failure,
            // not "no route" (that status is reserved for a missing stored route).
            PoiSearchResult.NoRoute -> Fetched.Failure(PortFailure.FAILED)
            is PoiSearchResult.Failed -> Fetched.Failure(poiFailure(result.reason))
        }
    }

    private suspend fun fetchPlaces(query: String, context: SearchContext, language: VoiceLanguage): Fetched {
        // `area` is geocoded into the anchor; no separate city filter is passed so a street or
        // district name never narrows the OSM addr:city match to nothing.
        val result = resolver.lookup(query = query, city = null, location = context.anchor, language = language.code)
        return when (result) {
            is PlaceLookupResult.Failed -> Fetched.Failure(placeFailure(result.status))
            is PlaceLookupResult.Found -> Fetched.Places(
                records = recordsOf(result.places, context),
                backend = result.source,
            )
        }
    }

    /** Maps the resolver's matches; a route search keeps only what [DetourRanker] ranks inside its budget. */
    private fun recordsOf(places: List<PlaceDetails>, context: SearchContext): List<PlaceRecord> {
        val anchors = context.routeAnchors
            ?: return places.map { place -> place.toPlaceRecord(context.reference, detourMin = null) }
        val indexed = places.withIndex().associate { (index, place) -> index.toString() to place }
        val points = places.mapIndexed { index, place ->
            DetourPoint(id = index.toString(), name = place.name, lat = place.lat, lon = place.lon)
        }
        return rankByDetour(anchors, points, NAMED_PLACE_KIND).mapNotNull { ranked ->
            val place = indexed[ranked.id] ?: return@mapNotNull null
            place.toPlaceRecord(context.reference, detourMinutes(seconds = null, meters = ranked.detourMeters))
        }
    }

    private sealed interface Fetched {
        /**
         * [corridor] is true for the on-route POI corridor search, whose single match is never
         * phone-enriched.
         */
        data class Places(
            val records: List<PlaceRecord>,
            val backend: String,
            val corridor: Boolean = false,
        ) : Fetched

        data class Failure(val reason: PortFailure) : Fetched
    }

    /**
     * Applies `open_now`, orders, caps at [limit] and enriches a single match with travel time
     * and, for a Brave match outside the corridor search, a missing business phone.
     */
    private suspend fun finish(
        fetched: Fetched.Places,
        openNow: Boolean,
        context: SearchContext,
        limit: Int,
        startedMs: Long,
    ): PlaceSearchOutcome {
        val matching = if (openNow) fetched.records.filter { it.openNow == true } else fetched.records
        val ordered = if (context.routeAnchors != null) {
            matching.sortedWith(ROUTE_ORDER)
        } else {
            matching.sortedWith(DISTANCE_ORDER)
        }
        val capped = ordered.take(limit)
        val places = if (capped.size == 1) {
            listOf(enrichSingle(capped.single(), context, fetched.backend, fetched.corridor, startedMs))
        } else {
            capped
        }
        val withPhone = places.count { it.phone != null }
        Log.i(
            TAG,
            "place search backend=${fetched.backend} matches=${places.size} total=${ordered.size} " +
                "with_phone=$withPhone/${places.size}",
        )
        return PlaceSearchOutcome.Matches(
            places = places,
            totalFound = ordered.size,
            backend = fetched.backend,
            hint = context.hint?.takeIf { places.isNotEmpty() },
        )
    }

    /**
     * Enriches the single match of a search: the Brave phone first (only outside the corridor
     * search), then the travel estimate on that record.
     */
    private suspend fun enrichSingle(
        record: PlaceRecord,
        context: SearchContext,
        backend: String,
        corridor: Boolean,
        startedMs: Long,
    ): PlaceRecord {
        val withPhone = if (corridor) record else enrichPhone(record, backend, searchPhoneBudgetMs(startedMs))
        return enrichTravel(withPhone, context)
    }

    /**
     * Fills a missing business phone from Brave's Local POIs endpoint: one request inside
     * [budgetMs]. Only a Brave record with a provider id and no phone reaches the request; a
     * failure, timeout or undialable answer returns [record] unchanged instead of failing.
     */
    private suspend fun enrichPhone(record: PlaceRecord, backend: String, budgetMs: Long): PlaceRecord {
        if (backend != PoiBackendResolver.SOURCE_BRAVE) return record
        if (record.phone != null) return record
        val providerId = record.providerId?.takeIf { it.isNotBlank() } ?: return record
        if (budgetMs <= 0L) return record
        val phone = withTimeoutOrNull(budgetMs) { resolver.bravePhone(providerId) } ?: return record
        return dialablePhone(phone)?.let { record.copy(phone = it) } ?: record
    }

    /**
     * Budget for the single-match Brave phone enrichment at [startedMs]: the
     * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] detail budget, shrunk by what the search
     * already spent and never eating the [TRAVEL_ENRICHMENT_TIMEOUT_MS] reserved for the travel
     * estimate or [BUDGET_MARGIN_MS], so the whole search stays strictly inside
     * [AssistantBudgets.TOOL_TIMEOUT_MS] even when both enrichments run to their budgets.
     */
    private fun searchPhoneBudgetMs(startedMs: Long): Long {
        val elapsed = (monotonicMs() - startedMs).coerceAtLeast(0L)
        val reserved = TRAVEL_ENRICHMENT_TIMEOUT_MS + BUDGET_MARGIN_MS
        val remaining = AssistantBudgets.TOOL_TIMEOUT_MS - elapsed - reserved
        return minOf(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS, remaining)
    }

    /**
     * Budget left inside the [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] detail window after
     * the work at [startedMs] spent part of it, minus [BUDGET_MARGIN_MS] for the timer started
     * before [startedMs] was sampled; 0 or less when the window is used. Bounds the direct Brave
     * ref details read and the Brave phone enrichment; a Brave ref's fallback lookup instead
     * gets the whole remaining window through [detailWindowBudgetMs].
     */
    private fun detailPhoneBudgetMs(startedMs: Long): Long {
        val elapsed = (monotonicMs() - startedMs).coerceAtLeast(0L)
        return AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS - elapsed - BUDGET_MARGIN_MS
    }

    /**
     * Time left in the [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] detail window after the
     * work at [startedMs], without the [BUDGET_MARGIN_MS] reserve: bounds the fallback lookup
     * of a `brave:` ref (including a synthetic or empty id that never reached the direct read),
     * so it keeps the search budget the quick direct rejection did not use, while the callers'
     * outer detail timeout remains the backstop. 0 or less once the window is spent.
     */
    private fun detailWindowBudgetMs(startedMs: Long): Long {
        val elapsed = (monotonicMs() - startedMs).coerceAtLeast(0L)
        return AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS - elapsed
    }

    /**
     * Adds the measured driving time to a single match from the car's live position. A timeout or
     * an estimate without a duration leaves [PlaceRecord.travelMin] null so the answer keeps the
     * place instead of failing or inventing a time.
     */
    private suspend fun enrichTravel(record: PlaceRecord, context: SearchContext): PlaceRecord {
        val origin = context.origin ?: return record
        val lat = record.lat ?: return record
        val lon = record.lon ?: return record
        val mapsKey = settings.googleMapsApiKey()
        val estimate = withTimeoutOrNull(TRAVEL_ENRICHMENT_TIMEOUT_MS) {
            travel.estimate(origin, RouteAnchor(lat, lon), mapsKey)
        } ?: return record
        val seconds = estimate.seconds ?: return record
        return record.copy(travelMin = travelMinutes(seconds))
    }

    /**
     * Detail of one earlier match. A real `brave:` ref first reads its full details directly by
     * id inside the remaining detail window, returning that record without a name search; when
     * the direct read gives nothing or times out (or a synthetic or empty `brave:` id skips the
     * direct read), the request falls back to the name and address lookup. Any `brave:` ref's
     * fallback lookup is bounded by what is left of the detail window ([detailWindowBudgetMs],
     * never the larger [SEARCH_BUDGET_MS]) rather than the phone-enrichment margin, so an
     * ineligible ref does not lose search budget to a direct read it never made; if the
     * fallback returns a phoneless Brave match, its phone enrichment may retry the same id once
     * inside what is left of the window minus [BUDGET_MARGIN_MS]. Other refs keep
     * [SEARCH_BUDGET_MS].
     */
    private suspend fun detailsWithinBudget(request: PlaceDetailsRequest): PlaceDetailsOutcome {
        val startedMs = monotonicMs()
        val language = settings.voiceLanguage()
        val origin = location.current()
        val isBraveRef = request.providerId.trim().startsWith(BRAVE_REF_PREFIX)
        if (braveRefIdOf(request.providerId) != null) {
            val direct = withTimeoutOrNull(detailPhoneBudgetMs(startedMs)) {
                resolver.braveRefDetails(request.providerId)
            }
            if (direct != null) {
                return PlaceDetailsOutcome.Found(
                    direct.toPlaceRecord(origin, detourMin = null),
                    PoiBackendResolver.SOURCE_BRAVE,
                )
            }
        }
        val query = listOfNotNull(
            request.name.trim().takeIf { it.isNotEmpty() },
            request.address?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(", ")
        if (query.isEmpty()) return PlaceDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        val lookupAnchor = requestAnchor(request) ?: origin
        val lookupBudget = if (isBraveRef) detailWindowBudgetMs(startedMs) else SEARCH_BUDGET_MS
        val result = withTimeoutOrNull(lookupBudget) {
            resolver.lookup(query = query, city = null, location = lookupAnchor, language = language.code)
        } ?: return PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT)
        return when (result) {
            is PlaceLookupResult.Failed -> PlaceDetailsOutcome.Failure(placeFailure(result.status))
            is PlaceLookupResult.Found -> foundDetails(result, request, origin, startedMs)
        }
    }

    /**
     * Anchors a detail lookup at the earlier match's own coordinates when the request carries
     * them: the original search may have been anchored on an `area`, a route or the
     * destination, so the live fix can sit hundreds of kilometres away from the place.
     */
    private fun requestAnchor(request: PlaceDetailsRequest): RouteAnchor? {
        val lat = request.lat?.takeIf { it.isFinite() && it in -90.0..90.0 } ?: return null
        val lon = request.lon?.takeIf { it.isFinite() && it in -180.0..180.0 } ?: return null
        return RouteAnchor(lat, lon)
    }

    /**
     * The detail of one earlier match: the `providerId` result when the backend still returns
     * it, else the only same-named result. Several same-named results are ambiguous and fail
     * instead of handing back another branch's phone or hours. A Brave match lacking a phone is
     * enriched by its id within what is left of the detail-upgrade budget at [startedMs].
     */
    private suspend fun foundDetails(
        found: PlaceLookupResult.Found,
        request: PlaceDetailsRequest,
        origin: RouteAnchor?,
        startedMs: Long,
    ): PlaceDetailsOutcome {
        val match = found.places.firstOrNull { it.id == request.providerId }
            ?: found.places.filter { it.name.trim().equals(request.name.trim(), ignoreCase = true) }.singleOrNull()
            ?: return PlaceDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        val record = match.toPlaceRecord(origin, detourMin = null)
        val enriched = enrichPhone(record, found.source, detailPhoneBudgetMs(startedMs))
        return PlaceDetailsOutcome.Found(enriched, found.source)
    }

    private fun PlaceDetails.toPlaceRecord(reference: RouteAnchor?, detourMin: Int?): PlaceRecord {
        val hours = hoursToday?.trim()?.takeIf { it.isNotEmpty() }
        val state = PlaceOpeningHours.read(hours, nowMinutes())
        return PlaceRecord(
            providerId = id.trim().takeIf { it.isNotEmpty() },
            name = name,
            address = address?.trim()?.takeIf { it.isNotEmpty() },
            lat = lat,
            lon = lon,
            phone = dialablePhone(phone),
            hours = hours,
            openNow = state.openNow,
            closesAt = state.closesAt,
            opensAt = state.opensAt,
            distanceKm = distanceKm(reference, lat, lon),
            detourMin = detourMin,
        )
    }

    private fun RankedPoi.toPlaceRecord(reference: RouteAnchor): PlaceRecord {
        val hours = candidate.openingHours?.trim()?.takeIf { it.isNotEmpty() }
        val state = PlaceOpeningHours.read(hours, nowMinutes())
        return PlaceRecord(
            providerId = candidate.id.takeIf { it.isNotBlank() },
            name = candidate.name,
            address = candidate.address?.trim()?.takeIf { it.isNotEmpty() },
            lat = candidate.lat,
            lon = candidate.lon,
            phone = dialablePhone(candidate.phone),
            hours = hours,
            openNow = state.openNow,
            closesAt = state.closesAt,
            opensAt = state.opensAt,
            distanceKm = distanceKm(reference, candidate.lat, candidate.lon),
            detourMin = detourMinutes(detourSeconds, detourMeters),
        )
    }

    private fun distanceKm(reference: RouteAnchor?, lat: Double, lon: Double): Double? {
        if (reference == null) return null
        val meters = PlaceGeometry.distanceMeters(reference.lat, reference.lon, lat, lon)
        return round1(meters / METERS_PER_KM)
    }

    /**
     * A backend phone kept as the trimmed raw display text only when [dialString] can dial it,
     * or null otherwise, so a place card shows a Call button only for an actually dialable number.
     */
    private fun dialablePhone(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.takeIf { dialString(it) != null }
    }

    /** Map: the resolver's stable status tags to the port's typed failures. */
    private fun placeFailure(status: String): PortFailure = when (status) {
        STATUS_KEY_MISSING -> PortFailure.KEY_MISSING
        STATUS_NO_FIX -> PortFailure.NO_LOCATION
        STATUS_TIMEOUT -> PortFailure.TIMEOUT
        else -> PortFailure.FAILED
    }

    /**
     * Maps a [PoiSearchResult.Failed] reason, which carries the resolver's English message: a
     * missing key and the Routes verification timeout are the two failures the tools report
     * separately, everything else is a generic failure.
     */
    private fun poiFailure(reason: String): PortFailure = when {
        reason.contains("key required", ignoreCase = true) -> PortFailure.KEY_MISSING
        reason.contains("did not answer in time", ignoreCase = true) -> PortFailure.TIMEOUT
        else -> PortFailure.FAILED
    }

    /**
     * Provider label for an on-route answer with no matches: the POI resolver does not name the
     * source that found nothing, so the configured source is reported. Under `auto` with a Maps
     * key this names `google` even when the OSM fallback was the one that came back empty; the
     * tool turns an empty answer into `not_found`, so that label never reaches the model.
     */
    private suspend fun configuredBackendLabel(): String = when (settings.poiSource()) {
        PoiBackendResolver.SOURCE_OSM -> PoiBackendResolver.SOURCE_OSM
        PoiBackendResolver.SOURCE_GOOGLE -> PoiBackendResolver.SOURCE_GOOGLE
        PoiBackendResolver.SOURCE_BRAVE, PoiBackendResolver.SOURCE_BRAVE_ALIAS -> PoiBackendResolver.SOURCE_BRAVE
        else -> if (settings.googleMapsApiKey().isNotBlank()) {
            PoiBackendResolver.SOURCE_GOOGLE
        } else {
            PoiBackendResolver.SOURCE_OSM
        }
    }

    internal companion object {
        const val TAG = "PlaceSearchService"

        /** The tool asks for at most five matches; a larger request is capped here. */
        const val MAX_MATCHES = 5

        /**
         * Context resolution plus the backend lookup, measured from the start of the search:
         * the lookup gets what the resolution left (at least [MIN_FETCH_BUDGET_MS]), so
         * resolution + lookup + [TRAVEL_ENRICHMENT_TIMEOUT_MS] stays inside the 10 s tool
         * timeout (8 + 1.5 = 9.5 s). The remaining 0.5 s is [BUDGET_MARGIN_MS]: it keeps a
         * Brave phone enrichment (see [searchPhoneBudgetMs]) and the timer and dispatch skew of
         * the outer timeout from ever reaching the 10 s deadline.
         */
        const val SEARCH_BUDGET_MS = 8_000L

        /**
         * Slack reserved against the [AssistantBudgets.TOOL_TIMEOUT_MS] and
         * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] outer timeouts: they start before the
         * search or detail lookup samples its own monotonic start, so an inner budget computed
         * from that later sample must leave room for the skew and for the remaining enrichment.
         */
        const val BUDGET_MARGIN_MS = 500L

        /** Smallest backend lookup window granted after context resolution used nearly all of [SEARCH_BUDGET_MS]. */
        const val MIN_FETCH_BUDGET_MS = 1_000L

        /** Budget for the single-match travel-time lookup; on expiry the field is simply omitted. */
        const val TRAVEL_ENRICHMENT_TIMEOUT_MS = 1_500L

        /** Stable status tags of [PlaceLookupResult.Failed]. */
        const val STATUS_KEY_MISSING = "key_missing"
        const val STATUS_NO_FIX = "no_fix"
        const val STATUS_TIMEOUT = "timeout"

        /** Provider id prefix of a Brave ref, the only refs eligible for a direct details read. */
        const val BRAVE_REF_PREFIX = "brave:"

        /** Nearest first, closed places last; unknown distances keep backend order at the end. */
        val DISTANCE_ORDER: Comparator<PlaceRecord> =
            compareBy<PlaceRecord> { it.openNow == false }.thenBy { it.distanceKm ?: Double.MAX_VALUE }

        /** Detour first, closed places last; unknown detours keep their distance order at the end. */
        val ROUTE_ORDER: Comparator<PlaceRecord> = compareBy<PlaceRecord> { it.openNow == false }
            .thenBy { it.detourMin ?: Int.MAX_VALUE }
            .thenBy { it.distanceKm ?: Double.MAX_VALUE }

        /** Outcome hint for an on-route search with no corridor that fell back to the destination. */
        const val ROUTE_FALLBACK_DESTINATION_HINT =
            "No route corridor was available, so these results are near the destination, not along " +
                "the route. Say where they are; offer to search near the car or in an area."

        /** Outcome hint for an on-route search with no corridor that fell back to the car. */
        const val ROUTE_FALLBACK_CAR_HINT =
            "No route corridor was available, so these results are near the car, not along the " +
                "route. Say where they are; offer to search near the destination or in an area."

        /** Outcome hint for a near-destination search whose destination point is unknown. */
        const val DESTINATION_FALLBACK_CAR_HINT =
            "The destination point is unknown, so these results are near the car, not near the " +
                "destination. Say where they are; offer to search in an area."
    }
}

/**
 * Open status of a place derived from a backend's "today" opening-hours text.
 *
 * The inputs are the shapes the backends produce: the place resolver's `HH:MM–HH:MM, ...` ranges
 * and its always-open / closed tokens ([OpeningHoursParser]), plus the plain English "24/7",
 * "24 hours" and "closed" spellings. Anything else stays unknown (`null`), never a guess.
 * [read] also reports the closing time while open and the next opening time while closed, both
 * as `HH:MM`.
 */
internal object PlaceOpeningHours {

    /** Open state at one minute of the day; unknown values stay null. */
    data class State(val openNow: Boolean?, val closesAt: String?, val opensAt: String?)

    /**
     * The parser's always-open and closed tokens, read at runtime so this file carries no
     * localized literal (AV-11). `Mo off` yields the closed token on every weekday because a
     * schedule without ranges is closed for today.
     */
    private val alwaysToken: String = OpeningHoursParser.today(ALWAYS_RULE).orEmpty()
    private val closedToken: String = OpeningHoursParser.today(CLOSED_RULE).orEmpty()

    /** Reads [hours] (a "today" hours text) at [nowMinutes] (minutes since midnight). */
    fun read(hours: String?, nowMinutes: Int): State {
        val parts = hours?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (parts.isEmpty()) return UNKNOWN
        val kinds = parts.map { kindOf(it) }
        if (kinds.all { it == Kind.CLOSED }) return State(openNow = false, closesAt = null, opensAt = null)
        if (kinds.any { it == Kind.ALWAYS }) return State(openNow = true, closesAt = null, opensAt = null)
        val ranges = parts.flatMap { rangesOf(it) }
        if (ranges.isEmpty()) return UNKNOWN
        return stateAt(ranges, nowMinutes.coerceIn(0, MINUTES_PER_DAY - 1))
    }

    private enum class Kind { ALWAYS, CLOSED, TIMES }

    private fun kindOf(part: String): Kind {
        val lower = part.lowercase(Locale.ROOT)
        if (alwaysToken.isNotEmpty() && lower.contains(alwaysToken)) return Kind.ALWAYS
        if (closedToken.isNotEmpty() && lower.contains(closedToken)) return Kind.CLOSED
        if (lower == "24/7" || lower.contains("24 hours") || lower.contains("open 24")) return Kind.ALWAYS
        if (lower == "closed") return Kind.CLOSED
        return Kind.TIMES
    }

    private fun rangesOf(part: String): List<Range> {
        val segments = part.lowercase(Locale.ROOT).split(DASH_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size != 2) return emptyList()
        val start = parseTime(segments[0]) ?: return emptyList()
        val end = parseTime(segments[1]) ?: return emptyList()
        // "00:00" as an end time means midnight at the end of the day, not the start of it.
        val finish = if (end == 0) MINUTES_PER_DAY else end
        // A zero-length range ("09:00-09:00") is malformed input: unknown, never open all day.
        if (finish == start) return emptyList()
        return listOf(Range(start, finish))
    }

    private fun stateAt(ranges: List<Range>, minute: Int): State {
        val open = ranges.filter { it.contains(minute) }.maxByOrNull { it.end }
        if (open != null) return State(openNow = true, closesAt = formatMinute(open.end), opensAt = null)
        val next = ranges.filter { it.start > minute }.minByOrNull { it.start }
        return State(openNow = false, closesAt = null, opensAt = next?.let { formatMinute(it.start) })
    }

    private data class Range(val start: Int, val end: Int) {
        fun contains(minute: Int): Boolean =
            if (end <= start) minute >= start || minute < end else minute >= start && minute < end
    }

    private fun parseTime(raw: String): Int? {
        val match = TIME_TOKEN.matchEntire(raw.trim().replace(".", "")) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minutesPart = match.groupValues[2]
        val minute = minutesPart.ifEmpty { "0" }.toIntOrNull() ?: return null
        val meridiem = match.groupValues[3]
        if (meridiem.isEmpty()) {
            // A bare hour ("9") is ambiguous between clocks; a 24-hour time needs HH:MM.
            if (minutesPart.isEmpty() || hour !in 0..24 || minute !in 0..59) return null
            if (hour == 24 && minute != 0) return null
            return hour * MINUTES_PER_HOUR + minute
        }
        if (hour !in 1..12 || minute !in 0..59) return null
        val hour24 = hour % 12 + if (meridiem == "pm") 12 else 0
        return hour24 * MINUTES_PER_HOUR + minute
    }

    private fun formatMinute(minutes: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", minutes / MINUTES_PER_HOUR, minutes % MINUTES_PER_HOUR)

    private const val ALWAYS_RULE = "24/7"
    private const val CLOSED_RULE = "Mo off"
    private const val MINUTES_PER_HOUR = 60
    private const val MINUTES_PER_DAY = 24 * MINUTES_PER_HOUR
    private val UNKNOWN = State(openNow = null, closesAt = null, opensAt = null)
    private val TIME_TOKEN = Regex("""^(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""")

    /** En dash (U+2013), em dash (U+2014), minus (U+2212) and the ASCII hyphen. */
    private val DASH_SPLIT = Regex("[\u2013\u2014\u2212-]")
}

/** Nominal road speed for turning a geometric detour estimate into minutes (50 km/h). */
internal const val DETOUR_ESTIMATE_METERS_PER_MINUTE = 833.0

private const val METERS_PER_KM = 1_000.0
private const val SECONDS_PER_MINUTE = 60

/**
 * The assistant-tracked route; null when there is none. No age cut: the route end watcher owns the
 * four-hour ceiling and keeps a moving car's route, so a search must not drop it earlier.
 */
internal fun NavigationStateStore.activeRoute(): NavigationStateStore.Route? = current()

/** Provider id of the synthetic route built from a route only the navdata hub reports. */
private const val HUB_ROUTE_PROVIDER_ID = "navdata"

/**
 * The route a route-relative search runs against: the assistant-tracked one, else a route the
 * driver started in a navigation app that only the navdata hub reports (the route status and
 * the `<context route>` read the same hub).
 */
internal sealed interface SearchRoute {
    /** A route with a destination text to anchor on. */
    data class Known(val route: NavigationStateStore.Route) : SearchRoute

    /** The hub reports a route but names no destination, so only the car can anchor a search. */
    data object HubDestinationUnknown : SearchRoute

    /** Neither the route store nor the hub reports a route. */
    data object None : SearchRoute
}

/**
 * Resolves the [SearchRoute] at [nowMs]. A hub-only route that carries a destination in its
 * route facts becomes a [SearchRoute.Known] route without stops, so it takes the same geocode and
 * corridor path as a stored route.
 */
internal fun NavigationStateStore.searchRoute(nowMs: Long): SearchRoute {
    activeRoute()?.let { return SearchRoute.Known(it) }
    val reported = NavGuidanceHub.reportedRoute(nowMs) ?: return SearchRoute.None
    val destination = reported.facts.destination.trim()
    if (destination.isEmpty()) return SearchRoute.HubDestinationUnknown
    val route = NavigationStateStore.Route(
        providerId = HUB_ROUTE_PROVIDER_ID,
        destination = destination,
        waypoints = emptyList(),
        startedAtMs = nowMs,
    )
    return SearchRoute.Known(route)
}

/**
 * Model-facing hint for a route-relative search while the hub reports a route without a
 * destination: the results are around the car.
 */
internal const val HUB_DESTINATION_UNKNOWN_HINT =
    "Navigation is active but its destination is not visible, so these results are near the car, " +
        "not along the route. Say where they are; ask where the driver is heading to search along the route."

/**
 * Destination point of [route]: its stored coordinates when known (committed from `navigate`'s
 * resolution or parsed by the provider), a `lat,lon` destination query next, else the
 * [GeocodeChain]-backed [geocode] of [NavigationStateStore.Route.destinationQuery] (the routing
 * query, not the display label); null when the destination cannot be resolved.
 */
internal suspend fun routeDestinationAnchor(
    route: NavigationStateStore.Route,
    geocode: suspend (String) -> RouteAnchor?,
): RouteAnchor? {
    val lat = route.destinationLat?.takeIf { it.isFinite() }
    val lon = route.destinationLon?.takeIf { it.isFinite() }
    if (lat != null && lon != null) return RouteAnchor(lat, lon)
    val parsed = parseRouteCoordinates(route.destinationQuery)
    if (parsed != null) return RouteAnchor(parsed.first, parsed.second)
    return geocode(route.destinationQuery)
}

/**
 * Resolved points of [route] for a route-relative search: [destination] and, when the car
 * position and every stop resolve, [chain] in travel order (the live origin when known, every
 * waypoint, the destination). [chain] is null when a waypoint or the destination cannot be
 * resolved, because a partial chain would rank places against a route the driver is not driving
 * (INV-309/310); [destination] still carries the resolved destination point for the fallback.
 */
internal data class RouteAnchors(
    val destination: RouteAnchor?,
    val chain: List<RouteAnchor>?,
)

/**
 * Resolves [route]'s destination and stop chain, geocoding the destination at most once so a
 * fallback search reuses [RouteAnchors.destination]. A coordinate waypoint (`lat,lon`) is taken
 * as is; any other text is resolved through [geocode].
 */
internal suspend fun resolveRouteAnchors(
    route: NavigationStateStore.Route,
    origin: RouteAnchor?,
    geocode: suspend (String) -> RouteAnchor?,
): RouteAnchors {
    currentCoroutineContext().ensureActive()
    val destination = routeDestinationAnchor(route, geocode)
        ?: return RouteAnchors(destination = null, chain = null)
    val anchors = ArrayList<RouteAnchor>()
    if (origin != null) anchors += origin
    for (waypoint in route.waypoints) {
        currentCoroutineContext().ensureActive()
        anchors += waypointAnchor(waypoint, geocode) ?: return RouteAnchors(destination, chain = null)
    }
    anchors += destination
    return RouteAnchors(destination, anchors)
}

/**
 * Budget for resolving a stored route's destination and stops (geocoding text) in a
 * route-relative search; on expiry the route counts as unanchored and the fallback runs with the
 * car anchor while the backend lookup still gets what is left of the search window (at least
 * 1 s). Anchor resolution + lookup + travel enrichment (3 + 5 + 1.5 = 9.5 s at the limit) stay
 * inside the 10 s tool timeout.
 */
internal const val ROUTE_ANCHOR_BUDGET_MS = 3_000L

/** A waypoint is either `lat,lon` text or an address to geocode; null when neither resolves. */
private suspend fun waypointAnchor(
    waypoint: String,
    geocode: suspend (String) -> RouteAnchor?,
): RouteAnchor? {
    val parsed = parseRouteCoordinates(waypoint)
    if (parsed != null) return RouteAnchor(parsed.first, parsed.second)
    return geocode(waypoint)
}

/** Geocodes an area name to the anchor of a search. */
internal suspend fun geocodeArea(
    geocoder: WeatherClient,
    area: String,
    language: VoiceLanguage,
): Result<RouteAnchor> = geocoder.geocode(area, language).map { RouteAnchor(it.lat, it.lon) }

/** Typed failure for a failed [geocodeArea]: an unknown area name is `not_found`, anything else `failed`. */
internal fun Result<RouteAnchor>.geocodeFailure(): PortFailure =
    if (exceptionOrNull() is WeatherClient.UserError) PortFailure.NOT_FOUND else PortFailure.FAILED

/** One point offered to [rankByDetour]; [id] is the caller's key back to its record. */
internal data class DetourPoint(val id: String, val name: String, val lat: Double, val lon: Double)

/** One detour-ranked point: the caller's [id] with its estimated detour in [detourMeters]. */
internal data class RankedPoint(val id: String, val detourMeters: Int)

/**
 * Ranks [points] by detour along the [anchors] chain through [DetourRanker]: points beyond its
 * [PoiSearchRequest.DEFAULT_MAX_DETOUR_METERS] budget are dropped and the rest come back ordered
 * by detour, then by progress along the route. Empty for fewer than two anchors, where there is
 * no corridor to measure against. [kind] only completes the ranker's request shape; the ranker
 * measures geometry and never reads it.
 */
internal fun rankByDetour(anchors: List<RouteAnchor>, points: List<DetourPoint>, kind: PoiKind): List<RankedPoint> {
    if (anchors.size < 2 || points.isEmpty()) return emptyList()
    val candidates = points.map { point -> PoiCandidate(point.id, point.name, kind, point.lat, point.lon) }
    val request = PoiSearchRequest(kind, anchors, PoiSearchRequest.DEFAULT_MAX_DETOUR_METERS, candidates.size)
    val byId = points.associateBy { it.id }
    return DetourRanker.rank(request, candidates).mapNotNull { ranked ->
        byId[ranked.candidate.id]?.let { point -> RankedPoint(point.id, ranked.detourMeters) }
    }
}

/**
 * [DetourRanker] needs a [PoiKind] for its request shape and never reads it; a named place has
 * no POI category, so this placeholder only satisfies the shape.
 */
private val NAMED_PLACE_KIND: PoiKind = PoiKind.entries.first()

/**
 * Extra driving minutes for a detour: a measured [seconds] duration rounded up, else the
 * geometric [meters] estimate at [DETOUR_ESTIMATE_METERS_PER_MINUTE] rounded up so the estimate
 * is never presented as shorter than it is.
 */
internal fun detourMinutes(seconds: Int?, meters: Int): Int =
    if (seconds != null) {
        ((seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE).coerceAtLeast(0)
    } else {
        ceil(meters / DETOUR_ESTIMATE_METERS_PER_MINUTE).toInt()
    }

/** Whole driving minutes for a measured [seconds] duration, rounded up (a real drive is at least one). */
internal fun travelMinutes(seconds: Int): Int =
    ((seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE).coerceAtLeast(1)

/** Kilometres rounded to one decimal, the precision the model sees. */
internal fun round1(value: Double): Double = round(value * 10.0) / 10.0

/**
 * Category mapping for an on-route POI search: the [PoiKind] names and the English words the
 * model uses for them. Model-facing text is English (AV-11), so the old Russian aliases are
 * deliberately absent.
 */
internal fun poiKindOf(query: String): PoiKind? {
    val value = query.trim().lowercase(Locale.ROOT)
    if (value.isEmpty()) return null
    POI_KIND_ALIASES[value]?.let { return it }
    return PoiKind.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == value }
}

private val POI_KIND_ALIASES: Map<String, PoiKind> = mapOf(
    "gas" to PoiKind.FUEL,
    "petrol" to PoiKind.FUEL,
    "ev" to PoiKind.CHARGING,
    "charger" to PoiKind.CHARGING,
    "charging_station" to PoiKind.CHARGING,
    "charging station" to PoiKind.CHARGING,
    "eat" to PoiKind.FOOD,
    "restaurant" to PoiKind.FOOD,
    "cafe" to PoiKind.COFFEE,
    "park" to PoiKind.PARKING,
    "wc" to PoiKind.TOILET,
    "shop" to PoiKind.SUPERMARKET,
)
