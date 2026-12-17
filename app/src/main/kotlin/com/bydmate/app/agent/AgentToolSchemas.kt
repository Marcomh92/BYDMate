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
 * LLM prompt caching stays warm; the legacy-only fixture stays within the <= 15 KB schema budget
 * (full live exposure with feature packs is measured separately; see `known_issues/BUG-008`).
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
        .put("period", prop("string", null, listOf("day", "week", "month")))
        .put("from", prop("string", "YYYY-MM-DD"))
        .put("to", prop("string", "YYYY-MM-DD"))
    val tripProps = JSONObject()
        .put("mode", prop("string", null, listOf("summary", "recent", "counters", "tariffs")))
        .put("limit", prop("integer", "1..5"))
        .put("period", prop("string", null, listOf("day", "week", "month")))
        .put("from", prop("string", "YYYY-MM-DD"))
        .put("to", prop("string", "YYYY-MM-DD"))
    put(tool(
        "get_vehicle_state",
        "Read car state for charge, range, climate, windows, doors, trunks, tyres, lights, GPS " +
            "or a saved Place; also SOC/charging (kW/V/I). age_s > 60 is stale.",
        JSONObject(),
        emptyList(),
    ))
    put(tool(
        "get_car_health",
        "Read-only diagnostics: maintenance, faults, saved DTC, TPMS, battery isolation/calibration, " +
            "motor temperatures, PM2.5. Cannot change/clear faults.",
        JSONObject().put("section", prop("string", enum = listOf("all", "maintenance", "dtc", "tpms", "battery", "motors", "air"))),
        emptyList(),
    ))
    put(tool(
        "query_trips",
        "Read trips: summary, recent (limit caps count), TRIP 1/2 counters, tariffs.",
        tripProps,
        emptyList(),
    ))
    put(tool(
        "query_charges",
        "Read AC/DC charging history, cost and energy for a period or date range.",
        range,
        emptyList(),
    ))
    put(tool(
        "add_charge",
        "Log a manual charge when asked: soc_start+soc_end or kwh (type default AC).",
        JSONObject()
            .put("type", prop("string", null, listOf("AC", "DC")))
            .put("soc_start", prop("integer"))
            .put("soc_end", prop("integer"))
            .put("kwh", prop("number"))
            .put("tariff", prop("number"))
            .put("date", prop("string", "YYYY-MM-DD")),
        emptyList(),
    ))
    put(tool(
        "get_stats_summary",
        "Read consumption/trip dynamics for week (7d) or month (30d): current vs previous plus " +
            "insights.",
        JSONObject().put("period", prop("string", null, listOf("week", "month"))),
        emptyList(),
    ))
}

private fun JSONArray.addControlSchemas() {
    put(tool(
        "vehicle_control",
        "Control car devices for explicit commands (not questions). " +
            "Windows: open/close/half/vent (target all/front/rear/driver/passenger/rear_left/rear_right; no %). " +
            "Sunroof/sunshade: open/close/half/vent/stop/comfort. " +
            "Climate: on/off/set_temp 16..33/fan 1..7, target mirror/defrost_front/recirc/wind_*/auto/flow. " +
            "Seat: driver/passenger heat/vent 0..5; rear_left/rear_right heat 0..2. " +
            "Steering: heat 0..5/off. Light: ambient/drl/interior/hazard/rear_logo on/off. " +
            "Trunk: rear/front open/close. Locks: lock/unlock. " +
            "Drive mode: eco/normal/sport/snow/sand/mud/mountain/rock/smart. " +
            "Fridge: cool -6..6/heat 35..50/off. Spoiler: up/down/auto. Wiper: up/park. " +
            "HUD/battery preheat: on/off.",
        JSONObject()
            .put("device", prop("string", "Device to control", VEHICLE_DEVICES))
            .put("action", prop("string", "Action or mode for the device"))
            .put("target", prop("string", "Zone or element"))
            .put("value", prop("integer", "Numeric value")),
        listOf("device", "action"),
    ))
    put(tool(
        "headunit_control",
        "Head unit: home, back, sentry (guard), hotspot (Wi-Fi), screen (display), " +
            "cluster_projection (cluster), set_theme (auto/dark/light).",
        JSONObject()
            .put("action", prop("string", enum = listOf("home", "back", "sentry", "hotspot", "screen", "cluster_projection", "set_theme")))
            .put("on", prop("boolean", "on/off"))
            .put("theme", prop("string", enum = listOf("auto", "dark", "light"))),
        listOf("action"),
    ))
    put(tool(
        "media_volume",
        "Control media volume: number=level, +N/-N=step, mute/unmute.",
        JSONObject().put("op", prop("string")),
        listOf("op"),
    ))
    put(tool(
        "media_control",
        "Control media player: play, pause, next, previous, now_playing.",
        JSONObject().put("action", prop("string", enum = listOf("play", "pause", "next", "previous", "now_playing"))),
        listOf("action"),
    ))
}

