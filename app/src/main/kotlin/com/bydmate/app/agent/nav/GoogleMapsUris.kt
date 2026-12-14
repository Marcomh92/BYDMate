package com.bydmate.app.agent.nav

import android.net.Uri

/**
 * Google Maps links, built as documented universal `maps/dir` and `maps/search` URLs rather than a
 * proprietary scheme.
 *
 * Why these URLs and not `google.navigation:`: the universal URL is the only documented form that
 * carries **waypoints** (up to 9) in the Maps app, needs no API key and no billing, and does not
 * require the driver to tap anything. `google.navigation:q=…` is documented for a single destination
 * only. Both are opened with `ACTION_VIEW`; the Maps package is pinned by the caller so an installed
 * browser cannot win the intent.
 *
 * `api=1` is mandatory. `|` must be percent-encoded (`%7C`) or the waypoint list is truncated by the
 * parser, hence [Uri.encode] on the joined list.
 */
object GoogleMapsUris {

    /** Package that must be installed for these links to reach the Maps app. */
    const val PACKAGE = "com.google.android.apps.maps"

    /** Documented ceiling; the mobile web form accepts fewer, which is why the provider reports drops. */
    const val MAX_WAYPOINTS = 9

    /** Documented practical ceiling for the whole URL. */
    const val MAX_URL_LENGTH = 2048

    private const val DIRECTIONS_BASE = "https://www.google.com/maps/dir/?api=1"

    /** A built route link plus what had to be dropped to fit [MAX_URL_LENGTH]. */
    data class RouteUrl(
        val url: String,
        val usedWaypoints: List<String>,
        val droppedWaypoints: Int,
    )

    /**
     * Builds a "start guidance to [destination] via [waypoints]" link.
     *
     * `origin` is deliberately omitted: by the documented rules `dir_action=navigate` starts
     * turn-by-turn guidance only when the origin is absent (the app then uses the device location).
     * Passing the current position as text would make Maps show a preview and wait for a tap.
     *
     * @return null when even the destination alone exceeds [MAX_URL_LENGTH] — a caller bug, since
     *   destinations are capped upstream; waypoints are dropped from the end to fit and reported.
     */
    fun route(
        destination: String,
        waypoints: List<String> = emptyList(),
        travelMode: String = "driving",
        startGuidance: Boolean = true,
    ): RouteUrl? {
        val capped = waypoints.filter { it.isNotBlank() }.take(MAX_WAYPOINTS)
        var used = capped
        while (true) {
            val url = buildRoute(destination, used, travelMode, startGuidance)
            if (url.length <= MAX_URL_LENGTH) {
                return RouteUrl(url, used, capped.size - used.size)
            }
            if (used.isEmpty()) return null
            used = used.dropLast(1)
        }
    }

    /** Single-destination turn-by-turn form; kept for callers that cannot use the universal URL. */
    fun navigation(destination: String, mode: Char = 'd'): String =
        "google.navigation:q=${Uri.encode(destination)}&mode=$mode"

    /** Free-text search on the map, no guidance. */
    fun search(query: String): String =
        "https://www.google.com/maps/search/?api=1&query=${Uri.encode(query)}"

    /** Pin without a route. */
    fun showPoint(lat: Double, lon: Double): String =
        "https://www.google.com/maps/@?api=1&map_action=map&center=$lat,$lon&zoom=14"

    /** Coordinate route, for callers that hold a geocoded point rather than a name. */
    fun routeToPoint(lat: Double, lon: Double): String =
        "$DIRECTIONS_BASE&destination=$lat,$lon&travelmode=driving&dir_action=navigate"

    private fun buildRoute(
        destination: String,
        waypoints: List<String>,
        travelMode: String,
        startGuidance: Boolean,
    ): String = buildString {
        append(DIRECTIONS_BASE)
        append("&destination=").append(Uri.encode(destination))
        if (waypoints.isNotEmpty()) {
            // One encode over the joined list turns each separator into %7C.
            append("&waypoints=").append(Uri.encode(waypoints.joinToString("|")))
        }
        append("&travelmode=").append(Uri.encode(travelMode))
        if (startGuidance) append("&dir_action=navigate")
    }
}
