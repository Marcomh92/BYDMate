package com.bydmate.app.agent

import com.bydmate.app.agent.contacts.contactFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T1 (A1) contract pins for [ToolResultContract] and the central `AgentTools.execute`
 * normalization. The additive `hint` must never rename the existing `error` literal,
 * machine keys, or statuses, and [AgentToolErrorCode] classification must stay unchanged.
 *
 * Break vectors:
 * - error(): blank/custom/default hints, quotes/unicode/control chars in the literal,
 *   accidental `message` key emission.
 * - ensureHint(): non-JSON, invalid JSON, already-hinted, neither-error-nor-ok=false,
 *   JSON null / non-string hint-error-status, error-vs-ok=false precedence, blank hint.
 * - hintForError()/hintForStatus(): rule ordering (specific before broad), neutral
 *   `not enough data` / `unreachable` wording, alias statuses, unknown fallbacks.
 * - execute(): bad-args JSON, internal exception, cancellation rethrow, detached
 *   automation denial, unknown tool — all gain a hint without changing literals.
 */
class ToolResultContractTest {

    private fun keys(json: JSONObject): Set<String> =
        (0 until json.length()).map { json.names().getString(it) }.toSet()

    private fun occurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    // ── error() ────────────────────────────────────────────────────────────────

    @Test fun `error produces valid json with the original literal and a non-blank hint`() {
        val json = JSONObject(ToolResultContract.error("speed unknown, will not open windows or sunroof"))

        assertEquals("speed unknown, will not open windows or sunroof", json.getString("error"))
        assertTrue("hint must be non-blank English", json.getString("hint").isNotBlank())
        assertFalse("error() must never emit a message key", json.has("message"))
        assertEquals(setOf("error", "hint"), keys(json))
    }

    @Test fun `error with a blank explicit hint falls back to the generic hint`() {
        for (blank in listOf("", "   ", "\t\n")) {
            val json = JSONObject(ToolResultContract.error("something broke", blank))
            assertEquals(ToolResultContract.GENERIC_ERROR_HINT, json.getString("hint"))
            assertEquals("something broke", json.getString("error"))
        }
    }

    @Test fun `error keeps a custom non-blank hint verbatim`() {
        val json = JSONObject(ToolResultContract.error("invalid arguments", "Fix the arguments, then retry."))
        assertEquals("Fix the arguments, then retry.", json.getString("hint"))
        assertEquals("invalid arguments", json.getString("error"))
    }

    @Test fun `error preserves quotes unicode and control characters in the literal`() {
        val literal = "place \"Apteka\" not found \u2014 \uD83D\uDE97\tend"
        val json = JSONObject(ToolResultContract.error(literal))
        assertEquals(literal, json.getString("error"))
        assertEquals(setOf("error", "hint"), keys(json))
    }

    @Test fun `error defaults the hint from the error text`() {
        val json = JSONObject(ToolResultContract.error("invalid arguments"))
        assertEquals(ToolResultContract.hintForError("invalid arguments"), json.getString("hint"))
    }

    // ── ensureHint(): unchanged inputs ─────────────────────────────────────────

    @Test fun `ensureHint returns non-object and invalid json byte-identical`() {
        val inputs = listOf(
            "",
            "plain text",
            "  [1,2,3]",
            "\"quoted\"",
            "{not json",
            "{",
            "{\"error\":}",
            "   not-an-object",
        )
        for (input in inputs) {
            assertEquals("must stay byte-identical: <$input>", input, ToolResultContract.ensureHint(input))
        }
    }

    @Test fun `ensureHint returns already-hinted results byte-identical`() {
        val inputs = listOf(
            """{"error":"speed unknown","hint":"keep me"}""",
            """{ "ok" : false, "status" : "expired", "hint" : "keep me too" }""",
            """{"ok":true,"hint":"a hint on a success is left alone"}""",
        )
        for (input in inputs) {
            assertEquals(input, ToolResultContract.ensureHint(input))
        }
    }

