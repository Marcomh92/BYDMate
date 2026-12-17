@file:Suppress("TooManyFunctions") // one schema builder per tool family, aggregated by agentToolSchemas

package com.bydmate.app.agent

import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerWhere
import org.json.JSONArray
import org.json.JSONObject

internal val VEHICLE_DEVICES = listOf(
    "window", "sunroof", "sunshade", "climate", "seat", "steering", "light",
    "trunk", "locks", "drive_mode", "fridge", "spoiler", "wiper", "hud", "battery_preheat",
)

internal val AUTOMATION_TRIGGER_KINDS = listOf(
    "param", "place_enter", "place_exit", "time_of_day", "time_range",
    "service_start", "network_available", "voice", "button_press",
)

internal val AUTOMATION_ACTION_KINDS = listOf(
    "param", "delay", "media_volume", "notification", "call", "navigate", "url",
    "yandex_music", "sentry", "hotspot", "screen", "app_launch", "app_close", "media_key",
    "cluster_projection", "speak", "agent_query", "split_screen", "split_screen_close",
    "split_screen_toggle", "youtube", "go_home", "go_back",
)

/**
 * Static tool schemas for the voice agent. Byte-identical across turns and rule edits so
 * LLM prompt caching stays warm; total serialized size stays compact (<= 15 KB).
 *
 * @param braveWebSearch true when a Brave API key is configured: `web_search` then exposes the
 *   focused `/res/v1/llm/context` parameter subset; false keeps the minimal `{query}` schema.
 *   The caller picks one variant per session and freezes it.
 */
internal fun agentToolSchemas(
    includeAutomationTools: Boolean,
    braveWebSearch: Boolean = false,
): JSONArray = JSONArray().apply {
    addVehicleAndStatsSchemas()
    addControlSchemas()
    addMediaAndAppSchemas()
    addNavigationSchemas()
    addInfoSchemas(braveWebSearch)
    addAutomationSchemas(includeAutomationTools)
    addPlaceAndMemorySchemas(includeAutomationTools)
}

private fun JSONArray.addVehicleAndStatsSchemas() {
    val range = JSONObject()
        .put("period", prop("string", "day/week/month", listOf("day", "week", "month")))
        .put("from", prop("string", "YYYY-MM-DD"))
        .put("to", prop("string", "YYYY-MM-DD"))
    val tripProps = JSONObject()
        .put("mode", prop("string", "summary/recent/counters/tariffs", listOf("summary", "recent", "counters", "tariffs")))
        .put("limit", prop("integer", "1..5"))
        .put("period", prop("string", "day/week/month", listOf("day", "week", "month")))
        .put("from", prop("string", "YYYY-MM-DD"))
        .put("to", prop("string", "YYYY-MM-DD"))
    put(tool("get_vehicle_state", "Car state: SOC, charging (kW/V/I), range, climate, windows, doors, trunks, tyres, lights, GPS, Place. age_s>60 — stale.", JSONObject(), emptyList()))
    put(tool(
        "get_car_health",
        "Diagnostics (read-only): maintenance, dashboard faults, saved DTC scan, TPMS, battery isolation/calibration, motor temperatures, PM2.5.",
        JSONObject().put("section", prop("string", enum = listOf("all", "maintenance", "dtc", "tpms", "battery", "motors", "air"))),
        emptyList(),
    ))
    put(tool("query_trips", "Trips: period summary (summary), recent (recent), TRIP 1/2 (counters), tariffs (tariffs).", tripProps, emptyList()))
    put(tool("query_charges", "Charging statistics (AC/DC) for a period or from/to dates.", range, emptyList()))
    put(tool(
        "add_charge",
        "Record a charging session: soc_start+soc_end or kwh. Read the result.",
        JSONObject()
            .put("type", prop("string", "AC (default) / DC", listOf("AC", "DC")))
            .put("soc_start", prop("integer"))
            .put("soc_end", prop("integer"))
            .put("kwh", prop("number"))
            .put("tariff", prop("number"))
            .put("date", prop("string", "YYYY-MM-DD")),
        emptyList(),
    ))
    put(tool(
        "get_stats_summary",
        "Consumption and trip dynamics (current period vs previous) + local insight findings.",
        JSONObject().put("period", prop("string", "week=7d, month=30d", listOf("week", "month"))),
        emptyList(),
    ))
}

