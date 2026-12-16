package com.bydmate.app.agent.nav

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Navigation control tools: start, add a stop, stop, and report what the app launched.
 *
 * Every result carries the provider that was actually used and a Russian sentence the model can
 * speak. Raw machine tags (`reason`, `manual_reason`) ride alongside for UI feedback localization;
 * `message` and `manual` stay mapped through [messageFor] because the model otherwise repeats
 * English identifiers to the driver, or worse, announces a route that never started. A failed or
 * unsupported outcome is always `ok=false` — there is no path that reports success without a launch.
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
        if (!provider.capabilities.canAddStop) return unsupported(provider.id, NO_WAYPOINTS_SUPPORT)
        if (route.providerId != provider.id) return providerChanged(provider.id)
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
        return format(provider.id, provider.execute(NavigationCommand.Clear))
    }

    private fun status(): String {
        val provider = resolver.resolve()
        val route = state.current()
        return JSONObject().apply {
            put("ok", true)
            put("provider", provider.id)
            put("can_start", provider.capabilities.canStart)
            put("can_add_stop", provider.capabilities.canAddStop)
            if (route == null) {
                put("active_route", false)
            } else {
                put("destination", route.destination.take(MAX_TEXT))
                put("stops", JSONArray(route.waypoints.map { it.take(MAX_TEXT) }))
                put("age_min", ((nowMs() - route.startedAtMs) / 60_000L).coerceAtLeast(0L))
            }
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
                .toString()

            is NavigationResult.Failed -> json
                .put("ok", false)
                .put("status", "failed")
                .put("reason", result.reason)
                .put("message", messageFor(result.reason))
                .toString()
        }
    }

    /** Provider tags are stable identifiers; the driver hears the sentence. */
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
        .toString()

    private fun providerChanged(providerId: String): String = JSONObject()
        .put("ok", false)
        .put("status", "provider_changed")
        .put("provider", providerId)
        .put("reason", "provider_changed")
        .put("message", PROVIDER_CHANGED)
        .toString()

    private fun nowMs(): Long = System.currentTimeMillis()

    private companion object {
        /** Stable provider tags → the sentence the driver hears. */
        val MESSAGES = mapOf(
            "guidance_started" to "Навигация запущена.",
            "guidance_started_with_stops" to "Навигация запущена, остановки в маршруте.",
            "route_reissued_guidance_restarted" to
                "Маршрут перестроен с новой остановкой, навигация перезапущена.",
            "stops_dropped_add_them_in_maps" to "Оставшиеся остановки добавьте в Google Maps вручную.",
            "google_maps_has_no_clear_intent" to
                "Этот навигатор не останавливает навигацию по команде — нажмите «Стоп» в нём.",
            "navigator_has_no_clear_intent" to
                "Этот навигатор не останавливает навигацию по команде — нажмите «Стоп» в нём.",
            "search_only_not_started" to "Открыт поиск в навигаторе, маршрут не запущен.",
            "tap_the_start_button" to "Нажмите кнопку «Поехали» в навигаторе.",
            "navigator_has_no_waypoints" to "Этот навигатор не поддерживает остановки в маршруте.",
            "no_waypoints_support" to "Этот навигатор не поддерживает остановки в маршруте.",
            "google_maps_not_installed" to "Навигатор не установлен.",
            "google_maps_launch_failed" to "Не удалось открыть Google Maps.",
            "navigator_not_installed" to "Навигатор не установлен.",
            "route_url_too_long" to "Слишком длинный маршрут для ссылки.",
        )
        const val WAYPOINTS_DROPPED = "Часть остановок не поместилась в ссылку и не добавлена."

        const val TOOL_START = "navigation_start"
        const val TOOL_ADD_STOP = "navigation_add_stop"
        const val TOOL_CLEAR = "navigation_clear"
        const val TOOL_STATUS = "navigation_status"

        /** Kept below the provider's own 9-waypoint ceiling to bound the prompt and the URL. */
        const val MAX_STOPS = 5
        const val MAX_TEXT = 64

        const val NO_WAYPOINTS_SUPPORT = "no_waypoints_support"
        const val MISSING_DESTINATION =
            """{"ok":false,"status":"missing_destination","reason":"missing_destination","message":"Не указано место."}"""
        const val NO_ROUTE =
            """{"ok":false,"status":"no_active_route","reason":"no_active_route","message":"Маршрут не запущен — сначала назови конечную точку."}"""
        const val TOO_MANY_STOPS =
            """{"ok":false,"status":"too_many_stops","reason":"too_many_stops","message":"Больше 5 остановок не добавлю."}"""
        const val PROVIDER_CHANGED =
            "Навигатор сменился после запуска маршрута — перезапусти маршрут, чтобы добавить остановку."
        const val STATUS_NOTE = "Живые подсказки — в контексте поездки, здесь только запущенный маршрут."
    }
}