    @Test fun `ensureHint returns json with neither a non-blank error nor ok=false byte-identical`() {
        val inputs = listOf(
            """{"ok":true}""",
            """{ "ok" : true, "value" : 3 }""",
            """{"status":"ok"}""",
            """{"error":""}""",
            """{"error":"   "}""",
            """{"error":null}""",
            """{"error":123}""",
            """{"error":true}""",
            """{"hint":null}""",
            "{}",
        )
        for (input in inputs) {
            assertEquals("must stay byte-identical: <$input>", input, ToolResultContract.ensureHint(input))
        }
    }

    // ── ensureHint(): exactly one hint appended ────────────────────────────────

    @Test fun `ensureHint appends exactly one hint to an error without a hint`() {
        val out = ToolResultContract.ensureHint("""{"error":"invalid arguments"}""")
        val json = JSONObject(out)

        assertEquals("invalid arguments", json.getString("error"))
        assertEquals(ToolResultContract.hintForError("invalid arguments"), json.getString("hint"))
        assertEquals(1, occurrences(out, "\"hint\""))
        assertEquals(setOf("error", "hint"), keys(json))
    }

    @Test fun `ensureHint appends exactly one hint to ok=false using the status mapping`() {
        val out = ToolResultContract.ensureHint("""{"ok":false,"status":"expired","message":"gone"}""")
        val json = JSONObject(out)

        assertFalse(json.getBoolean("ok"))
        assertEquals("expired", json.getString("status"))
        assertEquals("gone", json.getString("message"))
        assertEquals(ToolResultContract.hintForStatus("expired"), json.getString("hint"))
        assertEquals(1, occurrences(out, "\"hint\""))
    }

    @Test fun `ensureHint falls back to the failure hint for ok=false with an unknown or missing status`() {
        for (input in listOf("""{"ok":false,"status":"warp"}""", """{"ok":false}""")) {
            val json = JSONObject(ToolResultContract.ensureHint(input))
            assertEquals(ToolResultContract.FAILURE_HINT, json.getString("hint"))
        }
    }

    @Test fun `ensureHint prefers the error hint over the status hint when both are present`() {
        val json = JSONObject(
            ToolResultContract.ensureHint("""{"ok":false,"status":"expired","error":"speed unknown"}"""),
        )
        assertEquals(ToolResultContract.hintForError("speed unknown"), json.getString("hint"))
        assertFalse(json.getString("hint").contains("expired"))
    }

    @Test fun `ensureHint replaces a blank or non-string hint but keeps the error literal`() {
        for (input in listOf(
            """{"error":"invalid arguments","hint":"   "}""",
            """{"error":"invalid arguments","hint":42}""",
            """{"error":"invalid arguments","hint":null}""",
            """{"error":"invalid arguments","hint":true}""",
        )) {
            val out = ToolResultContract.ensureHint(input)
            val json = JSONObject(out)
            assertEquals("invalid arguments", json.getString("error"))
            assertTrue(json.getString("hint").isNotBlank())
            assertEquals(1, occurrences(out, "\"hint\""))
        }
    }

    @Test fun `ensureHint treats non-string status as absent without throwing`() {
        val json = JSONObject(ToolResultContract.ensureHint("""{"ok":false,"status":123}"""))
        assertEquals(ToolResultContract.FAILURE_HINT, json.getString("hint"))
    }

    @Test fun `ensureHint treats a null hint on ok=false as absent`() {
        val json = JSONObject(ToolResultContract.ensureHint("""{"ok":false,"status":"not_found","hint":null}"""))
        assertEquals(ToolResultContract.hintForStatus("not_found"), json.getString("hint"))
    }

    // ── hintForError ordering / coverage ───────────────────────────────────────

