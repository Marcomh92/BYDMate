package com.bydmate.app.agent.poi

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.data.automation.PlaceGeometry
import java.util.Locale
import kotlin.math.ceil

/** A place the driver can be offered on the current route. */
data class PoiCandidate(
    val id: String,
    val name: String,
    val kind: PoiKind,
    val lat: Double,
    val lon: Double,
    val address: String? = null,
    /** Today's opening hours from the provider, or null when the provider gave none. */
    val openingHours: String? = null,
    /** Backend-returned business phone number, trimmed; null when the provider gave none. */
    val phone: String? = null,
)

/**
 * Bounding box of the anchor chain plus a margin: the corridor every provider searches inside.
 *
 * One box around the whole route, not a polygon: none of Overpass, Places or Brave offers a cheap
 * "within N metres of a line" query, so the box is deliberately generous and the ranking discards
 * what is far from the route. OSM and Google query the box; Brave queries a covering circle around
 * the center and the client filters results with [contains]. [key] is a rounded, key-safe
 * identifier for the search cache.
 */
internal data class CorridorBounds(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    fun key(): String = String.format(Locale.ROOT, "%.2f,%.2f,%.2f,%.2f", south, west, north, east)

    fun centerLat(): Double = (south + north) / 2.0

    fun centerLon(): Double = (west + east) / 2.0

    fun contains(lat: Double, lon: Double): Boolean =
        lat >= south && lat <= north && lon >= west && lon <= east

    /** Radius in metres from the box center that reaches its farthest corner, for radius-biased APIs. */
    fun coveringRadiusMeters(): Int {
        val corners = listOf(south to west, south to east, north to west, north to east)
        val farthest = corners.maxOf { (lat, lon) ->
            PlaceGeometry.distanceMeters(centerLat(), centerLon(), lat, lon)
        }
        return ceil(farthest).toInt().coerceAtLeast(MIN_RADIUS_METERS)
    }

    companion object {
        /** ~2 km of margin: the detour budget can reach outside a tight line. */
        private const val PAD_DEG = 0.02
        private const val MIN_RADIUS_METERS = 500

        fun of(anchors: List<RouteAnchor>): CorridorBounds? {
            if (anchors.size < 2) return null
            val south = (anchors.minOf { it.lat } - PAD_DEG).coerceIn(-90.0, 90.0)
            val north = (anchors.maxOf { it.lat } + PAD_DEG).coerceIn(-90.0, 90.0)
            val west = (anchors.minOf { it.lon } - PAD_DEG).coerceIn(-180.0, 180.0)
            val east = (anchors.maxOf { it.lon } + PAD_DEG).coerceIn(-180.0, 180.0)
            return CorridorBounds(south, west, north, east)
        }
    }
}

/** What the driver asked for; the OSM tags and Google place types for each live with the clients. */
enum class PoiKind { FUEL, CHARGING, FOOD, COFFEE, PARKING, PHARMACY, TOILET, SUPERMARKET }

/** How the detour was measured — never present a geometric estimate as traffic-aware. */
enum class DetourBasis { ESTIMATE, TRAFFIC_AWARE }

/**
 * One point of the route the ranking walks. [NavigationStateStore] holds the destination and stops
 * as text, so the caller resolves them to coordinates before searching; an unresolvable route has no
 * anchors and the search reports that instead of inventing a corridor.
 *
 * [precision] is how precisely a geocoded point was matched (D3.1); it stays
 * [AddressPrecision.UNKNOWN] for points that did not come from address resolution (a live fix,
 * a stored place).
 */
data class RouteAnchor(
    val lat: Double,
    val lon: Double,
    val precision: AddressPrecision = AddressPrecision.UNKNOWN,
)

data class PoiSearchRequest(
    val kind: PoiKind,
    val anchors: List<RouteAnchor>,
    val maxDetourMeters: Int = DEFAULT_MAX_DETOUR_METERS,
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_MAX_DETOUR_METERS = 4_000
        const val DEFAULT_LIMIT = 5
    }
}

/** A candidate with the detour the ranking measured for it. */
data class RankedPoi(
    val candidate: PoiCandidate,
    /** Extra driving distance versus staying on the route; a straight-line estimate unless [basis]
     *  is [DetourBasis.TRAFFIC_AWARE]. */
    val detourMeters: Int,
    /** Extra driving time; only a traffic-aware backend can fill it. */
    val detourSeconds: Int? = null,
    /** Progress along the anchor chain, 0 = start, 1 = destination. */
    val progressFraction: Double,
    val basis: DetourBasis,
)

sealed interface PoiSearchResult {
    /** [source] is the provider that actually answered (`google`, `osm`, `brave`); null preserves
     *  the legacy derivation from [basis] for callers that predate provider labelling. */
    data class Found(
        val ranked: List<RankedPoi>,
        val basis: DetourBasis,
        val source: String? = null,
    ) : PoiSearchResult

    /** The route has fewer than two anchors: a corridor cannot be built. */
    data object NoRoute : PoiSearchResult

    /** The search ran and found nothing within the detour budget. */
    data object NoCandidates : PoiSearchResult

    /** Every candidate was measured and none has a driving route: a definitive "no", not a failure
     *  and not "nothing within budget". */
    data object Unreachable : PoiSearchResult

    data class Failed(val reason: String) : PoiSearchResult
}
