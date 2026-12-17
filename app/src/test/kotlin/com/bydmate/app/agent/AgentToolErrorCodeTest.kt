package com.bydmate.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * U1 contract for [AgentToolErrorCode]: every English model-facing error literal maps to its
 * documented bucket, broad fragments never win over specific ones, and an explicit JSON `code`
 * beats text matching (`"other"` is ignored). Legacy Russian literals keep classifying.
 */
class AgentToolErrorCodeTest {

    private fun codeOf(error: String): String? = AgentToolErrorCode.of("""{"error":"$error"}""")

    @Test fun `non-error and non-json input classify to null`() {
        assertNull(AgentToolErrorCode.of("""{"ok":true}"""))
        assertNull(AgentToolErrorCode.of("not json"))
        assertNull(AgentToolErrorCode.of("""{"error":""}"""))
        assertNull(AgentToolErrorCode.of("""{"status":"awaiting_selection"}"""))
    }

    @Test fun `refusal and safety literals map to their specific buckets`() {
        assertEquals("speed_limit", codeOf("blocked by speed limit"))
        assertEquals("speed_limit", codeOf("blocked by drive mode speed limit"))
        assertEquals("forbidden", codeOf("forbidden command"))
        assertEquals("state_blocked", codeOf("blocked by current vehicle state"))
        assertEquals("moving_blocked", codeOf("cannot turn off the screen while moving"))
        assertEquals("helper_unreachable", codeOf("car service unavailable"))
        assertEquals("not_confirmed", codeOf("action was not confirmed"))
        assertEquals("not_equipped", codeOf("car does not support this action"))
        assertEquals("out_of_range", codeOf("value out of range"))
        assertEquals("not_supported", codeOf("action not supported"))
    }

    @Test fun `service and data literals map to their buckets`() {
        assertEquals("internal", codeOf("internal error"))
        assertEquals("no_vehicle_data", codeOf("no vehicle data"))
        assertEquals("weather_unavailable", codeOf("weather unavailable"))
        assertEquals("city_not_found", codeOf("city not found"))
        assertEquals("no_gps", codeOf("no GPS and no city specified"))
        assertEquals("maps_unavailable", codeOf("maps service unavailable, cannot determine where we are"))
        assertEquals("search_unavailable", codeOf("search unavailable"))
        assertEquals("unknown_tool", codeOf("unknown tool nope"))
        assertEquals("unknown_value", codeOf("unknown car health section: warp"))
        assertEquals("limit", codeOf("limit of 50 places reached"))
        assertEquals("failed", codeOf("action failed"))
        assertEquals("speed_unknown", codeOf("speed unknown"))
        assertEquals("park_required", codeOf("only when parked"))
        assertEquals("split_not_running", codeOf("split is not running"))
        assertEquals("not_in_automation", codeOf("tool run_automation is unavailable in a session launched by automation"))
        assertEquals("missing_args", codeOf("search query not specified"))
        assertEquals("missing_args", codeOf("trigger not specified"))
        assertEquals("bad_args", codeOf("invalid arguments"))
        assertEquals("other", codeOf("trip counters unavailable"))
        assertEquals("other", codeOf("changelog unavailable"))
    }

    @Test fun `specific fragments win over broad ones by rule order`() {
        // "charger search service unavailable" must not read as plain "search unavailable".
        assertEquals("chargers_unavailable", codeOf("charger search service unavailable, try again later"))
        // The denied-overlay text contains "permission" but the confirmation rule comes first.
        assertEquals(
            "needs_confirmation",
            codeOf("confirmation on screen is required, but overlay permission is not granted"),
        )
        // "speed unknown" comes before the moving-blocked fragment in the same sentence family.
        assertEquals("speed_unknown", codeOf("speed unknown; cannot turn off the screen"))
        // "navigator" wins over the broad "failed" fragment.
        assertEquals("navigator", codeOf("failed to open Navigator"))
        // Case-insensitive matching.
        assertEquals("speed_limit", codeOf("BLOCKED BY SPEED LIMIT"))
    }

    @Test fun `legacy russian literals still classify`() {
        assertEquals("no_vehicle_data", codeOf("нет данных с машины"))
        assertEquals("weather_unavailable", codeOf("погода недоступна"))
        assertEquals("city_not_found", codeOf("город не найден"))
        assertEquals("search_unavailable", codeOf("поиск недоступен"))
    }