    @Test fun `hintForError maps every documented error family to a non-blank hint`() {
        val cases = mapOf(
            "no vehicle data" to "unavailable",
            "no range data" to "unavailable",
            "internal error" to "internal error",
            "place not found" to "No matching result",
            "not enough data to estimate range with the current SOC" to "Not enough recorded data",
            "not enough data for the period" to "Not enough recorded data",
            "speed unknown, will not open windows or sunroof" to "Vehicle speed is unknown",
            "no GPS position" to "location is missing",
            "no GPS and no city specified" to "location is missing",
            "maps service unavailable" to "unavailable",
            "name not specified" to "missing value",
            "query missing" to "missing value",
            "invalid argument: count" to "required format",
            "unknown car health section: warp" to "required format",
            "at most 5 options" to "required format",
            "must be one of the allowed values" to "required format",
            "search failed" to "request failed",
            "could not open the map" to "request failed",
            "some entirely novel failure" to "read the message",
        )
        for ((error, fragment) in cases) {
            val hint = ToolResultContract.hintForError(error)
            assertTrue("hint for <$error> must be non-blank", hint.isNotBlank())
            assertTrue(
                "hint for <$error> = <$hint> must contain <$fragment>",
                hint.contains(fragment, ignoreCase = true),
            )
        }
        assertEquals(ToolResultContract.GENERIC_ERROR_HINT, ToolResultContract.hintForError("some entirely novel failure"))
        assertEquals(ToolResultContract.GENERIC_ERROR_HINT, ToolResultContract.hintForError(""))
    }

    @Test fun `hintForError keeps not-enough-data hints neutral about any period`() {
        for (error in listOf("not enough data to estimate range", "not enough data for the period")) {
            val hint = ToolResultContract.hintForError(error)
            assertFalse(
                "hint for <$error> must not mention a period: <$hint>",
                hint.contains("period", ignoreCase = true),
            )
        }
    }

    @Test fun `hintForError treats speed unknown as a runtime refusal not a format hint`() {
        val hint = ToolResultContract.hintForError("speed unknown, will not open windows or sunroof")
        assertTrue(hint.contains("do not retry", ignoreCase = true))
        assertFalse("speed refusal must not read as a format hint", hint.contains("required format"))
        // The bare literal maps the same way.
        assertEquals(hint, ToolResultContract.hintForError("speed unknown"))
    }

    @Test fun `hintForError rule ordering keeps specific families ahead of broad ones`() {
        // "specified" inside the location sentence must not win over the earlier no-GPS rule.
        assertEquals(
            ToolResultContract.hintForError("no GPS position"),
            ToolResultContract.hintForError("no GPS and no city specified"),
        )
        // "unavailable" is checked before "specified"/"missing".
        assertTrue(
            ToolResultContract.hintForError("maps service unavailable").contains("unavailable", ignoreCase = true),
        )
        // "invalid" is checked before "unknown": both produce the format hint, and a text with
        // both markers must still produce exactly that hint, never the generic fallback.
        val both = ToolResultContract.hintForError("unknown tool: invalid argument")
        assertTrue(both.contains("required format"))
        // Case-insensitive matching.
        assertEquals(
            ToolResultContract.hintForError("invalid arguments"),
            ToolResultContract.hintForError("INVALID ARGUMENTS"),
        )
    }

    // ── hintForStatus coverage ─────────────────────────────────────────────────

    @Test fun `hintForStatus maps every documented status to a non-blank hint`() {
        val statuses = listOf(
            "expired", "no_active_route", "no_route", "missing_destination", "missing_query",
            "no_vehicle_data", "permission_denied", "not_found", "no_number", "no_phone",
            "no_address", "invalid_phone_index", "not_a_contact", "already_consumed",
            "unknown_kind", "geocode_failed", "not_enough_points", "nothing_on_route",
            "unreachable", "too_many_stops", "provider_changed", "unsupported",
            "no_waypoints_support", "cancelled", "failed", "call_failed", "search_failed",
            "timeout", "some_unknown_status", "",
        )
        for (status in statuses) {
            val hint = ToolResultContract.hintForStatus(status)
            assertTrue("hint for status <$status> must be non-blank", hint.isNotBlank())
            assertFalse("hint for <$status> must stay English", Regex("[\\u0400-\\u04FF]").containsMatchIn(hint))
        }
        assertEquals(ToolResultContract.FAILURE_HINT, ToolResultContract.hintForStatus("some_unknown_status"))
        assertEquals(ToolResultContract.FAILURE_HINT, ToolResultContract.hintForStatus(""))
    }

