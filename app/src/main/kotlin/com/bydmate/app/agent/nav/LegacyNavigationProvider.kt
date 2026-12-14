package com.bydmate.app.agent.nav

import com.bydmate.app.data.automation.RouteNavigatorUris

/**
 * Keeps the navigators that were supported before the assistant integration working: Yandex
 * Navigator, Yandex Maps, 2GIS and Waze, through their existing deep links.
 *
 * These apps have no waypoint support, so a stop request is reported as unsupported instead of
 * opening a route that silently ignores it. A free-text destination can only be *searched* in them
 * (Yandex Navigator has no documented text-route link), which is reported as degraded: the app opens
 * on the result list and the driver still taps to start.
 */
class LegacyNavigationProvider(
    private val launcher: NavigationUriLauncher,
    private val navigator: String,
    private val state: NavigationStateStore,
) : NavigationProvider {

    override val id: String = navigator

    override val capabilities: NavigationCapabilities = NavigationCapabilities(
        canStart = true,
        canAddStop = false,
        canManageRoute = false,
        // Only the Yandex apps feed NavGuidanceHub; 2GIS and Waze report nothing back.
        canObserveGuidance = navigator == RouteNavigatorUris.YANDEX || navigator == RouteNavigatorUris.MAPS,
    )

    // Deterministic tests, same precedent as AgentOrchestrator.nowMs.
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override suspend fun execute(command: NavigationCommand): NavigationResult = when (command) {
        is NavigationCommand.Start -> issue(command.destination, command.waypoints)
        is NavigationCommand.AddStop -> NavigationResult.Unsupported(NO_WAYPOINTS)
        is NavigationCommand.ReplaceDestination -> issue(command.destination, emptyList())
        NavigationCommand.Clear -> NavigationResult.Unsupported(NO_CLEAR)
    }

    private fun issue(destination: String, waypoints: List<String>): NavigationResult {
        if (waypoints.isNotEmpty()) return NavigationResult.Unsupported(NO_WAYPOINTS)
        val point = coordinates(destination)
        val uri = when {
            point != null && navigator == RouteNavigatorUris.MAPS ->
                RouteNavigatorUris.mapsRoute(point.first, point.second)
            point != null -> RouteNavigatorUris.route(navigator, point.first, point.second)
            navigator == RouteNavigatorUris.MAPS -> RouteNavigatorUris.mapsSearch(destination)
            else -> RouteNavigatorUris.search(navigator, destination)
        }
        if (!launcher.launch(uri, null)) return NavigationResult.Failed(FAILED_LAUNCH)
        state.set(NavigationStateStore.Route(id, destination, emptyList(), nowMs()))
        return if (point != null) {
            NavigationResult.Ok(OK_ROUTE)
        } else {
            NavigationResult.Degraded(SEARCH_ONLY, MANUAL_START)
        }
    }

    /**
     * Parses `"lat,lon"` / `"lat;lon"` — the only destination form these apps can route to without
     * a geocoder. `matchEntire` keeps an address like "улица Ленина 5, корпус 3" from being read as
     * a pair of coordinates.
     */
    private fun coordinates(text: String): Pair<Double, Double>? {
        val match = COORDINATES.matchEntire(text.trim()) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    private companion object {
        val COORDINATES = Regex("""(-?\d{1,3}(?:\.\d+)?)\s*[,;]\s*(-?\d{1,3}(?:\.\d+)?)""")
        const val NO_WAYPOINTS = "navigator_has_no_waypoints"
        const val NO_CLEAR = "navigator_has_no_clear_intent"
        const val FAILED_LAUNCH = "navigator_not_installed"
        const val OK_ROUTE = "guidance_started"
        const val SEARCH_ONLY = "search_only_not_started"
        const val MANUAL_START = "tap_the_start_button"
    }
}