private fun JSONArray.addControlSchemas() {
    put(tool(
        "vehicle_control",
        "Car control. Windows: open/half/vent (no %). " +
            "window(all/front/rear/driver/passenger/rear_left/rear_right, open/close/half/vent); " +
            "sunroof/sunshade(open/close/half/vent/stop/comfort); " +
            "climate(on/off/set_temp 16..33/fan 1..7, target: mirror/defrost_front/recirc/wind_*/auto/flow); " +
            "seat(driver/passenger heat/vent 0..5; rear_left/rear_right heat 0..2); steering(heat 0..5/off); " +
            "light(ambient/drl/interior/hazard/rear_logo, on/off); trunk(rear/front, open/close); locks(lock/unlock); " +
            "drive_mode(eco/normal/sport/snow/sand/mud/mountain/rock/smart); fridge(cool -6..6/heat 35..50/off); " +
            "spoiler(up/down/auto); wiper(up/park); hud/battery_preheat(on/off).",
        JSONObject()
            .put("device", prop("string", enum = VEHICLE_DEVICES))
            .put("target", prop("string", "Zone/element"))
            .put("action", prop("string", "Action or mode"))
            .put("value", prop("integer", "Numeric value")),
        listOf("device", "action"),
    ))
    put(tool(
        "headunit_control",
        "Head unit: home, back, sentry (guard), hotspot (Wi-Fi), screen (display), cluster_projection (instrument cluster), set_theme (theme auto/dark/light).",
        JSONObject()
            .put("action", prop("string", enum = listOf("home", "back", "sentry", "hotspot", "screen", "cluster_projection", "set_theme")))
            .put("on", prop("boolean", "on/off"))
            .put("theme", prop("string", enum = listOf("auto", "dark", "light"))),
        listOf("action"),
    ))
    put(tool("media_volume", "Volume: a number, +N/-N, mute, unmute.", JSONObject().put("op", prop("string")), listOf("op")))
    put(tool(
        "media_control",
        "Media player: play, pause, next, previous, now_playing (what is playing now).",
        JSONObject().put("action", prop("string", enum = listOf("play", "pause", "next", "previous", "now_playing"))),
        listOf("action"),
    ))
}

private fun JSONArray.addMediaAndAppSchemas() {
    put(tool(
        "play_music",
        "Yandex Music: without query — My Wave; with query — track/artist.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        emptyList(),
    ))
    put(tool(
        "youtube",
        "YouTube: turn on or find a video.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        listOf("query"),
    ))
    put(tool("launch_app", "Launch an app by name (navigator, maps, music, camera, browser, YouTube, settings, files, ABRP, phone).", JSONObject().put("name", prop("string")), listOf("name")))
    put(tool(
        "split_screen",
        "Split 1/3+2/3: start (narrow_app+wide_app or empty=last pair), mirror, swap, change(side+app), exit.",
        JSONObject()
            .put("action", prop("string", enum = listOf("start", "mirror", "swap", "change", "exit")))
            .put("narrow_app", prop("string"))
            .put("wide_app", prop("string"))
            .put("side", prop("string", enum = listOf("left", "right")))
            .put("app", prop("string")),
        listOf("action"),
    ))
    put(tool("end_conversation", "Close the assistant ONLY on a direct request (\"turn off\", \"that's enough\"). Reply with a short goodbye.", JSONObject(), emptyList()))
}