    @Test fun `hintForStatus aliases share one hint`() {
        assertEquals(ToolResultContract.hintForStatus("no_active_route"), ToolResultContract.hintForStatus("no_route"))
        assertEquals(ToolResultContract.hintForStatus("no_number"), ToolResultContract.hintForStatus("no_phone"))
        assertEquals(ToolResultContract.hintForStatus("unsupported"), ToolResultContract.hintForStatus("no_waypoints_support"))
        for (status in listOf("cancelled", "failed", "call_failed", "search_failed", "timeout")) {
            assertEquals(status, ToolResultContract.FAILURE_HINT, ToolResultContract.hintForStatus(status))
        }
        assertEquals(
            ToolResultContract.hintForStatus("missing_destination"),
            ToolResultContract.hintForStatus("missing_query"),
        )
    }

    @Test fun `hintForStatus unreachable is cause-neutral about charging`() {
        val hint = ToolResultContract.hintForStatus("unreachable")
        assertTrue(hint.contains("No drivable route", ignoreCase = true))
        assertFalse(hint.contains("charge", ignoreCase = true))
        assertFalse(hint.contains("SOC"))
    }

    @Test fun `every hint is non-blank English and never claims success`() {
        // Every STATUS_HINTS key in production ToolResultContract, plus one error literal per
        // ERROR_HINT_RULES family (and the generic fallback), so no hint escapes the guard.
        val statuses = listOf(
            "expired", "no_active_route", "no_route", "missing_destination", "missing_query",
            "no_vehicle_data", "permission_denied", "not_found", "no_number", "no_phone",
            "no_address", "invalid_phone_index", "not_a_contact", "already_consumed",
            "unknown_kind", "geocode_failed", "not_enough_points", "nothing_on_route",
            "unreachable", "too_many_stops", "provider_changed", "unsupported",
            "no_waypoints_support", "cancelled", "failed", "call_failed", "search_failed",
            "timeout",
        )
        val errorLiterals = listOf(
            "no vehicle data", "no range data", "internal error", "place not found",
            "not enough data", "speed unknown", "no GPS fix", "city not specified",
            "service unavailable", "query not specified", "missing value",
            "invalid arguments", "unknown tool x", "at most 5 options", "must be valid",
            "search failed", "could not load", "some completely novel failure",
        )
        val hints = listOf(
            ToolResultContract.GENERIC_ERROR_HINT,
            ToolResultContract.FAILURE_HINT,
        ) + statuses.map(ToolResultContract::hintForStatus) +
            errorLiterals.map(ToolResultContract::hintForError)
        val successWords = listOf("succeeded", "successfully", "успешно")
        for (hint in hints) {
            assertTrue("hint must be non-blank: <$hint>", hint.isNotBlank())
            assertFalse(
                "hint must be English (no Cyrillic): <$hint>",
                Regex("[\\u0400-\\u04FF]").containsMatchIn(hint),
            )
            // A success word is only licensed inside an explicit negation ("do not claim ...").
            for (word in successWords) {
                if (hint.contains(word, ignoreCase = true)) {
                    assertTrue(
                        "hint <$hint> uses <$word> without a do-not-claim negation",
                        hint.contains("do not claim", ignoreCase = true),
                    )
                }
            }
        }
    }

    // ── AgentToolErrorCode is unchanged by the additive hint ───────────────────

