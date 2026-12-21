package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor

/**
 * Precision of a [RouteAnchor] whose point is explicit rather than inferred from an address
 * match (D3.5).
 *
 * Explicit coordinates — a live fix, a map pick, an already-resolved `RouteDestination`
 * coordinates value, or a parsed `lat,lon` text — locate the destination as precisely as a
 * house-level geocode match, so they carry this precision instead of the
 * [AddressPrecision.UNKNOWN] default. Only real geocode results keep the backend precision
 * (`GeocodeChain`), which may be [AddressPrecision.AREA] or [AddressPrecision.UNKNOWN].
 */
internal val RESOLVED_COORD_PRECISION: AddressPrecision = AddressPrecision.HOUSE

/**
 * True when [this] anchor is precise enough to arm the tracked destination's coordinates and
 * the 80 m arrival gate: a house- or street-level point (D3.5).
 *
 * A region-level re-geocode ([AddressPrecision.AREA] or [AddressPrecision.UNKNOWN]) is rejected
 * so a town-centre point never drives arrival detection.
 */
internal fun RouteAnchor.isPreciseAnchor(): Boolean =
    precision == AddressPrecision.HOUSE || precision == AddressPrecision.STREET

/**
 * True when [this] route target carries a house- or street-level point (D3.5): leg adoption and
 * route-level destination coordinates require both the precision and the coordinates, so a
 * target with precision but no point (or a point without precision) neither advances a leg nor
 * contributes arrival-gate coordinates.
 */
internal fun NavigationStateStore.RouteTarget.isPreciseTarget(): Boolean =
    (precision == AddressPrecision.HOUSE || precision == AddressPrecision.STREET) &&
        lat != null && lon != null
