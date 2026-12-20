package com.bydmate.app.assistant.ports

/** One route action for [RouteLauncherPort.launch]. */
data class RouteLaunchRequest(
    val destination: RouteDestination,
    val mode: RouteMode = RouteMode.START,
    /** Waypoints before the destination for [RouteMode.START], in order; ignored for other modes. */
    val via: List<RouteDestination> = emptyList(),
    /** Navigator app the driver named explicitly; null uses the configured navigator. */
    val app: String? = null,
    /**
     * True when the driver asked to start driving (the go / start command), not only to build
     * the route.
     * On a navigator that needs its own start button (Yandex Navigator) the route-start path
     * presses that button after a successful launch; navigators that start guidance from the
     * link itself ignore it. Default false keeps existing callers unchanged.
     */
    val autoGo: Boolean = false,
    /**
     * True when the destination or a stop is not an exact point (text the navigator must
     * resolve, or a street-level match); echoed on [RouteLaunchOutcome.Started.approximate].
     */
    val approximate: Boolean = false,
    /**
     * Optional wall-clock deadline (epoch milliseconds) by which post-launch enrichment must
     * finish: destination re-geocoding and range assessment share the remaining time and are
     * skipped once it has passed. Null uses the service's own 2 s budgets.
     */
    val postLaunchDeadlineMs: Long? = null,
)

/** Why a route action failed. */
enum class RouteLaunchFailure {
    /** `add_stop` was requested while no route is active. */
    NO_ACTIVE_ROUTE,

    /** The configured or named navigator is not installed. */
    NAVIGATOR_NOT_INSTALLED,

    /** The navigator could not be launched. */
    LAUNCH_FAILED,

    /** The configured navigator cannot perform the requested mode or waypoints. */
    UNSUPPORTED,

    /** The destination could not be resolved. */
    NOT_FOUND,

    /** The port is bound to the placeholder stub. */
    UNAVAILABLE,

    /** Another failure the service could not classify. */
    FAILED,
}

/** Range and arrival fields of a launched route; each is null when it could not be assessed. */
data class RouteAssessment(
    /** Minutes of driving; only from a computed estimate, never invented (Section 4.13). */
    val etaMin: Int? = null,
    val etaMinLow: Int? = null,
    val etaMinHigh: Int? = null,
    /** Battery state of charge expected at arrival, in percent. */
    val arrivalBatteryPct: Int? = null,
    /** Whether the remaining range covers the route. */
    val rangeOk: Boolean? = null,
)

/** Outcome of [RouteLauncherPort.launch]. */
sealed interface RouteLaunchOutcome {
    /** A new route was started; [provider] is the navigator id (for example `google_maps`). */
    data class Started(
        val provider: String,
        val destination: String,
        val assessment: RouteAssessment = RouteAssessment(),
        /**
         * Model-facing warnings about the started route, such as `via` stops the navigator could
         * not fit into its route link; empty when the route is exactly what was asked for.
         */
        val warnings: List<String> = emptyList(),
        /**
         * True when the start is not an exact point: the navigator was given text to resolve or
         * a street-level/approximate match. False for exact coordinates and for resolved named
         * places, saved places or slots that carry coordinates; a ref or saved place whose
         * address is only text stays true.
         */
        val approximate: Boolean = false,
    ) : RouteLaunchOutcome

    /** A stop was added to the active route; [destination] is the stop label. */
    data class StopAdded(
        val provider: String,
        val destination: String,
        val assessment: RouteAssessment = RouteAssessment(),
        /** Model-facing warnings about the re-issued route; empty when none. */
        val warnings: List<String> = emptyList(),
    ) : RouteLaunchOutcome

    /** The destination was shown on the map without guidance. */
    data class PreviewShown(val provider: String, val destination: String) : RouteLaunchOutcome

    data class Failure(val reason: RouteLaunchFailure) : RouteLaunchOutcome
}

/** Outcome of resolving a spoken address through the geocode chain (Section 4.13). */
sealed interface AddressResolveOutcome {
    /**
     * Exactly one destination was resolved; [approximate] is true when it came from text without
     * a house number (a street-level match the driver may not have meant exactly) or from a
     * text-only destination.
     */
    data class Resolved(
        val destination: RouteDestination,
        val backend: String,
        val approximate: Boolean = false,
    ) : AddressResolveOutcome

    /** Several candidates; the caller asks which and navigates to the picked address ref. */
    data class Candidates(val candidates: List<AddressCandidate>, val backend: String) : AddressResolveOutcome

    /** The chain found nothing; the caller passes the text to the navigator as given. */
    data object Unresolved : AddressResolveOutcome

    data class Failure(val reason: PortFailure) : AddressResolveOutcome
}

/**
 * The one route-start path for `navigate`, entity-card buttons and offline commands (Section
 * 4.13; AV-10).
 *
 * Implementations honor the configured navigator, commit route state through
 * `NavigationStateStore` (INV-327), assess range, and never block or flip the result on the
 * foreground check. Implemented in P3-U4 by `RouteStarter`.
 */
interface RouteLauncherPort {
    /** Resolves free text through the geocode chain: Places text search, then the Android Geocoder. */
    suspend fun resolveAddress(query: String): AddressResolveOutcome

    /** Starts a route, adds a stop to the active route, or shows a destination on the map. */
    suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome
}