private fun JSONArray.addNavigationSchemas() {
    val appProp = prop("string", "maps = Yandex Maps", listOf("navigator", "maps"))
    put(tool(
        "navigate_to",
        "Route (incl. Home/Work). enough=false or charge_note — warn and suggest find_chargers. Without a route — show_on_map.",
        JSONObject()
            .put("destination", prop("string"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("go", prop("boolean", "true=go"))
            .put("app", appProp),
        emptyList(),
    ))
    put(tool(
        "show_on_map",
        "Map without a route: mode=search (query) or mode=point (destination or lat/lon).",
        JSONObject()
            .put("mode", prop("string", enum = listOf("search", "point")))
            .put("query", prop("string"))
            .put("destination", prop("string"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("app", appProp),
        listOf("mode"),
    ))
    put(tool(
        "find_chargers",
        "Chargers (Belarus: BETA with live statuses, otherwise OSM). where=ahead (\"on the way\") or around; pick — navigate_to(lat,lon).",
        JSONObject()
            .put("city", prop("string"))
            .put("radius_km", prop("integer", "1..100"))
            .put("connector", prop("string", enum = ChargeConnector.entries.map { it.label }))
            .put("where", prop("string", enum = ChargerWhere.entries.map { it.code })),
        emptyList(),
    ))
    put(tool("range_to_destination", "Whether the charge is enough to reach the point (approx. ×1.25). reserve_km<20% — suggest charging.", JSONObject().put("destination", prop("string")), listOf("destination")))
}

private fun JSONArray.addInfoSchemas(braveWebSearch: Boolean) {
    put(tool("get_route_info", "Navigator guidance: manoeuvre, remaining, ETA, speed limit, SOC, energy_estimate.", JSONObject(), emptyList()))
    put(tool("get_weather", "Weather now and for 3 days. Without city — by GPS.", JSONObject().put("city", prop("string")), emptyList()))
    put(tool(
        "where_am_i",
        "Where the car is: nearest settlements (OSM) to their centre. Centres known: how close, not which place it is in. For \"where am I\"; do not look up coordinates via web_search.",
        JSONObject(), emptyList(),
    ))
    put(webSearchSchema(braveWebSearch))
    put(tool(
        "get_app_status",
        "BYDMate service status and (include_hu_load=true) head-unit load (CPU/RAM/t°/top-3). Read-only.",
        JSONObject().put("include_hu_load", prop("boolean")),
        emptyList(),
    ))
    put(tool(
        "search_app_help",
        "Offline help search and (include_changelog=true) BYDMate changelog.",
        JSONObject()
            .put("query", prop("string"))
            .put("include_changelog", prop("boolean")),
        listOf("query"),
    ))
    put(tool(
        "get_app_changelog",
        "What's new in BYDMate versions (offline). Without parameters — current/latest version.",
        JSONObject()
            .put("version", prop("string"))
            .put("count", prop("integer")),
        emptyList(),
    ))
}

/**
 * `web_search`: without a Brave key the legacy minimal schema stays `{query}`; with a key the
 * model gets the focused Brave grounding subset (Brave `/res/v1/llm/context`) returning relevant
 * search results with extracted page content. `count` and `maximum_number_of_tokens` defaults and
 * ranges mirror the executor/client.
 */
private fun webSearchSchema(braveWebSearch: Boolean): JSONObject =
    if (!braveWebSearch) {
        tool(
            "web_search",
            "Web search outside other tools.",
            JSONObject().put("query", prop("string")),
            listOf("query"),
        )
    } else {
        tool(
            "web_search",
            "Brave grounding web search: returns relevant search results with extracted page content " +
                "(title, url, page snippets). Raise maximum_number_of_tokens for deeper answers.",
            JSONObject()
                .put("query", prop("string"))
                .put("count", prop("integer", "results 1..50, default 4"))
                .put("maximum_number_of_tokens", prop("integer", "page content budget 1024..8192 tokens, default 4096"))
                .put("freshness", prop("string", "time filter: pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("string", "2-letter country code, e.g. US, or ALL"))
                .put("spellcheck", prop("boolean", "spellcheck the query")),
            listOf("query"),
        )
    }

private fun JSONArray.addAutomationSchemas(includeAutomationTools: Boolean) {
    if (includeAutomationTools) {
        put(tool("run_automation", "Run an automation by name.", JSONObject().put("name", prop("string", "Rule name")), listOf("name")))
    }
    put(tool("list_automations", "List of automations with triggers, actions, and last run.", JSONObject(), emptyList()))
    if (!includeAutomationTools) return
    put(tool(
        "set_automation_enabled",
        "Enable/disable an automation by name.",
        JSONObject().put("name", prop("string")).put("enabled", prop("boolean")),
        listOf("name", "enabled"),
    ))
    put(tool("get_automation_builder_guide", "Reference for param/operator/enum/actions/command_id for create_automation.", JSONObject(), emptyList()))
    put(tool(
        "create_automation",
        "Create a rule (1 trigger + actions). For exact param/operator/actions/command_id call get_automation_builder_guide.",
        JSONObject()
            .put("name", prop("string"))
            .put("trigger", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("kind", prop("string", enum = AUTOMATION_TRIGGER_KINDS))
                    .put("param", prop("string"))
                    .put("operator", prop("string"))
                    .put("value", JSONObject().put("anyOf", JSONArray(listOf(
                        prop("string"),
                        prop("string", enum = listOf("dawn", "day", "dusk", "night")),
                    ))))
                    .put("place_name", prop("string"))
                    .put("phrase", prop("string"))
                    .put("button", prop("integer"))
                    .put("weekdays", JSONObject().put("type", "array").put("items", prop("integer"))))
                .put("required", JSONArray(listOf("kind"))))
            .put("actions", JSONObject()
                .put("type", "array")
                .put("items", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("kind", prop("string")))
                    .put("required", JSONArray(listOf("kind")))))
            .put("cooldown_seconds", prop("integer"))
            .put("play_sound", prop("boolean")),
        listOf("name", "trigger", "actions"),
    ))
}

private fun JSONArray.addPlaceAndMemorySchemas(includeAutomationTools: Boolean) {
    put(tool("list_places", "List of Places (name, coordinates, radius).", JSONObject(), emptyList()))
    put(tool(
        "create_place",
        "Save a Place (without lat/lon — current GPS).",
        JSONObject()
            .put("name", prop("string", "up to 40 characters"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("radius_m", prop("integer", "20..500")),
        listOf("name"),
    ))
    if (!includeAutomationTools) return
    val slotEnum = DriverMemory.Slot.entries.map { it.key }
    put(tool(
        "remember_fact",
        "Remember a fact about the driver (slot for name/habits, replace_id for edits).",
        JSONObject()
            .put("fact", prop("string"))
            .put("slot", prop("string", "Pinned slot: " + slotEnum.joinToString(", "), enum = slotEnum))
            .put("replace_id", prop("string", "ID, e.g. f1")),
        listOf("fact"),
    ))
    put(tool(
        "forget_fact",
        "Forget a driver fact (id, slot, fact or all=true).",
        JSONObject()
            .put("id", prop("string"))
            .put("slot", prop("string", "Pinned slot: " + slotEnum.joinToString(", "), enum = slotEnum))
            .put("fact", prop("string"))
            .put("all", prop("boolean")),
        emptyList(),
    ))
}

private fun prop(type: String, desc: String? = null, enum: List<String>? = null): JSONObject = JSONObject().apply {
    put("type", type)
    if (enum != null) put("enum", JSONArray(enum))
    if (desc != null) put("description", desc)
}

private fun tool(
    name: String,
    description: String,
    properties: JSONObject,
    required: List<String>,
): JSONObject = JSONObject().apply {
    put("type", "function")
    put("function", JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            put("required", JSONArray(required))
        })
    })
}
