package com.bydmate.app.assistant.ports

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.data.automation.RouteNavigatorUris

/**
 * Typed reason a domain port could not answer (Sections 4.6, 4.7).
 *
 * Tools map the reasons that are meaningful for them to their own snake_case wire statuses;
 * [UNAVAILABLE] is returned by the placeholder bindings installed until the real services arrive
 * in P3, so every tool reports `unavailable` rather than a misleading outcome.
 */
enum class PortFailure {
    /** Nothing matched the request. */
    NOT_FOUND,

    /** The car's location is unknown, so a here-relative request cannot be answered. */
    NO_LOCATION,

    /** No active route exists, so a route-relative request cannot be answered. */
    NO_ROUTE,

    /** A backend that needs an API key has none configured. */
    KEY_MISSING,

    /** The backend did not answer within its budget. */
    TIMEOUT,

    /** The device denied access to the data (for example the contacts permission). */
    PERMISSION_DENIED,

    /** The requested operation is not supported by the configured provider. */
    UNSUPPORTED,

    /** The backend failed for another reason. */
    FAILED,

    /** The port is bound to the placeholder stub until its real service is wired. */
    UNAVAILABLE,

    /**
     * An active route exists but its destination is unknown (not exposed by the navigator), so
     * a destination-relative request cannot be answered.
     */
    DESTINATION_UNKNOWN,
}

/** Where a place or charger search is anchored (Section 4.7). */
enum class PlaceNear {
    /** Around the car. */
    HERE,

    /** Along the active route. */
    ROUTE,

    /** Near the destination of the active route. */
    DESTINATION,
}

/**
 * One address candidate from geocoding; [lat] and [lon] are null for a text-only match and
 * [precision] says how precisely the backend matched the address (D3.1).
 */
data class AddressCandidate(
    val formatted: String,
    val lat: Double? = null,
    val lon: Double? = null,
    val precision: AddressPrecision = AddressPrecision.UNKNOWN,
)

/**
 * True when [text] carries a standalone house number, so a match can be a house-level address.
 *
 * Accepted forms are a plain number (`12`), a single-letter suffix other than `e`/`E` (`12a`), a
 * hyphenated or slashed addition (`38-A`, `38/A`, `38-2`, `38/2`, `38/2a`), a range (`10-12`) and
 * a letter suffix followed by a range (`38a-2`); trailing sentence punctuation does not hide the
 * number (`Kerkstraat 38.`). Ordinals such as `2e` or `5th` and postcodes such as `1012 AB`,
 * `1012 Amsterdam` or `12345 Berlin` do not count, while a number-first address such as
 * `1234 Main Street` does. Shared by the geocode chain's `approximate` rule (D3.2), the slot
 * saves (D3.3), the slot routing rule (D3.4) and the non-slot Google routing rule (D3.4).
 */
internal fun hasHouseNumber(text: String): Boolean =
    HOUSE_NUMBER.containsMatchIn(POSTCODE.replace(text, " "))

/**
 * True when a slot on [navigatorId] must be routed by its [address] text instead of its
 * coordinates (D3.4).
 *
 * Applies only to Google Maps, which geocodes full addresses itself, and only when [address]
 * contains a house number while [coordPrecision] is not `EXACT` or `HOUSE` (which includes
 * legacy slots without a precision). Every other navigator keeps coordinates-first.
 */
internal fun shouldRouteSlotByText(navigatorId: String, address: String?, coordPrecision: String?): Boolean {
    if (!navigatorId.trim().equals(RouteNavigatorUris.GOOGLE, ignoreCase = true)) return false
    if (!hasHouseNumber(address.orEmpty())) return false
    return normalizeCoordPrecision(coordPrecision) == null
}

/**
 * True when a non-slot address on [navigatorId] must be routed by its [query] text instead of
 * its matched coordinates (D3.4).
 *
 * Applies only to Google Maps, which geocodes full addresses itself, and only when [query]
 * contains a house number while the match [precision] is not [AddressPrecision.HOUSE]. Callers
 * pass the original query text, never the formatted label of a weaker match. Every other
 * navigator and a `HOUSE` match keep coordinates-first.
 */
internal fun shouldRouteAddressByText(
    navigatorId: String,
    query: String,
    precision: AddressPrecision,
): Boolean {
    if (!navigatorId.trim().equals(RouteNavigatorUris.GOOGLE, ignoreCase = true)) return false
    if (!hasHouseNumber(query)) return false
    return precision != AddressPrecision.HOUSE
}

/**
 * True when a slot write for [address] keeps its coordinates (D3.3).
 *
 * A house-number address from a source other than `EXACT` or `HOUSE` (a street, area or
 * unknown geocode match) is saved as address text only, so the navigator geocodes the full
 * address itself. A null [coordPrecision] is a write that names no source and keeps its
 * coordinates (the legacy behaviour).
 */
internal fun keepsSlotCoordinates(address: String?, coordPrecision: String?): Boolean {
    if (coordPrecision == null) return true
    if (!hasHouseNumber(address.orEmpty())) return true
    return normalizeCoordPrecision(coordPrecision) != null
}

/**
 * A standalone number token is a house number: a plain number, an optional single letter suffix
 * other than `e`/`E` (which keeps ordinals such as `2e`/`2E` out), a hyphenated or slashed
 * addition (`38-A`, `38/A`, `38/2`, `38/2a`), a range (`10-12`, `38-2`) or a letter suffix
 * followed by a range (`38a-2`). A terminal dot or semicolon ends the token; `5th`-style
 * ordinals and decimals such as `38.5` do not match.
 */
private val HOUSE_NUMBER = Regex(
    """(?:^|[\s,])\d+(?:[a-df-zA-DF-Z](?:[-/]\d+[A-Za-z]?)?|[-/](?:\d+[A-Za-z]?|[a-df-zA-DF-Z]\d*))?(?=\s|,|$|[.;](?=\s|$))""",
)

/**
 * A postcode is not a house number: the Dutch `1012 AB` form anywhere in the text and a bare
 * 4- or 5-digit postcode followed by a single word, usually a city name (`12345 Berlin`,
 * `1234 Köln`, `1012 Amsterdam`), at the start or after a street name
 * (`Kerkstraat, 1012 Amsterdam`). A number-first street address such as `1234 Main Street` or
 * `1600 Pennsylvania Avenue` is not a postcode and keeps its house number.
 */
private val POSTCODE = Regex(
    """\b\d{4}\s?[A-Za-z]{2}\b|(?:^|[\s,])\d{4,5}\s+\p{L}+(?=\s*(?:[,.;]|$))""",
)

/** How a route action reaches the navigator (Section 4.13). */
enum class RouteMode {
    /** Start a new route, replacing any active route. */
    START,

    /** Add the destination as a stop on the active route. */
    ADD_STOP,

    /** Show the destination on the map without guidance. */
    PREVIEW,
}

/** A resolved destination handed to the route launcher or the travel-time port. */
sealed interface RouteDestination {
    /** Human-readable destination label used in results and events. */
    val label: String

    /** Coordinates with their display [label]. */
    data class Coordinates(val lat: Double, val lon: Double, override val label: String) : RouteDestination

    /** Free text the navigator resolves itself; [label] is the display label for results. */
    data class Text(val query: String, override val label: String) : RouteDestination
}
