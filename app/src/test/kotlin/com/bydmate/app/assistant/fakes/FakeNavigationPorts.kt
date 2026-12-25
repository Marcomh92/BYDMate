package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.NavigatorApp
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteAssessment
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort

/** The two Kerkstraat candidates an ambiguous spoken address resolves to (S9). */
val ambiguousKerkstraatCandidates: List<AddressCandidate> = listOf(
    AddressCandidate(formatted = "Kerkstraat 12, Haarlem", lat = 52.387, lon = 4.646),
    AddressCandidate(formatted = "Kerkstraat 12, Haarlem Centrum", lat = 52.389, lon = 4.650),
)

/**
 * Deterministic [RouteLauncherPort].
 *
 * Address resolution: a query containing "ambiguous" yields [ambiguousKerkstraatCandidates];
 * one containing "kerkstraat" resolves to the Haarlem coordinates; anything else is
 * unresolved, so the text goes to the navigator as given. Launch records every request,
 * honors a driver-named app only when it is in [installedAppLabels], fails `add_stop`
 * without [activeRoute], and reports a computed ETA (6 min for an Albert Heijn label,
 * 24 min for Home/Kerkstraat, 10 min otherwise) with provider `google_maps` by default.
 */
class FakeRouteLauncherPort : RouteLauncherPort {

    var failure: RouteLaunchFailure? = null
    var resolveFailure: PortFailure? = null

    /**
     * Multi-candidate geocode knob (W-10 CAL-10 / D-12): when set, [resolveAddress]
     * answers from this list instead of the keyword rules below — one candidate
     * resolves (coordinates when carried, text otherwise), several become
     * [AddressResolveOutcome.Candidates], none is unresolved. Null (the default)
     * keeps every existing call site on the keyword rules unchanged.
     */
    var resolveCandidates: List<AddressCandidate>? = null
    var activeRoute: Boolean = false
    var installedAppLabels: List<String> = listOf("Waze")

    // Wave B outcome fields (D2.5): echoed verbatim on started/stop_added/preview results.
    var startedMode: String? = null
    var startedGuidingTo: String? = null
    var startedRelaunched: Boolean = false
    var stopAddedMode: String? = null
    var stopAddedGuidingTo: String? = null
    var stopAddedRelaunched: Boolean = false
    var previewStopCount: Int = 0
    var previewMode: String? = null

    /** Runs as a launch begins: lets a test capture what was on screen at that moment. */
    var onLaunch: (() -> Unit)? = null

    val launches: MutableList<RouteLaunchRequest> = mutableListOf()
    val resolveQueries: MutableList<String> = mutableListOf()

    override suspend fun resolveAddress(query: String): AddressResolveOutcome {
        resolveQueries += query
        resolveFailure?.let { return AddressResolveOutcome.Failure(it) }
        resolveCandidates?.let { candidates ->
            val single = candidates.singleOrNull()
            return when {
                candidates.isEmpty() -> AddressResolveOutcome.Unresolved
                single == null -> AddressResolveOutcome.Candidates(candidates, BACKEND)
                single.lat != null && single.lon != null -> AddressResolveOutcome.Resolved(
                    destination = RouteDestination.Coordinates(single.lat, single.lon, single.formatted),
                    backend = BACKEND,
                )
                else -> AddressResolveOutcome.Resolved(
                    destination = RouteDestination.Text(single.formatted, single.formatted),
                    backend = BACKEND,
                )
            }
        }
        val lower = query.lowercase(java.util.Locale.ROOT)
        return when {
            "ambiguous" in lower -> AddressResolveOutcome.Candidates(
                candidates = ambiguousKerkstraatCandidates,
                backend = BACKEND,
            )
            "kerkstraat" in lower -> AddressResolveOutcome.Resolved(
                destination = RouteDestination.Coordinates(
                    lat = 52.387,
                    lon = 4.646,
                    label = "Kerkstraat 12, Haarlem",
                ),
                backend = BACKEND,
            )
            "stationsplein" in lower -> AddressResolveOutcome.Resolved(
                destination = RouteDestination.Coordinates(
                    lat = 52.378,
                    lon = 4.900,
                    label = "Stationsplein 11, Amsterdam",
                ),
                backend = BACKEND,
            )
            else -> AddressResolveOutcome.Unresolved
        }
    }