    @Test fun `error code classification ignores the additive hint`() {
        val withHint = ToolResultContract.error("action failed")
        assertEquals("failed", AgentToolErrorCode.of(withHint))
        assertEquals(
            AgentToolErrorCode.of("""{"error":"action failed"}"""),
            AgentToolErrorCode.of(withHint),
        )
        // A hint mentioning another bucket must not rebucket the error.
        assertEquals(
            "failed",
            AgentToolErrorCode.of("""{"error":"action failed","hint":"speed unknown"}"""),
        )
        assertEquals(
            "speed_unknown",
            AgentToolErrorCode.of(ToolResultContract.error("speed unknown, will not open windows or sunroof")),
        )
        // Hint-only / success-with-hint JSON is not an error.
        assertNull(AgentToolErrorCode.of("""{"hint":"speed unknown","ok":true}"""))
        assertNull(AgentToolErrorCode.of("""{"ok":false,"status":"expired","hint":"x"}"""))
    }

    @Test fun `error code explicit code still wins when a hint is present`() {
        assertEquals(
            "helper_unreachable",
            AgentToolErrorCode.of("""{"error":"action failed","code":"helper_unreachable","hint":"h"}"""),
        )
    }

    // ── Curated contributor envelopes ──────────────────────────────────────────

    @Test fun `brave error constants keep their literals and gain hints`() {
        val expected = mapOf(
            BraveToolContributor.ERROR_NO_KEY to "Brave Search unavailable: no key",
            BraveToolContributor.ERROR_NO_QUERY to "query not specified",
            BraveToolContributor.ERROR_NEED_ANCHOR to "query or place not specified",
            BraveToolContributor.ERROR_FAILED to "Brave search failed",
        )
        for ((constant, literal) in expected) {
            val json = JSONObject(constant)
            assertEquals(literal, json.getString("error"))
            assertTrue("hint for <$literal> must be non-blank", json.getString("hint").isNotBlank())
            assertEquals(setOf("error", "hint"), keys(json))
        }
    }

    @Test fun `contact failure envelope keeps ok status message and gains the status hint`() {
        val json = JSONObject(contactFailure("not_found", "There is no such contact."))
        assertFalse(json.getBoolean("ok"))
        assertEquals("not_found", json.getString("status"))
        assertEquals("There is no such contact.", json.getString("message"))
        assertEquals(ToolResultContract.hintForStatus("not_found"), json.getString("hint"))
        assertFalse(json.has("error"))
    }

    // ── Core execute normalization ─────────────────────────────────────────────

    @Test fun `execute with unparsable arguments returns the bad-args literal plus a hint`() = runTest {
        val result = JSONObject(agentTools().execute(AgentToolCall("1", "vehicle_control", "{not json")))

        assertEquals("invalid arguments", result.getString("error"))
        assertTrue(result.getString("hint").isNotBlank())
        assertFalse(result.has("message"))
    }

    @Test fun `execute of an unknown tool returns its literal plus a hint`() = runTest {
        val result = JSONObject(agentTools().execute(AgentToolCall("1", "definitely_not_a_tool", "{}")))

        assertEquals("unknown tool definitely_not_a_tool", result.getString("error"))
        assertTrue(result.getString("hint").isNotBlank())
    }

    @Test fun `execute in a detached turn keeps the automation denial literal and adds a hint`() = runTest {
        val result = JSONObject(
            agentTools().execute(
                AgentToolCall("1", "run_automation", "{}"),
                allowAutomationTools = false,
            ),
        )

        assertEquals(
            "tool run_automation is unavailable in a session launched by automation",
            result.getString("error"),
        )
        assertTrue(result.getString("hint").isNotBlank())
        assertEquals("not_in_automation", AgentToolErrorCode.of(result.toString()))
    }

    private class ExplodingContributor(
        private val failure: Throwable,
    ) : AgentToolContributor {
        override val key: String = "exploding"
        override fun schemas(): List<JSONObject> = emptyList()
        override fun supports(name: String): Boolean = name == "explode_tool"
        override suspend fun execute(call: AgentToolCall, args: JSONObject): String = throw failure
    }

    private fun toolsWithExplodingPack(failure: Throwable): AgentTools =
        agentTools().also {
            it.injectAgentFeatureTools(AgentFeatureTools(setOf(ExplodingContributor(failure))))
        }

