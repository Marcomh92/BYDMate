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
                "Находит места заданного типа по пути и показывает список на выбор. " +
                    "Вызывай, когда водитель просит «заправку/кофе/парковку по дороге».",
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
                                    .put("description", "Тип места"),
                            )
                            .put(
                                "max_detour_km",
                                JSONObject()
                                    .put("type", "number")
                                    .put("description", "Максимальный крюк в километрах, по умолчанию 4"),
                            ),
                    )
                    .put("required", JSONArray().put("kind")),
            ),
    )
