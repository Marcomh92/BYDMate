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
                "Finds places of the given type along the route and shows a list to choose from. " +
                    "Call when the driver asks for \"a gas station/coffee/parking along the way\". " +
                    "Requires an active route; if it returns no_route, ask the driver for the " +
                    "destination instead of guessing.",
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
                                    .put("description", "Place type"),
                            )
                            .put(
                                "max_detour_km",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "Maximum detour in kilometres, default 4"),
                            ),
                    )
                    .put("required", JSONArray().put("kind")),
            ),
    )
