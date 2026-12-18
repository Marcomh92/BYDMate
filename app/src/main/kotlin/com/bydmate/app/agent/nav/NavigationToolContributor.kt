package com.bydmate.app.agent.nav

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Navigation control tools: start, add a stop, stop, and report what the app launched.
 *
 * Every result carries the provider that was actually used and English model-facing sentences in
 * `message`/`manual`. Raw machine tags (`reason`, `manual_reason`) ride alongside for localized
 * UI feedback through `CardActionFeedback`; `message` and `manual` are mapped through [messageFor]
 * so the model reads a readable sentence instead of a raw identifier, and never announces a route
 * that did not start. A failed or unsupported outcome is always `ok=false` — there is no path
 * that reports success without a launch.
 */
@Singleton
@Suppress("TooManyFunctions") // one tool family: four tools, their parsers and their result shapes
class NavigationToolContributor @Inject constructor(
    private val resolver: NavigationProviderResolver,
    private val state: NavigationStateStore,
) : AgentToolContributor {

    override val key: String = "navigation"

    override fun schemas(): List<JSONObject> = listOf(
        navigationStartSchema(),
        navigationAddStopSchema(),
        navigationClearSchema(),
        navigationStatusSchema(),
    )

    override fun supports(name: String): Boolean =
        name == TOOL_START || name == TOOL_ADD_STOP || name == TOOL_CLEAR || name == TOOL_STATUS

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_START -> start(args)
        TOOL_ADD_STOP -> addStop(args)
        TOOL_CLEAR -> clear()
        TOOL_STATUS -> status()
        else -> null
    }

    private suspend fun start(args: JSONObject): String {
        val destination = args.optString("destination").trim()
        if (destination.isEmpty()) return MISSING_DESTINATION
        val waypoints = parseWaypoints(args.optJSONArray("waypoints"))
        val provider = resolver.resolve()
        if (waypoints.isNotEmpty() && !provider.capabilities.canAddStop) {
            return unsupported(provider.id, NO_WAYPOINTS_SUPPORT)
        }
        val result = provider.execute(NavigationCommand.Start(destination, waypoints))
        return format(provider.id, result)
    }

    /**
     * Adds a stop to the route this app started. The destination and existing stops come from
     * [NavigationStateStore], never from the model: Maps exposes no read-back API, so a model-invented
     * route would silently replace the driver's real one.
     */
    private suspend fun addStop(args: JSONObject): String {
        val stop = args.optString("destination").trim()
        if (stop.isEmpty()) return MISSING_DESTINATION
        val route = state.current() ?: return NO_ROUTE
        if (nowMs() - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS) return NO_ROUTE
        val provider = resolver.resolve()
        if (route.providerId != provider.id) return providerChanged(provider.id)
        if (!provider.capabilities.canAddStop) return unsupported(provider.id, NO_WAYPOINTS_SUPPORT)
        if (route.waypoints.size >= MAX_STOPS) return TOO_MANY_STOPS
        val result = provider.execute(
            NavigationCommand.AddStop(
                origin = null,
                destination = route.destination,
                waypoints = route.waypoints + stop,
            ),
        )
        return format(provider.id, result)
    }

    private suspend fun clear(): String {
        val provider = resolver.resolve()
        val result = provider.execute(NavigationCommand.Clear)
        if (result is NavigationResult.Ok) state.clear()
        return format(provider.id, result)
    }

    private fun status(): String {
        val provider = resolver.resolve()
        val now = nowMs()
        val snapshot = NavGuidanceHub.snapshot(now)
        val facts = snapshot.routeFacts
        val hubFamily = NavGuidanceHub.activeFamily()
        val route = state.current()?.takeIf {
            now - it.startedAtMs <= NavigationStateStore.MAX_ROUTE_AGE_MS &&
                it.destination.isNotBlank() &&
                (hubFamily == null || hubFamily == it.guidanceFamily())
        }
        return JSONObject().apply {
            put("ok", true)
            put("provider", provider.id)
            put("can_start", provider.capabilities.canStart)
            put("can_add_stop", provider.capabilities.canAddStop)
            if (route == null) {
                put("active_route", false)
            } else {
                put("stops", JSONArray(route.waypoints.map { it.take(MAX_TEXT) }))
                put("age_min", ((now - route.startedAtMs) / 60_000L).coerceAtLeast(0L))
            }
            val destination = route?.destination?.takeIf { it.isNotBlank() }
                ?: facts.destination.takeIf { it.isNotBlank() }
            destination?.let { put("destination", it.take(MAX_TEXT)) }
            val destinationKnown = destination != null
            put("guidance_active", snapshot.active)
            put("destination_known", destinationKnown)
            val hasLiveRoute = snapshot.active || facts.hasData || route != null
            if (!destinationKnown && hasLiveRoute) {
                put("hint", NavRouteFacts.DESTINATION_UNKNOWN_HINT)
            }
            RouteFactsJson.put(this, facts, now)
            put("note", STATUS_NOTE)
        }.toString()
    }

    private fun parseWaypoints(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length())
            .map { array.optString(it).trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_STOPS)
    }

    private fun format(providerId: String, result: NavigationResult): String {
        val json = JSONObject().put("provider", providerId)
        return when (result) {
            is NavigationResult.Ok -> json
                .put("ok", true)
                .put("status", "started")
                .put("reason", result.detail)
                .put("message", messageFor(result.detail))
                .toString()

            is NavigationResult.Degraded -> json
                .put("ok", true)
                .put("status", "degraded")
                .put("reason", result.reason)
                .put("manual_reason", result.manualHint)
                .put("message", messageFor(result.reason))
                .put("manual", messageFor(result.manualHint))
                .toString()

            is NavigationResult.Unsupported -> json
                .put("ok", false)
                .put("status", "unsupported")
                .put("reason", result.reason)
                .put("message", messageFor(result.reason))
                .put("hint", ToolResultContract.hintForStatus("unsupported"))
                .toString()

            is NavigationResult.Failed -> json
                .put("ok", false)
                .put("status", "failed")
                .put("reason", result.reason)
                .put("message", messageFor(result.reason))
                .put("hint", ToolResultContract.hintForStatus("failed"))
                .toString()
        }
    }

    /** Provider tags are stable identifiers; the model reads the English model-facing sentence. */
    private fun messageFor(tag: String): String = when {
        tag.startsWith("waypoints_dropped_") -> WAYPOINTS_DROPPED
        else -> MESSAGES[tag] ?: tag
    }

    private fun unsupported(providerId: String, reason: String): String = JSONObject()
        .put("ok", false)
        .put("status", "unsupported")
        .put("provider", providerId)
        .put("reason", reason)
        .put("message", messageFor(reason))
        .put("hint", ToolResultContract.hintForStatus("unsupported"))
        .toString()

    private fun providerChanged(providerId: String): String = JSONObject()
        .put("ok", false)
        .put("status", "provider_changed")
        .put("provider", providerId)
        .put("reason", "provider_changed")
        .put("message", PROVIDER_CHANGED)
        .put("hint", ToolResultContract.hintForStatus("provider_changed"))
        .toString()

    private fun nowMs(): Long = System.currentTimeMillis()

    private companion object {
        /** Stable provider tags → the English model-facing sentence. */
        val MESSAGES = mapOf(
            "guidance_started" to "Navigation started.",
            "guidance_started_with_stops" to "Navigation started, stops are on the route.",
            "route_reissued_guidance_restarted" to
                "Route rebuilt with the new stop; navigation restarted.",
            "stops_dropped_add_them_in_maps" to "Add the remaining stops manually in Google Maps.",
            "google_maps_has_no_clear_intent" to
                "This navigator cannot stop navigation by command — tap Stop in it.",
            "navigator_has_no_clear_intent" to
                "This navigator cannot stop navigation by command — tap Stop in it.",
            "search_only_not_started" to "Search opened in the navigator; no route started.",
            "tap_the_start_button" to "Tap the \"Go\" button in the navigator.",
            "navigator_has_no_waypoints" to "This navigator does not support stops on the route.",
            "no_waypoints_support" to "This navigator does not support stops on the route.",
            "google_maps_not_installed" to "Navigator is not installed.",
            "google_maps_launch_failed" to "Could not open Google Maps.",
            "navigator_not_installed" to "Navigator is not installed.",
            "route_url_too_long" to "Route link is too long.",
        )
        const val WAYPOINTS_DROPPED = "Some stops did not fit in the link and were not added."

        const val TOOL_START = "navigation_start"
        const val TOOL_ADD_STOP = "navigation_add_stop"
        const val TOOL_CLEAR = "navigation_clear"
        const val TOOL_STATUS = "navigation_status"

        /** Kept below the provider's own 9-waypoint ceiling to bound the prompt and the URL. */
        const val MAX_STOPS = 5
        const val MAX_TEXT = 64

        const val NO_WAYPOINTS_SUPPORT = "no_waypoints_support"
        val MISSING_DESTINATION = navFailure(
            "missing_destination",
            "missing_destination",
            "Destination not specified.",
        )
        val NO_ROUTE = navFailure(
            "no_active_route",
            "no_active_route",
            "Route not started — name the final destination first.",
        )
        val TOO_MANY_STOPS = navFailure(
            "too_many_stops",
            "too_many_stops",
            "I can add at most 5 stops.",
        )
        const val PROVIDER_CHANGED =
            "The navigator changed after the route started — restart the route to add a stop."
        const val STATUS_NOTE =
            "Launched route fields are included; live guidance and route facts are shown when available."

        private fun navFailure(status: String, reason: String, message: String): String = JSONObject()
            .put("ok", false)
            .put("status", status)
            .put("reason", reason)
            .put("message", message)
            .put("hint", ToolResultContract.hintForStatus(status))
            .toString()
    }
}