    override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
        onLaunch?.invoke()
        launches += request
        failure?.let { return RouteLaunchOutcome.Failure(it) }
        val app = request.app?.trim()?.takeIf { it.isNotEmpty() }
        if (app != null && installedAppLabels.none { it.equals(app, ignoreCase = true) }) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
        }
        if (request.mode == RouteMode.ADD_STOP && !activeRoute) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.NO_ACTIVE_ROUTE)
        }
        val provider = app?.lowercase(java.util.Locale.ROOT) ?: DEFAULT_PROVIDER
        val label = request.destination.label
        val assessment = assessmentFor(label)
        return when (request.mode) {
            RouteMode.START -> RouteLaunchOutcome.Started(
                provider, label, assessment,
                mode = startedMode, guidingTo = startedGuidingTo, relaunched = startedRelaunched,
            )
            RouteMode.ADD_STOP -> RouteLaunchOutcome.StopAdded(
                provider, label, assessment,
                mode = stopAddedMode, guidingTo = stopAddedGuidingTo, relaunched = stopAddedRelaunched,
            )
            RouteMode.PREVIEW -> RouteLaunchOutcome.PreviewShown(
                provider, label, stopCount = previewStopCount, mode = previewMode,
            )
        }
    }

    private fun assessmentFor(label: String): RouteAssessment = when {
        label.contains("Albert Heijn") -> RouteAssessment(
            etaMin = 6, etaMinLow = 5, etaMinHigh = 8, arrivalBatteryPct = 74, rangeOk = true,
        )
        label.contains("Kerkstraat") || label.startsWith("Home") -> RouteAssessment(
            etaMin = 24, etaMinLow = 22, etaMinHigh = 27, arrivalBatteryPct = 58, rangeOk = true,
        )
        else -> RouteAssessment(etaMin = 10, etaMinLow = 9, etaMinHigh = 12, arrivalBatteryPct = 70, rangeOk = true)
    }

    companion object {
        const val BACKEND: String = "fake-geocoder"
        const val DEFAULT_PROVIDER: String = "google_maps"
    }
}

/** Deterministic [NavigatorAppsPort]: Google Maps configured, Google Maps and Waze installed. */
class FakeNavigatorAppsPort(
    var configured: List<String> = listOf("com.google.android.apps.maps"),
    var installed: List<NavigatorApp> = listOf(
        NavigatorApp(label = "Google Maps", packageName = "com.google.android.apps.maps"),
        NavigatorApp(label = "Waze", packageName = "com.waze"),
    ),
) : NavigatorAppsPort {

    override suspend fun configuredPackages(): List<String> = configured

    override suspend fun installedApps(): List<NavigatorApp> = installed
}

/**
 * Deterministic [SavedPlacesPort] over [Section5Fixtures.savedPlaces].
 *
 * Address lookup: "ambiguous" yields the two Kerkstraat candidates, "kerkstraat" and
 * "dorpsstraat" resolve to their single candidate, anything else matches nothing.
 */
class FakeSavedPlacesPort(
    var places: List<SavedPlace> = Section5Fixtures.savedPlaces,
) : SavedPlacesPort {

    var failure: PortFailure? = null

    val lookupQueries: MutableList<String> = mutableListOf()

    override suspend fun findSavedPlace(name: String): SavedPlaceOutcome {
        failure?.let { return SavedPlaceOutcome.Failure(it) }
        val exact = places.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
        val contained = places.firstOrNull { it.name.contains(name.trim(), ignoreCase = true) }
        val place = exact ?: contained ?: return SavedPlaceOutcome.NotFound
        return SavedPlaceOutcome.Found(place)
    }

    override suspend fun listSavedPlaces(): SavedPlacesOutcome {
        failure?.let { return SavedPlacesOutcome.Failure(it) }
        return SavedPlacesOutcome.Places(places)
    }

    override suspend fun lookupAddress(query: String): AddressLookupOutcome {
        lookupQueries += query
        failure?.let { return AddressLookupOutcome.Failure(it) }
        val lower = query.lowercase(java.util.Locale.ROOT)
        val candidates = when {
            "ambiguous" in lower -> ambiguousKerkstraatCandidates
            "kerkstraat" in lower -> listOf(
                AddressCandidate(formatted = "Kerkstraat 12, Haarlem", lat = 52.387, lon = 4.646),
            )
            "dorpsstraat" in lower -> listOf(
                AddressCandidate(formatted = "Dorpsstraat 3, Bloemendaal", lat = 52.420, lon = 4.608),
            )
            else -> emptyList()
        }
        return AddressLookupOutcome.Candidates(candidates, BACKEND)
    }

    companion object {
        const val BACKEND: String = "fake-geocoder"
    }
}
