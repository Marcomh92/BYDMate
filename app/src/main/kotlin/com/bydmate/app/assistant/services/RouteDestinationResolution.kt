package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.ports.DESTINATION_REASON_NOT_EXPOSED as PORT_DESTINATION_REASON_NOT_EXPOSED
import com.bydmate.app.assistant.ports.DESTINATION_UNKNOWN_HINT as PORT_DESTINATION_UNKNOWN_HINT
import com.bydmate.app.navdata.NavRouteFacts

/**
 * Services-package forwarder of the canonical `DESTINATION_REASON_NOT_EXPOSED` in
 * `assistant/ports/RouteStatusPort.kt`: [RouteDestinationResolution.reason] when the navigation
 * source does not expose the route destination.
 */
internal const val DESTINATION_REASON_NOT_EXPOSED: String = PORT_DESTINATION_REASON_NOT_EXPOSED

/**
 * Services-package forwarder of the canonical `DESTINATION_UNKNOWN_HINT` in
 * `assistant/ports/RouteStatusPort.kt`; model-facing hint for an active route whose destination
 * the navigation source does not expose.
 */
internal const val DESTINATION_UNKNOWN_HINT: String = PORT_DESTINATION_UNKNOWN_HINT

/**
 * The destination a route surface may report, resolved by [resolveRouteDestination] as the single
 * source for both `route_status` and `<context route>` (D4.2): [label] is a readable place name,
 * or null when no source knows one (the field is then omitted, INV-308); [reason] explains an
 * absent [label] and is set only when [label] is null.
 */
internal data class RouteDestinationResolution(val label: String?, val reason: String? = null)

/**
 * Resolves the active route's destination from the tracked plan's [trackedDestination] first and
 * the live navdata [factsDestination] second, else null. A coordinate-shaped tracked label never
 * wins and is never emitted; coordinate-shaped or blank facts labels are rejected. [reason] is set
 * only when no label is known.
 */
internal fun resolveRouteDestination(
    trackedDestination: String?,
    factsDestination: String?,
): RouteDestinationResolution {
    val tracked = cleanDestinationLabel(trackedDestination)
    val facts = cleanDestinationLabel(factsDestination)
    val coordinateTracked = trackedDestination != null && COORDINATES.matches(trackedDestination.trim())
    val label = when {
        coordinateTracked -> facts
        tracked != null -> tracked
        else -> facts
    }
    return RouteDestinationResolution(
        label = label,
        reason = DESTINATION_REASON_NOT_EXPOSED.takeIf { label == null },
    )
}

/**
 * True when the driver started the route of these facts in Google Maps over the guidance of
 * [tracked], so the tracked plan's destination and stops no longer describe the drive. The app's
 * own preview, started before any guidance of it ran, does not count.
 */
internal fun NavRouteFacts.replaces(tracked: NavigationStateStore.Route): Boolean =
    replacedRouteStartedMs > 0L && replacedRouteStartedMs >= tracked.startedAtMs

/**
 * Trims [raw] to a readable destination label, or null when it is blank or only a `lat,lon` /
 * `lat;lon` coordinate pair (raw coordinates are never reported as a place name, D4.2).
 */
internal fun cleanDestinationLabel(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() && !COORDINATES.matches(it) }

private val COORDINATES = Regex("""^-?\d+(?:\.\d+)?[,;]\s*-?\d+(?:\.\d+)?$""")
