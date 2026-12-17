package com.bydmate.app.agent.nav

import com.bydmate.app.data.automation.RouteNavigatorUris

/**
 * Keeps the navigators that were supported before the assistant integration working: Yandex
 * Navigator, Yandex Maps, 2GIS and Waze, through their existing deep links.
 *
 * These apps have no waypoint support, so a stop request is reported as unsupported instead of
 * opening a route that silently ignores it. A free-text destination can only be *searched* in them
 * (Yandex Navigator has no documented text-route link), which is reported as degraded: the app opens
 * on the result list and the driver still taps to start. That search-only outcome also clears any
 * previously tracked route because no route is active any more.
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
        val point = parseRouteCoordinates(destination)
        val uri = when {
            point != null && navigator == RouteNavigatorUris.MAPS ->
                RouteNavigatorUris.mapsRoute(point.first, point.second)
            point != null -> RouteNavigatorUris.route(navigator, point.first, point.second)
            navigator == RouteNavigatorUris.MAPS -> RouteNavigatorUris.mapsSearch(destination)
            else -> RouteNavigatorUris.search(navigator, destination)
        }
        if (!launcher.launch(uri, null)) return NavigationResult.Failed(FAILED_LAUNCH)
        if (point == null) {
            // Launched the app's search screen, not a route: clear any prior route so callers
            // never treat it as active, and do not arm a new one.
            state.clear()
            return NavigationResult.Degraded(SEARCH_ONLY, MANUAL_START)
        }
        state.set(NavigationStateStore.Route(
            providerId = id,
            destination = destination,
            waypoints = emptyList(),
            startedAtMs = nowMs(),
            destinationLat = point.first,
            destinationLon = point.second,
        ))
        return NavigationResult.Ok(OK_ROUTE)
    }

    private companion object {
        const val NO_WAYPOINTS = "navigator_has_no_waypoints"
        const val NO_CLEAR = "navigator_has_no_clear_intent"
        const val FAILED_LAUNCH = "navigator_not_installed"
        const val OK_ROUTE = "guidance_started"
        const val SEARCH_ONLY = "search_only_not_started"
        const val MANUAL_START = "tap_the_start_button"
    }
}
