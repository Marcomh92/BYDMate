package com.bydmate.app.agent

import org.json.JSONObject

/**
 * Additive model-facing result contract shared by core and feature tools.
 *
 * Validation errors keep their existing `error` literal and gain a corrective English `hint`;
 * runtime failures (`ok=false`) gain the same `hint` when a contributor omitted it. Existing keys,
 * status codes and error literals are never renamed, and results that already carry a non-blank
 * hint are returned byte-for-byte unchanged.
 */
internal object ToolResultContract {

    const val GENERIC_ERROR_HINT =
        "The call returned an error — read the message, do not claim success; adjust the request or tell the driver."
    const val FAILURE_HINT =
        "The action did not complete — do not claim it succeeded; explain the failure or try an available alternative."

    /** Builds a validation/error JSON object with the original [error] text plus a corrective [hint]. A blank [hint] falls back to [GENERIC_ERROR_HINT]. */
    fun error(error: String, hint: String = hintForError(error)): String = JSONObject()
        .put("error", error)
        .put("hint", hint.takeIf { it.isNotBlank() } ?: GENERIC_ERROR_HINT)
        .toString()

    /**
     * Returns [result] unchanged unless it is a JSON object with a missing/blank `hint` and either
     * a top-level `error` or `ok=false`; then returns a copy with a corrective English `hint`
     * appended.
     */
    fun ensureHint(result: String): String {
        if (!result.trimStart().startsWith("{")) return result
        val json = runCatching { JSONObject(result) }.getOrNull() ?: return result
        if (json.stringOrNull("hint")?.isNotBlank() == true) return result
        val error = json.stringOrNull("error").orEmpty()
        val hint = when {
            error.isNotBlank() -> hintForError(error)
            json.has("ok") && !json.optBoolean("ok", true) ->
                hintForStatus(json.stringOrNull("status").orEmpty())
            else -> return result
        }
        json.put("hint", hint)
        return json.toString()
    }

    private const val NO_ACTIVE_ROUTE_HINT =
        "No active route is available — ask for the destination and start a route first."
    private const val MISSING_INPUT_HINT =
        "Ask the driver for the missing input, then call the tool again."
    private const val VEHICLE_DATA_HINT =
        "No fresh vehicle data is available — tell the driver the car data is unavailable and do not claim current state."
    private const val NOT_FOUND_HINT =
        "No matching result was found — ask the driver to clarify or try another search."
    private const val UNSUPPORTED_HINT =
        "That action is not supported here — use a supported alternative or tell the driver."
    private const val FORMAT_HINT =
        "Use the required format and allowed values documented for this tool, then call again."
    private const val FAILED_HINT =
        "The request failed — do not claim success; tell the driver or try an available alternative."
    private const val LOCATION_MISSING_HINT =
        "A location is missing — provide a city or make sure GPS is available, then call again."
    private const val MISSING_VALUE_HINT =
        "Provide the missing value named in the error, then call the tool again."

    private val STATUS_HINTS: Map<String, String> = mapOf(
        "expired" to
            "The pending interaction expired — ask the driver to start again; do not claim the action succeeded.",
        "no_active_route" to NO_ACTIVE_ROUTE_HINT,
        "no_route" to NO_ACTIVE_ROUTE_HINT,
        "missing_destination" to MISSING_INPUT_HINT,
        "missing_query" to MISSING_INPUT_HINT,
        "no_vehicle_data" to VEHICLE_DATA_HINT,
        "permission_denied" to
            "Permission was denied — tell the driver what access is needed before retrying.",
        "not_found" to NOT_FOUND_HINT,
        "no_number" to
            "No verified phone number is available — tell the driver there is no number to call.",
        "no_phone" to
            "No verified phone number is available — tell the driver there is no number to call.",
        "no_address" to
            "No saved address for this contact — tell the driver; never invent an address.",
        "invalid_phone_index" to
            "Use a valid 1-based stored phone index for this contact, or ask which number to call.",
        "not_a_contact" to
            "Use only a number returned for this contact; never invent or dial an unverified number.",
        "already_consumed" to
            "That pending confirmation was already used or cancelled — do not repeat it; start a new request if needed.",
        "unknown_kind" to
            "The place type is unknown — use one of the tool's allowed kind values or ask the driver.",
        "geocode_failed" to
            "The destination could not be geocoded — ask for a clearer address or place name; do not guess coordinates.",
        "not_enough_points" to
            "There are not enough points for an on-route search — ask for the destination or say the route cannot be searched.",
        "nothing_on_route" to
            "No matching places were found along the route — tell the driver; do not invent places.",
        "unreachable" to
            "No drivable route was found to the places along this route — tell the driver there is no drivable route; do not invent places or a detour.",
        "too_many_stops" to
            "At most 5 stops are supported — ask which stop to keep or start a new route.",
        "provider_changed" to
            "The navigator changed after the route started — ask whether to start a new route with the current navigator.",
        "unsupported" to UNSUPPORTED_HINT,
        "no_waypoints_support" to UNSUPPORTED_HINT,
        "cancelled" to FAILURE_HINT,
        "failed" to FAILURE_HINT,
        "call_failed" to FAILURE_HINT,
        "search_failed" to FAILURE_HINT,
        "timeout" to FAILURE_HINT,
    )

    private val ERROR_HINT_RULES: List<Pair<String, String>> = listOf(
        "no vehicle data" to VEHICLE_DATA_HINT,
        "no range data" to VEHICLE_DATA_HINT,
        "internal error" to
            "The tool hit an internal error — do not claim success; tell the driver or try another available approach.",
        "not found" to NOT_FOUND_HINT,
        "not enough data" to
            "Not enough recorded data for this request — tell the driver what is missing; do not invent values.",
        "speed unknown" to
            "Vehicle speed is unknown — do not retry; tell the driver the action was refused.",
        "no GPS" to LOCATION_MISSING_HINT,
        "city specified" to LOCATION_MISSING_HINT,
        "unavailable" to
            "The requested service or tool is unavailable — use another available approach or tell the driver it cannot be done.",
        "specified" to MISSING_VALUE_HINT,
        "missing" to MISSING_VALUE_HINT,
        "invalid" to FORMAT_HINT,
        "unknown" to FORMAT_HINT,
        "at most" to FORMAT_HINT,
        "must " to FORMAT_HINT,
        "failed" to FAILED_HINT,
        "could not" to FAILED_HINT,
    )

    /** Maps an existing English error literal to a concise corrective next step. */
    fun hintForError(error: String): String {
        for ((marker, hint) in ERROR_HINT_RULES) {
            if (error.contains(marker, ignoreCase = true)) return hint
        }
        return GENERIC_ERROR_HINT
    }

    /** Maps a runtime failure status to a concise corrective next step. */
    fun hintForStatus(status: String): String = STATUS_HINTS[status] ?: FAILURE_HINT

    private fun JSONObject.stringOrNull(name: String): String? =
        if (isNull(name)) null else opt(name) as? String
}