private fun JSONArray.addMediaAndAppSchemas() {
    put(tool(
        "play_music",
        "Play Yandex Music: no query starts My Wave; query finds/plays a track or artist.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        emptyList(),
    ))
    put(tool(
        "youtube",
        "Play/search YouTube (not web search): mode=search returns choices, play plays query.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        listOf("query"),
    ))
    put(tool(
        "launch_app",
        "Launch an app: navigator, maps, music, camera, browser, YouTube, settings, files, ABRP, phone.",
        JSONObject().put("name", prop("string")),
        listOf("name"),
    ))
    put(tool(
        "split_screen",
        "1/3+2/3 split screen: start (narrow_app+wide_app; empty repeats last), mirror, " +
            "swap, change (side+app), exit.",
        JSONObject()
            .put("action", prop("string", enum = listOf("start", "mirror", "swap", "change", "exit")))
            .put("narrow_app", prop("string"))
            .put("wide_app", prop("string"))
            .put("side", prop("string", enum = listOf("left", "right")))
            .put("app", prop("string")),
        listOf("action"),
    ))
    put(tool(
        "end_conversation",
        "Close assistant ONLY on explicit request ('turn off', 'that's enough'); reply with a short goodbye.",
        JSONObject(),
        emptyList(),
    ))
}

private fun JSONArray.addNavigationSchemas() {
    val appProp = prop("string", "maps = Yandex Maps", listOf("navigator", "maps"))
    put(tool(
        "navigate_to",
        "Start a destination route to a place, Home/Work, saved Place, address/geocode or lat/lon; " +
            "app=maps uses Yandex Maps. Replaces the active route, drops stops, and is tracked " +
            "for on-route search. If enough=false or charge_note warns, say so and suggest " +
            "chargers. Confirm only on ok=true + mode=route; mode=search or error means no " +
            "route started.",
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
        "Show a search or point without starting a route: mode=search (query) or mode=point " +
            "(destination or lat/lon); app=maps uses Yandex Maps.",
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
        "Find chargers near the car or ahead on active route (Belarus: BETA live; else OSM); " +
            "optional city, radius_km, connector. Not other POIs or place details. Stations " +
            "have lat/lon; name 1–3 with availability caveats. status_stale=true → stale, " +
            "never 'free now'; connector_known/status_known=false → unknown. On pick call " +
            "navigate_to(lat/lon): replaces route and drops stops.",
        JSONObject()
            .put("city", prop("string"))
            .put("radius_km", prop("integer", "1..100"))
            .put("connector", prop("string", enum = ChargeConnector.entries.map { it.label }))
            .put("where", prop("string", enum = ChargerWhere.entries.map { it.code })),
        emptyList(),
    ))
    put(tool(
        "range_to_destination",
        "Estimate if current charge reaches a destination (×1.25 margin); reserve below 20%: " +
            "tell the driver to charge.",
        JSONObject().put("destination", prop("string")),
        listOf("destination"),
    ))
}

private fun JSONArray.addInfoSchemas(braveWebSearch: Boolean) {
    put(tool(
        "get_route_info",
        "Use for the active route's energy estimate, speed limit and SOC (energy_estimate, " +
            "remaining distance/time, next manoeuvre), e.g. charge-to-route-end. For live " +
            "guidance/ETA use get_navigation_context; for navigator/route identity use " +
            "navigation_status.",
        JSONObject(),
        emptyList(),
    ))
    put(tool(
        "get_weather",
        "Read current weather and 3-day forecast; without city uses GPS. Weather only.",
        JSONObject().put("city", prop("string")),
        emptyList(),
    ))
    put(tool(
        "where_am_i",
        "Read where the car is relative to nearest settlements (OSM) and distance to centres — " +
            "not borders. Use for 'where am I?'; never use web_search for coordinates. Always " +
            "speak fix_note if present; an address result has no distances.",
        JSONObject(),
        emptyList(),
    ))
    put(webSearchSchema(braveWebSearch))
    put(tool(
        "get_app_status",
        "Read BYDMate service status; include_hu_load=true adds head-unit CPU/RAM/" +
            "temperature/top-3. Read-only.",
        JSONObject().put("include_hu_load", prop("boolean")),
        emptyList(),
    ))
    put(tool(
        "search_app_help",
        "Search offline BYDMate help; include_changelog=true adds changelog. Not general web.",
        JSONObject()
            .put("query", prop("string"))
            .put("include_changelog", prop("boolean")),
        listOf("query"),
    ))
    put(tool(
        "get_app_changelog",
        "Read offline changelog; no params returns latest; optional version and count.",
        JSONObject()
            .put("version", prop("string"))
            .put("count", prop("integer")),
        emptyList(),
    ))
}

