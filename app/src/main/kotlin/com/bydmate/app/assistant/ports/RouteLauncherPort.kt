package com.bydmate.app.assistant.ports

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ContentOrigin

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
     * On a navigator that needs its own start button (Yandex Navigator, or Google Maps in the
     * `native` multi-stop strategy) the route-start path presses that button after a successful
     * launch; navigators that start guidance from the link itself ignore it. Default false keeps
     * existing callers unchanged.
     */
    val autoGo: Boolean = false,
    /**
     * True when the destination or a stop is not an exact point (text the navigator must
     * resolve, or a street-level match); echoed on [RouteLaunchOutcome.Started.approximate].
     */
    val approximate: Boolean = false,
    /**
     * Optional wall-clock deadline (epoch milliseconds) by which the launch returns: its waits
     * are clamped to it, destination re-geocoding and range assessment share the remaining time
     * and are skipped once it has passed, and a launch still running then ends as
     * [RouteLaunchFailure.TIMEOUT] or [RouteLaunchFailure.OUTCOME_UNKNOWN] (a tracked `add_stop`
     * stays [RouteLaunchOutcome.StopAdded]). Null uses the service's own budgets.
     */
    val postLaunchDeadlineMs: Long? = null,
    /**
     * Content-free instance key of the calendar event a started route leads to (`calendar` event
     * ref, Section 4.4.4); recorded on the tracked route so later features know the event behind
     * the route. Ignored for modes other than [RouteMode.START].
     */
    val sourceRef: String? = null,
    /** Provenance of the destination data (D-9): phone routes are scrubbed before persistence. */
    val contentOrigin: ContentOrigin = ContentOrigin.CAR,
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

    /**
     * `add_stop` was requested while Google Maps guidance is active but the assistant has no
     * tracked route plan to add the stop to (a route started in Maps, D2.6): the caller must
     * ask the driver for the final destination instead of replacing the route.
     */
    NEEDS_FINAL_DESTINATION,

    /** The destination could not be resolved. */
    NOT_FOUND,

    /** The deadline passed before anything was sent to the navigator. */
    TIMEOUT,

    /** The request was sent but the deadline passed before it was known to have worked. */
    OUTCOME_UNKNOWN,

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
        /** Multi-stop strategy that started the route (`legs` or `native`); null for single-destination starts. */
        val mode: String? = null,
        /** Label of the stop guidance heads to first; null for single-destination starts. */
        val guidingTo: String? = null,
        /** True when an active route was relaunched to add the stop instead of extending the plan. */
        val relaunched: Boolean = false,
    ) : RouteLaunchOutcome

    /** A stop was added to the active route; [destination] is the stop label. */
    data class StopAdded(
        val provider: String,
        val destination: String,
        val assessment: RouteAssessment = RouteAssessment(),
        /** Model-facing warnings about the re-issued route; empty when none. */
        val warnings: List<String> = emptyList(),
        /** Multi-stop strategy the plan uses (`legs` or `native`); null for legacy navigators. */
        val mode: String? = null,
        /** Label of the stop guidance heads to after adding the stop; null when unknown. */
        val guidingTo: String? = null,
        /** True when guidance was relaunched (to the new stop or a preview); false when appended to the plan. */
        val relaunched: Boolean = false,
    ) : RouteLaunchOutcome

    /**
     * The destination was shown on the map without guidance.
     *
     * For a `native` multi-stop preview shown because the Start press or its confirmation did
     * not complete, [stopCount] is the number of stops Maps shows in the preview (the final
     * destination excluded) and [mode] is `native`; both keep their defaults for plain previews.
     */
    data class PreviewShown(
        val provider: String,
        val destination: String,
        val stopCount: Int = 0,
        val mode: String? = null,
    ) : RouteLaunchOutcome

    data class Failure(val reason: RouteLaunchFailure) : RouteLaunchOutcome
}

/** Outcome of resolving a spoken address through the geocode chain (Section 4.13). */
sealed interface AddressResolveOutcome {
    /**
     * Exactly one destination was resolved. [approximate] is true unless the query had a house
     * number and [precision] is [AddressPrecision.HOUSE] (D3.2), so a house-number query
     * matched at street or town level is never silently exact.
     */
    data class Resolved(
        val destination: RouteDestination,
        val backend: String,
        val approximate: Boolean = false,
        val precision: AddressPrecision = AddressPrecision.UNKNOWN,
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