    @Test fun `execute converts an internal exception to the internal-error literal plus a hint`() = runTest {
        val result = JSONObject(
            toolsWithExplodingPack(RuntimeException("boom")).execute(
                AgentToolCall("1", "explode_tool", "{}"),
            ),
        )

        assertEquals("internal error", result.getString("error"))
        assertTrue(result.getString("hint").contains("internal error", ignoreCase = true))
    }

    @Test fun `execute rethrows cancellation instead of converting it to an error hint`() = runTest {
        try {
            toolsWithExplodingPack(CancellationException("stop")).execute(
                AgentToolCall("1", "explode_tool", "{}"),
            )
            fail("CancellationException must propagate out of execute")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    @Test fun `execute leaves a successful core result without a hint untouched`() = runTest {
        val result = agentTools().execute(AgentToolCall("1", "end_conversation", "{}"))
        assertEquals("""{"ok":true}""", result)
    }

    @Test fun `core schema names stay inside the core dispatch allowlist`() {
        val live = agentToolSchemas(true, braveWebSearch = true)
        val names = (0 until live.length())
            .map { live.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(35, names.size)
        // Every live core schema name is one of the dispatched branch names; the remaining
        // 8 names are legacy/internal core branches without a schema (grounded by the
        // dispatch smoke test below).
        assertTrue("schema names outside dispatch branches: ${names - CORE_BRANCH_NAMES}", (names - CORE_BRANCH_NAMES).isEmpty())
        assertTrue("web_search must be a core branch", "web_search" in CORE_BRANCH_NAMES)
    }

    @Test fun `legacy core branches without a schema are still dispatched`() = runTest {
        // These 8 branches have no model-visible schema, so the allowlist test above cannot
        // ground them: each must still reach a dispatch branch - execute() may answer an
        // argument/format error, but never the unknown-tool miss.
        for (name in LEGACY_BRANCH_NAMES_WITHOUT_SCHEMA) {
            val out = agentTools().execute(AgentToolCall("1", name, "{}"))
            assertFalse("$name must be dispatched, got: $out", out.contains("unknown tool $name"))
        }
    }

    private companion object {
        // The 43 names in AgentTools' six dispatch `when` tables (info, trip/place/memory,
        // automation, vehicle control, navigation, media/session). A schema name drifting
        // outside this set would execute as "unknown tool".
        // The subset of CORE_BRANCH_NAMES with no model-visible core schema.
        val LEGACY_BRANCH_NAMES_WITHOUT_SCHEMA = setOf(
            "set_cluster_projection", "set_sentry", "set_hotspot", "set_screen",
            "search_on_map", "show_point_on_map", "go_home", "go_back",
        )

        val CORE_BRANCH_NAMES = setOf(
            "get_vehicle_state", "get_car_health", "get_weather", "where_am_i", "web_search",
            "get_app_status", "search_app_help", "get_app_changelog",
            "query_trips", "query_charges", "add_charge", "get_stats_summary", "list_places",
            "create_place", "remember_fact", "forget_fact",
            "list_automations", "run_automation", "get_automation_builder_guide", "create_automation",
            "set_automation_enabled",
            "vehicle_control", "media_volume", "media_control", "headunit_control",
            "set_cluster_projection", "set_sentry", "set_hotspot", "set_screen", "split_screen",
            "navigate_to", "show_on_map", "search_on_map", "show_point_on_map", "find_chargers",
            "range_to_destination", "get_route_info", "go_home", "go_back",
            "play_music", "youtube", "launch_app", "end_conversation",
        )
    }
}

// Logic Verified: ToolResultContract.error/ensureHint/hintForError/hintForStatus contract,
// AgentToolErrorCode stability under the additive hint, Brave/contactFailure envelopes, and
// AgentTools.execute normalization (bad args, unknown tool, detached denial, internal error,
// cancellation).
// Bugs Documented: none found while writing these tests.
// Fakes Updated: none (local ExplodingContributor test double only).
// Review Status: not yet reviewed.
