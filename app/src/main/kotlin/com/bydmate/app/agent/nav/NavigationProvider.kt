package com.bydmate.app.agent.nav

/**
 * A navigation app the assistant can drive.
 *
 * The port exists so the assistant never speaks one app's deep links directly: capabilities decide
 * what is possible on this device, and every implementation reports an honest outcome instead of
 * assuming a launch worked. No implementation may gate on car model or firmware — only on what the
 * package manager and the app itself report.
 */
interface NavigationProvider {
    /**
     * Stable id, also the value persisted in settings: `google_maps`, `yandex_navi`, `yandex_maps`,
     * `2gis`, `waze`.
     */
    val id: String

    /** What this app can actually do here, probed when the provider is resolved — never assumed. */
    val capabilities: NavigationCapabilities

    /** Executes one command, or reports why it could not. */
    suspend fun execute(command: NavigationCommand): NavigationResult
}

/**
 * What the resolved provider supports.
 *
 * A false flag is an honest "this app cannot do that on this device", so the caller degrades with
 * the right wording instead of promising a stop it cannot add.
 */
data class NavigationCapabilities(
    val canStart: Boolean,
    val canAddStop: Boolean,
    val canManageRoute: Boolean,
    val canObserveGuidance: Boolean,
)

/**
 * One navigation request.
 *
 * Destinations and waypoints are free-form addresses or coordinates, exactly as geocoded or typed;
 * the provider owns encoding them for its own app.
 */
sealed interface NavigationCommand {
    /** Start a route from the device's current location. */
    data class Start(
        val destination: String,
        val waypoints: List<String> = emptyList(),
    ) : NavigationCommand

    /**
     * Add a stop to a route that is already running.
     *
     * No supported app exposes an append-to-live-route API, so providers re-issue the whole route:
     * [origin] is the current location (null means "let the app decide") and [waypoints] carries
     * every stop, including the one being added. Guidance restarts — the result says so.
     */
    data class AddStop(
        val origin: String?,
        val destination: String,
        val waypoints: List<String>,
    ) : NavigationCommand

    /** Replace the destination, dropping any stops. */
    data class ReplaceDestination(val destination: String) : NavigationCommand

    /** Leave guidance. */
    data object Clear : NavigationCommand
}

/** The honest outcome. Only [Ok] may be reported to the driver as done. */
sealed interface NavigationResult {
    /** The app accepted the command. [detail] is a short machine tag, never user prose. */
    data class Ok(val detail: String) : NavigationResult

    /** The capability is absent on this device or provider. */
    data class Unsupported(val reason: String) : NavigationResult

    /**
     * The command was issued but cannot be confirmed; [manualHint] tells the driver what to tap.
     * Used where a launch succeeds without the app acknowledging it.
     */
    data class Degraded(val reason: String, val manualHint: String) : NavigationResult

    /** The launch failed. */
    data class Failed(val reason: String) : NavigationResult
}