/**
 * `web_search`: without a Brave key the minimal `{query}` schema stays; with a key the model gets
 * the focused Brave grounding subset (Brave `/res/v1/llm/context`). `count` and
 * `maximum_number_of_tokens` defaults/ranges mirror the executor/client.
 */
private fun webSearchSchema(braveWebSearch: Boolean): JSONObject =
    if (!braveWebSearch) {
        tool(
            "web_search",
            "General web search for facts, news and explanations; not for place lookups or " +
                "navigation. Returns results only.",
            JSONObject().put("query", prop("string")),
            listOf("query"),
        )
    } else {
        tool(
            "web_search",
            "Brave grounding search for facts, news and explanations: returns results with " +
                "extracted page content (title, url, snippets). Raise maximum_number_of_tokens " +
                "for deeper answers. Not for one named place (place_details when offered), " +
                "area/near-me search (brave_place_search), chargers (find_chargers) or " +
                "on-route places (find_on_route).",
            JSONObject()
                .put("query", prop("string"))
                .put("count", prop("integer", "1..50, default 4"))
                .put("maximum_number_of_tokens", prop("integer", "1024..8192, default 4096"))
                .put("freshness", prop("string", "pd|pw|pm|py or YYYY-MM-DDtoYYYY-MM-DD"))
                .put("country", prop("string", "2-letter code or ALL"))
                .put("spellcheck", prop("boolean", "spellcheck query")),
            listOf("query"),
        )
    }

private fun JSONArray.addAutomationSchemas(includeAutomationTools: Boolean) {
    if (includeAutomationTools) {
        put(tool(
            "run_automation",
            "Run an automation by name; check list_automations if unsure.",
            JSONObject().put("name", prop("string", "Rule name")),
            listOf("name"),
        ))
    }
    put(tool(
        "list_automations",
        "List automations with triggers, actions, last run. Resolve names before run/toggle.",
        JSONObject(),
        emptyList(),
    ))
    if (!includeAutomationTools) return
    put(tool(
        "set_automation_enabled",
        "Enable/disable an automation by name (enabled=true/false); resolve with " +
            "list_automations if unsure.",
        JSONObject().put("name", prop("string")).put("enabled", prop("boolean")),
        listOf("name", "enabled"),
    ))
    put(tool(
        "get_automation_builder_guide",
        "Read automation builder reference: valid parameters, operators, enums, actions, " +
            "command_ids. MUST call before creating triggers/actions.",
        JSONObject(),
        emptyList(),
    ))
    addCreateAutomationSchema()
}

private fun JSONArray.addCreateAutomationSchema() {
    put(tool(
        "create_automation",
        "Create an automation (one trigger + actions). MUST call get_automation_builder_guide " +
            "first and build only from its valid parameters, operators, enums, actions and " +
            "command_ids. Ask ONE clarifying question if trigger/threshold/action is missing or " +
            "ambiguous. For place_enter/place_exit verify list_places first (offer " +
            "create_place). Identical time_range start/end fires at that moment.",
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
    put(tool(
        "list_places",
        "List saved Places (name, coordinates, radius); verify a Place before place triggers.",
        JSONObject(),
        emptyList(),
    ))
    put(tool(
        "create_place",
        "Save a Place with name (max 40 chars); omit lat/lon for current GPS; optional " +
            "radius_m 20..500.",
        JSONObject()
            .put("name", prop("string", "max 40 chars"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("radius_m", prop("integer", "20..500")),
        listOf("name"),
    ))
    if (!includeAutomationTools) return
    val slotEnum = DriverMemory.Slot.entries.map { it.key }
    put(tool(
        "remember_fact",
        "Save/update a stable driver fact in the driver's words; never search/page text, " +
            "one-off commands or car state. Pinned preference: use slot, omit replace_id. Free " +
            "fact: replace_id from ABOUT THE DRIVER (e.g. f1), keeping id. slot wins; never " +
            "combine.",
        JSONObject()
            .put("fact", prop("string"))
            .put("slot", prop("string", "Pinned slot; updates by slot", enum = slotEnum))
            .put("replace_id", prop("string", "Free-fact id from ABOUT THE DRIVER, e.g. f1")),
        listOf("fact"),
    ))
    put(tool(
        "forget_fact",
        "Remove driver memory: pinned preference by slot, free fact by id (e.g. f1) or unique " +
            "substring fact, or all=true only on explicit request. Never invent facts.",
        JSONObject()
            .put("id", prop("string", "Free-fact id, e.g. f1"))
            .put("slot", prop("string", "Pinned slot", enum = slotEnum))
            .put("fact", prop("string", "Free-fact substring to remove"))
            .put("all", prop("boolean", "Forget all facts (explicit request only)")),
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