    @Test fun `explicit json code wins over text matching`() {
        assertEquals(
            "helper_unreachable",
            AgentToolErrorCode.of("""{"error":"action failed","code":"helper_unreachable"}"""),
        )
        assertEquals(
            "speed_limit",
            AgentToolErrorCode.of("""{"error":"car service unavailable","code":"speed_limit"}"""),
        )
    }

    // M1 (U1 §1 per-source completeness): one representative literal per producing
    // source, classified by RULES first-match — the same derivation the trace uses.
    @Test fun `orchestrator duplicate-call guard literal maps to other`() {
        // No fragment matches ("already executed" is not "already exists"), so the
        // duplicate-call refusal deliberately lands in the generic bucket.
        assertEquals(
            "other",
            codeOf("this call was already executed with the same arguments; change approach or answer the user"),
        )
    }

    @Test fun `brave pack literals map to search_unavailable and failed`() {
        // P2 buckets: the no-key text contains "Search unavailable" (specific wins);
        // the generic failure text only matches the broad "failed" fragment.
        assertEquals("search_unavailable", codeOf("Brave Search unavailable: no key"))
        assertEquals("failed", codeOf("Brave search failed"))
    }

    @Test fun `agenttools argument and gps literals map to their buckets`() {
        assertEquals("missing_args", codeOf("name not specified"))
        assertEquals("missing_args", codeOf("command not specified"))
        assertEquals("missing_args", codeOf("enabled value not specified"))
        assertEquals("limit", codeOf("limit of 50 automations reached"))
        // Both no-GPS spellings (P1): "no GPS" matches the first directly; "no car GPS"
        // needs the explicit alias rule added beside it.
        assertEquals("no_gps", codeOf("no GPS position; specify coordinates or create the place on the Automations screen"))
        assertEquals("no_gps", codeOf("no car GPS position"))
        assertEquals("no_gps", codeOf("no car GPS position, cannot determine where we are"))
        assertEquals("place_not_found", codeOf("did not find such a place, clarify the name"))
    }

    @Test fun `choice contributor validation literals fall to other`() {
        // No RULES fragment covers the option-validation texts; pinning "other" keeps a
        // future broad fragment addition from silently rebucketing them.
        assertEquals("other", codeOf("at most 5 options"))
        assertEquals("other", codeOf("option ids must differ"))
        assertEquals("other", codeOf("a non-empty options list with label is required"))
    }

    @Test fun `contacts and call flow literals map to their buckets`() {
        assertEquals("no_permission", codeOf("No access to contacts — grant access and try again."))
        assertEquals("failed", codeOf("Could not open contacts — try again."))
        assertEquals("other", codeOf("The contact has no number."))
        assertEquals("other", codeOf("There is no such contact in the phone book."))
        assertEquals("no_permission", codeOf("No call permission — grant it and try again."))
        assertEquals("failed", codeOf("Could not call — try again."))
        assertEquals("other", codeOf("The call confirmation expired — ask the driver to call the contact again."))
    }

    @Test fun `place flow literals map to their buckets`() {
        assertEquals("missing_args", codeOf("Place not specified — name where to call."))
        // Production hint is `Did not find place "<query>".`; the quotes are omitted here
        // only because codeOf hand-builds its JSON envelope.
        assertEquals("place_not_found", codeOf("Did not find place Аптека."))
        assertEquals("other", codeOf("This place has no verified number — there is nowhere to call."))
    }

    @Test fun `poi internal failure text has no dedicated bucket`() {
        // The on-route stop lookup failure surfaces as an IOException message; no RULES
        // fragment matches it, so it stays generic rather than masquerading as a place miss.
        assertEquals("other", codeOf("not found on the map: Лукойл"))
    }

    @Test fun `english overlay pack literals map to their buckets`() {
        // Exact AgentOverlayText.EN values (deniedError/movingBlocked/failedFallback are
        // pinned verbatim in the tests above; speedUnknown pins here in its exact form).
        assertEquals("speed_unknown", codeOf("speed unknown; cannot turn off the screen"))
        assertEquals("needs_confirmation", codeOf("confirmation on screen is required, but overlay permission is not granted"))
        assertEquals("moving_blocked", codeOf("cannot turn off the screen while moving"))
        assertEquals("failed", codeOf("action failed"))
    }

    @Test fun `json code other and blank code fall back to text rules`() {
        assertEquals("failed", AgentToolErrorCode.of("""{"error":"action failed","code":"other"}"""))
        assertEquals("failed", AgentToolErrorCode.of("""{"error":"action failed","code":""}"""))
        assertEquals("failed", AgentToolErrorCode.of("""{"error":"action failed"}"""))
    }
}
