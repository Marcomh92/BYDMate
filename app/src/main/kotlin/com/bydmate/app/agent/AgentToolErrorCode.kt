package com.bydmate.app.agent

import org.json.JSONObject

/**
 * Fixed code of a tool's error for the trace. The error texts are English and model-facing, and
 * some quote a name the driver said, so the text itself never goes into the trace: the first rule
 * whose fragment it contains names it, [OTHER] when none does.
 *
 * Legacy Russian fragments stay so older stored results and the existing trace tests keep
 * classifying; current tool-result hints and errors are English.
 */
internal object AgentToolErrorCode {

    const val OTHER = "other"

    // Most specific first: "charger search service unavailable" must not read as
    // "search unavailable", and English plus legacy Russian aliases share one ordered list.
    private val RULES = listOf(
        "no vehicle data" to "no_vehicle_data",
        "нет данных с машины" to "no_vehicle_data",
        "unknown tool" to "unknown_tool",
        "неизвестный инструмент" to "unknown_tool",
        "launched by automation" to "not_in_automation",
        "запущенной автоматизацией" to "not_in_automation",
        "internal error" to "internal",
        "внутренняя ошибка" to "internal",
        "maps service unavailable" to "maps_unavailable",
        "сервис карт недоступен" to "maps_unavailable",
        "settlement search unavailable" to "settlements_unavailable",
        "поиск населённых пунктов недоступен" to "settlements_unavailable",
        "charger search service unavailable" to "chargers_unavailable",
        "сервис поиска зарядок недоступен" to "chargers_unavailable",
        "search unavailable" to "search_unavailable",
        "поиск недоступен" to "search_unavailable",
        "weather unavailable" to "weather_unavailable",
        "погода недоступна" to "weather_unavailable",
        "city not found" to "city_not_found",
        "город не найден" to "city_not_found",
        "no GPS" to "no_gps",
        "no car GPS" to "no_gps",
        "нет GPS" to "no_gps",
        "did not find such a place" to "place_not_found",
        "did not find place" to "place_not_found",
        "place not found" to "place_not_found",
        "не нашёл такую точку" to "place_not_found",
        "speed unknown" to "speed_unknown",
        "скорость неизвестна" to "speed_unknown",
        "only when parked" to "park_required",
        "только на паркинге" to "park_required",
        "partially failed" to "partial",
        "часть действий не выполнилась" to "partial",
        "automation not found" to "automation_not_found",
        "автоматизация не найдена" to "automation_not_found",
        "confirmation on screen" to "needs_confirmation",
        "подтверждение на экране" to "needs_confirmation",
        "no access" to "no_permission",
        "no permission" to "no_permission",
        "permission" to "no_permission",
        "нет доступа" to "no_permission",
        "navigator" to "navigator",
        "Навигатор" to "navigator",
        "split is not running" to "split_not_running",
        "сплит не запущен" to "split_not_running",
        "split screen" to "split_unavailable",
        "разделение экрана" to "split_unavailable",
        "not enough" to "not_enough_data",
        "range data" to "not_enough_data",
        "data incomplete" to "not_enough_data",
        "данных" to "not_enough_data",
        "speed limit" to "speed_limit",
        "forbidden command" to "forbidden",
        "blocked by current vehicle state" to "state_blocked",
        "cannot turn off the screen while moving" to "moving_blocked",
        "car service unavailable" to "helper_unreachable",
        "action was not confirmed" to "not_confirmed",
        "car does not support this action" to "not_equipped",
        "value out of range" to "out_of_range",
        "action not supported" to "not_supported",
        "already exists" to "exists",
        "уже существует" to "exists",
        "limit" to "limit",
        "достигнут предел" to "limit",
        "invalid" to "bad_args",
        "некорректн" to "bad_args",
        "not specified" to "missing_args",
        "не указан" to "missing_args",
        "specify" to "missing_args",
        "укажи" to "missing_args",
        "нужны обе" to "missing_args",
        "нужен либо" to "missing_args",
        "unknown" to "unknown_value",
        "неизвестн" to "unknown_value",
        "failed" to "failed",
        "could not" to "failed",
        "не удалось" to "failed",
        "не получилось" to "failed",
        "не выполнено" to "failed",
    )

    /**
     * The code of [result]'s `error`: an explicit non-blank JSON `code` wins, otherwise the
     * first matching text rule names it ([OTHER] when none does); null when the tool did not fail.
     */
    fun of(result: String): String? {
        val json = runCatching { JSONObject(result) }.getOrNull() ?: return null
        val error = json.optString("error")
        if (error.isEmpty()) return null
        val code = json.optString("code")
        if (code.isNotEmpty() && code != OTHER) return code
        return RULES.firstOrNull { (fragment, _) -> error.contains(fragment, ignoreCase = true) }?.second ?: OTHER
    }
}
