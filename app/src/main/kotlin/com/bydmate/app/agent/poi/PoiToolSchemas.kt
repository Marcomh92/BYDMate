package com.bydmate.app.agent.poi

import org.json.JSONArray
import org.json.JSONObject

/**
 * `find_on_route` — the schema of the on-route place search.
 *
 * Kept terse (the whole tool block rides every request) and enumerated: the model must not invent a
 * category the backends cannot map. Detour is in kilometres because that is how a driver says it;
 * the default matches [PoiSearchRequest.DEFAULT_MAX_DETOUR_METERS].
 */
internal fun findOnRouteSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", "find_on_route")
            .put(
                "description",
                "Find places along the active app route and present a choice list (or " +
                    "spoken_only labels without a screen). Use for gas/food/coffee/parking/" +
                    "pharmacy/toilet/supermarket along the way; not for a specific place " +
                    "(place_details when offered), nearby area search or EV chargers " +
                    "(find_chargers). Requires a fresh active route: on no_route/" +
                    "not_enough_points/geocode_failed ask the destination or say the route " +
                    "could not be resolved — never guess the corridor. When an option is " +
                    "picked, call navigation_add_stop with the returned label/address; report " +
                    "unsupported honestly.",
            )
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "kind",
                                JSONObject()
                                    .put("type", "string")
                                    .put(
                                        "enum",
                                        JSONArray(
                                            PoiKind.entries.map { it.name.lowercase() },
                                        ),
                                    )
                                    .put("description", "Place type; use find_chargers for EV charging"),
                            )
                            .put(
                                "max_detour_km",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "Maximum detour in km, default 4"),
                            ),
                    )
                    .put("required", JSONArray().put("kind")),
            ),
    )
