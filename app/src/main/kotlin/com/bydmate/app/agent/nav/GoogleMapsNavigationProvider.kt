package com.bydmate.app.agent.nav

import com.bydmate.app.navdata.NavGuidanceHub
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Drives Google Maps.
 *
 * There is no append-to-live-route API for Maps, and Maps ignores `waypoints` together with
 * `dir_action=navigate` (D2.1), so `Start` and `AddStop` launch single-destination guidance; a
 * launch asked for stops leaves them out of the link and reports [NavigationResult.Degraded]
 * `waypoints_dropped_N` rather than pretending they were added. Stops reach Maps only through the
 * directions preview built with `startGuidance = false`, which `RouteStarter` launches. The active
 * route is recorded in [NavigationStateStore] because Maps exposes no public way to read it back;
 * a coordinate destination carries its parsed coordinates, and a same-route reissue keeps the
 * previous destination coordinates and route-plan fields when the destination text did not change.
 */
@Singleton
class GoogleMapsNavigationProvider @Inject constructor(
    private val launcher: NavigationUriLauncher,
    private val state: NavigationStateStore,
    private val googlePackages: GoogleMapsPackageResolver,
) : NavigationProvider {

    override val id: String = ID

    /**
     * True for every capability except clearing: the documented universal URLs cover start, stops
     * and replacement, and guidance is observed through this app's own accessibility/notification
     * collection. Maps has no public "stop guidance" intent, so [NavigationCommand.Clear] is
     * unsupported rather than faked.
     */
    override val capabilities: NavigationCapabilities = NavigationCapabilities(
        canStart = true,
        canAddStop = true,
        canManageRoute = true,
        canObserveGuidance = true,
    )

    // Seam for deterministic tests.
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override suspend fun execute(command: NavigationCommand): NavigationResult = when (command) {
        is NavigationCommand.Start -> issue(command.destination, command.waypoints)
        is NavigationCommand.AddStop -> reissue(command.destination, command.waypoints)
        is NavigationCommand.ReplaceDestination -> issue(command.destination, emptyList())
        NavigationCommand.Clear -> NavigationResult.Unsupported(CLEAR_UNSUPPORTED)
    }

    private fun issue(destination: String, waypoints: List<String>): NavigationResult {
        val built = GoogleMapsUris.route(destination, waypoints)
            ?: return NavigationResult.Failed(FAILED_URL)
        launchRoute(built.url, destination)?.let { return NavigationResult.Failed(it) }
        setTrackedRoute(destination, built.usedWaypoints, state.current())
        return if (built.droppedWaypoints > 0) {
            // Still honest: the route started, but without every stop the driver asked for.
            NavigationResult.Degraded(
                DROPPED_PREFIX + built.droppedWaypoints,
                MANUAL_PICK_STOPS,
            )
        } else {
            NavigationResult.Ok(OK_STARTED)
        }
    }

    private fun reissue(destination: String, waypoints: List<String>): NavigationResult {
        val built = GoogleMapsUris.route(destination, waypoints)
            ?: return NavigationResult.Failed(FAILED_URL)
        launchRoute(built.url, destination)?.let { return NavigationResult.Failed(it) }
        setTrackedRoute(destination, built.usedWaypoints, state.current())
        return if (built.droppedWaypoints > 0) {
            NavigationResult.Degraded(
                DROPPED_PREFIX + built.droppedWaypoints,
                MANUAL_PICK_STOPS,
            )
        } else {
            // Guidance does restart: the app builds a fresh route, it does not insert a via point.
            NavigationResult.Ok(OK_REISSUED)
        }
    }

    /**
     * Records the launched route, using parsed destination coordinates or, when the same provider
     * re-issues the same destination text, coordinates already known for it. A same-route reissue
     * also keeps the plan fields the provider does not own (routing query, current target,
     * remaining stops, strategy, preview deadline, restore stamp); a fresh route to another
     * destination starts with plan defaults.
     */
    private fun setTrackedRoute(
        destination: String,
        waypoints: List<String>,
        previous: NavigationStateStore.Route?,
    ) {
        val sameRoute = previous?.takeIf { it.providerId == id && it.destination == destination }
        val preserved = sameRoute?.let { route ->
            val lat = route.destinationLat
            val lon = route.destinationLon
            if (lat != null && lon != null) lat to lon else null
        }
        val coordinates = parseRouteCoordinates(destination) ?: preserved
        val fresh = NavigationStateStore.Route(
            providerId = id,
            destination = destination,
            waypoints = waypoints,
            startedAtMs = nowMs(),
            destinationLat = coordinates?.first,
            destinationLon = coordinates?.second,
        )
        state.set(
            if (sameRoute == null) {
                fresh
            } else {
                fresh.copy(
                    routingQuery = sameRoute.routingQuery,
                    currentTarget = sameRoute.currentTarget,
                    remainingStops = sameRoute.remainingStops,
                    strategy = sameRoute.strategy,
                    previewDeadlineMs = sameRoute.previewDeadlineMs,
                    restoredAtMs = sameRoute.restoredAtMs,
                )
            },
        )
    }

    /**
     * Launches [url] in the installed Maps variants in preference order. Returns the failure tag
     * when no variant is installed or none accepted the intent, or null when a launch succeeded.
     */
    private fun launchRoute(url: String, destination: String): String? {
        val candidates = googlePackages.installedPackages()
        if (candidates.isEmpty()) return FAILED_LAUNCH
        val launched = candidates.any { launcher.launch(url, it) }
        if (!launched) return FAILED_LAUNCH_REFUSED
        // The route link starts guidance without a screen that names the destination.
        NavGuidanceHub.noteGoogleLaunch(destination.takeIf { parseRouteCoordinates(it) == null }, nowMs())
        return null
    }

    companion object {
        /** Matches the persisted navigator setting value for Google Maps. */
        const val ID = "google"

        private const val CLEAR_UNSUPPORTED = "google_maps_has_no_clear_intent"
        private const val FAILED_URL = "route_url_too_long"
        private const val FAILED_LAUNCH = "google_maps_not_installed"
        private const val FAILED_LAUNCH_REFUSED = "google_maps_launch_failed"
        private const val OK_STARTED = "guidance_started"
        private const val OK_REISSUED = "route_reissued_guidance_restarted"
        private const val DROPPED_PREFIX = "waypoints_dropped_"
        private const val MANUAL_PICK_STOPS = "stops_dropped_add_them_in_maps"
    }
}
