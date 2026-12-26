package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.automations.AutomationsTool
import com.bydmate.app.assistant.capabilities.automations.CreateAutomationTool
import com.bydmate.app.assistant.capabilities.cardata.CarDataTool
import com.bydmate.app.assistant.capabilities.cardata.LogChargeTool
import com.bydmate.app.assistant.capabilities.help.AppHelpTool
import com.bydmate.app.assistant.capabilities.media.MediaTool
import com.bydmate.app.assistant.capabilities.session.EndConversationTool
import com.bydmate.app.assistant.capabilities.system.SystemControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleStatusTool
import com.bydmate.app.assistant.capabilities.web.WebSearchTool
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AutomationGuideOutcome
import com.bydmate.app.assistant.ports.AutomationListOutcome
import com.bydmate.app.assistant.ports.AutomationOutcome
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SystemOutcome
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.SystemRequest
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolValidator
import com.bydmate.app.assistant.tools.ValidationResult
import com.bydmate.app.voice.SpeakerSeat
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 tools over fake ports: vehicle status/control (gate), media, system (sentry gate, ambiguous
 * apps), web search (untrusted payload), automations (confirm-first), create_automation, app help,
 * end_conversation, car_data and log_charge (Sections 4.7, 4.9, Appendix A).
 */
class VehicleMediaSystemToolsTest {

    private fun json(result: ToolResult): JSONObject = JSONObject(result.json)

    // ---------- vehicle_status ----------

    @Test
    fun `vehicle_status returns a snapshot of the requested topics`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleStatusTool(ports.vehicle) { false }

        val result = tool.execute(validatedArgs(tool, """{"topics":["battery","climate"]}"""), scope.context())

        assertTrue(result.ok)
        assertEquals("snapshot", result.status)
        val topics = json(result).getJSONObject("topics")
        assertTrue(topics.has("battery"))
        assertTrue(topics.has("climate"))
        assertFalse(topics.has("fuel"))
    }

    @Test
    fun `vehicle_status fuel topic is offered only to hybrids`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val evTool = VehicleStatusTool(ports.vehicle) { false }
        val hybridTool = VehicleStatusTool(ports.vehicle) { true }

        val rejected = ToolValidator.validate(evTool.schema, """{"topics":["fuel"]}""")
        assertTrue("an EV offer never names fuel", rejected is ValidationResult.Invalid)

        val result = hybridTool.execute(validatedArgs(hybridTool, """{"topics":["fuel"]}"""), scope.context())
        assertTrue(result.ok)
        assertTrue(json(result).getJSONObject("topics").has("fuel"))
    }

    @Test
    fun `vehicle_status maps failures to unavailable and failed`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleStatusTool(ports.vehicle) { false }
        ports.vehicle.statusFailure = PortFailure.UNAVAILABLE

        val unavailable = tool.execute(validatedArgs(tool, """{"topics":["battery"]}"""), scope.context())
        assertEquals("unavailable", unavailable.status)
        assertFalse(unavailable.ok)

        ports.vehicle.statusFailure = PortFailure.FAILED
        val failed = tool.execute(validatedArgs(tool, """{"topics":["battery"]}"""), scope.context())
        assertEquals("failed", failed.status)
    }

    // ---------- vehicle_control ----------

    @Test
    fun `vehicle_control executes a safe ranged command with its value`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleControlTool(ports.vehicle)

        val result = tool.execute(
            validatedArgs(tool, """{"command":"ac_set_temp","value":"21"}"""),
            scope.context(),
        )

        assertEquals("done", result.status)
        assertEquals(listOf("ac_set_temp" to "21"), ports.vehicle.executedCommands)
    }

    @Test
    fun `vehicle_control applies the own window and seat commands to whoever spoke`() = runTest {
        suspend fun ran(speaker: SpeakerSeat?, command: String): String {
            val ports = FakePorts()
            val tool = VehicleControlTool(ports.vehicle)
            val result = tool.execute(
                validatedArgs(tool, """{"command":"$command"}"""),
                ScopeFixture(speaker = speaker).context(),
            )
            assertEquals("done", result.status)
            val executed = ports.vehicle.executedCommands.single().first
            assertEquals("the model learns which one moved", executed, json(result).getString("command"))
            return executed
        }

        assertEquals("window_passenger_open", ran(SpeakerSeat.PASSENGER, "window_own_open"))
        assertEquals("seat_heat_passenger_3", ran(SpeakerSeat.PASSENGER, "seat_heat_own_3"))
        assertEquals("seat_vent_driver_off", ran(SpeakerSeat.DRIVER, "seat_vent_own_off"))
        assertEquals("unknown speaker", "window_driver_close", ran(null, "window_own_close"))
        assertEquals("a named seat wins", "seat_heat_driver_2", ran(SpeakerSeat.PASSENGER, "seat_heat_driver_2"))
    }

    @Test
    fun `vehicle_control rejects values outside the catalog range without executing`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleControlTool(ports.vehicle)

        val below = tool.execute(
            validatedArgs(tool, """{"command":"ac_set_temp","value":"15"}"""),
            scope.context(),
        )
        assertEquals("invalid_args", below.status)

        val above = tool.execute(
            validatedArgs(tool, """{"command":"ac_set_temp","value":"34"}"""),
            scope.context(),
        )
        assertEquals("invalid_args", above.status)

        val atMax = tool.execute(
            validatedArgs(tool, """{"command":"ac_set_temp","value":"33"}"""),
            scope.context(),
        )
        assertEquals("the catalog maximum 33 is inclusive", "done", atMax.status)

        val missing = tool.execute(validatedArgs(tool, """{"command":"ac_set_temp"}"""), scope.context())
        assertEquals("invalid_args", missing.status)

        val stray = tool.execute(
            validatedArgs(tool, """{"command":"windows_open_all","value":"3"}"""),
            scope.context(),
        )
        assertEquals("invalid_args", stray.status)
        assertEquals(
            "only the in-range maximum executed",
            listOf("ac_set_temp" to "33"),
            ports.vehicle.executedCommands,
        )
    }

    @Test
    fun `vehicle_control dangerous command asks first then runs on the same-arg confirmed retry`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleControlTool(ports.vehicle)

        val first = tool.execute(validatedArgs(tool, """{"command":"doors_unlock"}"""), scope.context())
        assertEquals("needs_confirmation", first.status)
        assertTrue(first.ok)
        assertTrue("nothing ran before confirmation", ports.vehicle.executedCommands.isEmpty())

        val confirmed = scope.gate.confirm(
            SensitiveActionKind.VEHICLE_COMMAND,
            ActionTarget.VehicleCommand("doors_unlock", null),
        )
        assertTrue(confirmed)

        val second = tool.execute(
            validatedArgs(tool, """{"command":"doors_unlock"}"""),
            scope.nextTurn().context(),
        )
        assertEquals("done", second.status)
        assertEquals(listOf("doors_unlock" to null), ports.vehicle.executedCommands)
    }

    @Test
    fun `vehicle_control a confirmation for a different command does not authorize the retry`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleControlTool(ports.vehicle)

        val first = tool.execute(validatedArgs(tool, """{"command":"doors_unlock"}"""), scope.context())
        assertEquals("needs_confirmation", first.status)
        assertTrue(
            scope.gate.confirm(
                SensitiveActionKind.VEHICLE_COMMAND,
                ActionTarget.VehicleCommand("doors_unlock", null),
            ),
        )

        val other = tool.execute(
            validatedArgs(tool, """{"command":"trunk_open"}"""),
            scope.nextTurn().context(),
        )

        assertEquals("needs_confirmation", other.status)
        assertTrue("nothing ran on another command's confirmation", ports.vehicle.executedCommands.isEmpty())
    }

    @Test
    fun `vehicle_control dangerous command is refused in an automation turn`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = VehicleControlTool(ports.vehicle)

        val result = tool.execute(
            validatedArgs(tool, """{"command":"trunk_open"}"""),
            scope.context(origin = ToolOrigin.AUTOMATION),
        )

        assertEquals("not_in_automation", result.status)
        assertFalse(result.ok)
        assertTrue(ports.vehicle.executedCommands.isEmpty())
    }

    @Test
    fun `vehicle_control maps a car refusal to permission_denied`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        ports.vehicle.executeFailure = PortFailure.PERMISSION_DENIED
        val tool = VehicleControlTool(ports.vehicle)

        val result = tool.execute(validatedArgs(tool, """{"command":"windows_close_all"}"""), scope.context())

        assertEquals("permission_denied", result.status)
        assertFalse(result.ok)
    }

    // ---------- media ----------

    @Test
    fun `media volume without a level and youtube without a query are invalid_args`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = MediaTool(ports.media)

        assertEquals(
            "invalid_args",
            tool.execute(validatedArgs(tool, """{"action":"volume"}"""), scope.context()).status,
        )
        assertEquals(
            "invalid_args",
            tool.execute(validatedArgs(tool, """{"action":"youtube"}"""), scope.context()).status,
        )
        assertTrue("no request reached the port", ports.media.requests.isEmpty())

        val ok = tool.execute(
            validatedArgs(tool, """{"action":"volume","level":"40"}"""),
            scope.context(),
        )
        assertEquals("done", ok.status)
        assertEquals(1, ports.media.requests.size)
    }

    @Test
    fun `media maps unsupported and unavailable failures`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = MediaTool(ports.media)

        ports.media.failure = PortFailure.UNSUPPORTED
        assertEquals(
            "unsupported",
            tool.execute(validatedArgs(tool, """{"action":"play"}"""), scope.context()).status,
        )

        ports.media.failure = PortFailure.UNAVAILABLE
        assertEquals(
            "failed",
            tool.execute(validatedArgs(tool, """{"action":"play"}"""), scope.context()).status,
        )
    }

    // ---------- system_control ----------

    @Test
    fun `system_control turns an ambiguous-apps sentinel into an ambiguous failure with labels`() = runTest {
        val tool = SystemControlTool(AmbiguousSystemPort())
        val scope = ScopeFixture()

        val result = tool.execute(
            validatedArgs(tool, """{"action":"open_app","target":"Maps"}"""),
            scope.context(),
        )

        assertEquals("ambiguous", result.status)
        assertFalse(result.ok)
        val hint = result.hint.orEmpty()
        assertTrue(hint, hint.contains("Maps") && hint.contains("Music"))
    }

    @Test
    fun `system_control sentry off is gated while sentry on runs directly`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = SystemControlTool(ports.system)

        val first = tool.execute(
            validatedArgs(tool, """{"action":"sentry","value":"off"}"""),
            scope.context(),
        )
        assertEquals("needs_confirmation", first.status)
        assertTrue("the port was not called yet", ports.system.requests.isEmpty())

        scope.gate.confirm(
            SensitiveActionKind.VEHICLE_COMMAND,
            ActionTarget.VehicleCommand("sentry", "off"),
        )
        val second = tool.execute(
            validatedArgs(tool, """{"action":"sentry","value":"off"}"""),
            scope.nextTurn().context(),
        )
        assertEquals("done", second.status)
        assertEquals(1, ports.system.requests.size)

        val on = tool.execute(
            validatedArgs(tool, """{"action":"sentry","value":"on"}"""),
            scope.context(),
        )
        assertEquals("done", on.status)
        assertEquals(2, ports.system.requests.size)
    }

    @Test
    fun `system_control sentry off is not allowed from an automation turn`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = SystemControlTool(ports.system)

        val result = tool.execute(
            validatedArgs(tool, """{"action":"sentry","value":"off"}"""),
            scope.context(origin = ToolOrigin.AUTOMATION),
        )

        assertEquals("not_allowed", result.status)
        assertTrue(ports.system.requests.isEmpty())
    }

    @Test
    fun `system_control maps a permission refusal to blocked`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        ports.system.failure = PortFailure.PERMISSION_DENIED
        val tool = SystemControlTool(ports.system)

        val result = tool.execute(
            validatedArgs(tool, """{"action":"screen","value":"off"}"""),
            scope.context(),
        )

        assertEquals("blocked", result.status)
    }

    // ---------- web_search ----------

    @Test
    fun `web_search marks every result payload untrusted`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = WebSearchTool(ports.webSearch)

        val result = tool.execute(
            validatedArgs(tool, """{"query":"roadworks A10","kind":"news"}"""),
            scope.context(),
        )

        assertEquals("results", result.status)
        val body = json(result)
        assertTrue(body.getBoolean("untrusted"))
        val items = body.getJSONArray("results")
        assertEquals(1, items.length())
        assertEquals("Roadworks on the A10", items.getJSONObject(0).getString("title"))
        assertTrue(tool.policy.untrustedOutput)
        assertEquals(ToolAutomation.DENIED, tool.policy.automation)
    }

    @Test
    fun `web_search empty results carry a no-results hint and failures map by kind`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = WebSearchTool(ports.webSearch)
        ports.webSearch.items = emptyList()

        val empty = tool.execute(validatedArgs(tool, """{"query":"nothing matches"}"""), scope.context())
        assertEquals("results", empty.status)
        assertTrue(json(empty).getJSONArray("results").length() == 0)
        assertTrue(empty.hint.orEmpty().contains("No results"))

        ports.webSearch.failure = PortFailure.UNAVAILABLE
        assertEquals(
            "unavailable",
            tool.execute(validatedArgs(tool, """{"query":"x"}"""), scope.context()).status,
        )
        ports.webSearch.failure = PortFailure.TIMEOUT
        assertEquals(
            "timeout",
            tool.execute(validatedArgs(tool, """{"query":"x"}"""), scope.context()).status,
        )
        ports.webSearch.failure = PortFailure.FAILED
        assertEquals(
            "failed",
            tool.execute(validatedArgs(tool, """{"query":"x"}"""), scope.context()).status,
        )
    }

    // ---------- automations ----------

    @Test
    fun `automations list returns the rules and run executes a named rule`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = AutomationsTool(ports.automations)

        val listed = tool.execute(validatedArgs(tool, """{"action":"list"}"""), scope.context())
        assertEquals("listed", listed.status)
        val rules = json(listed).getJSONArray("automations")
        assertEquals(2, rules.length())
        assertEquals("r1", rules.getJSONObject(0).getString("id"))
        assertTrue(rules.getJSONObject(0).getBoolean("enabled"))

        val ran = tool.execute(validatedArgs(tool, """{"action":"run","id":"r1"}"""), scope.context())
        assertEquals("done", ran.status)
        assertEquals(listOf("r1"), ports.automations.ranIds)
    }

    @Test
    fun `automations run awaiting confirmation reports confirmation_required and has not run`() = runTest {
        val scope = ScopeFixture()
        val tool = AutomationsTool(ConfirmingAutomationPort())

        val result = tool.execute(validatedArgs(tool, """{"action":"run","id":"r1"}"""), scope.context())

        assertEquals("confirmation_required", result.status)
        assertTrue(result.ok)
        assertEquals("r1", json(result).getString("id"))
        assertTrue(result.hint.orEmpty().contains("has not run"))
    }

    @Test
    fun `automations automation turns may list but not run or change rules`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = AutomationsTool(ports.automations)
        val automationCtx = { scope.context(origin = ToolOrigin.AUTOMATION) }

        assertEquals(
            "listed",
            tool.execute(validatedArgs(tool, """{"action":"list"}"""), automationCtx()).status,
        )
        assertEquals(
            "not_allowed",
            tool.execute(validatedArgs(tool, """{"action":"run","id":"r1"}"""), automationCtx()).status,
        )
        assertEquals(
            "not_allowed",
            tool.execute(validatedArgs(tool, """{"action":"disable","id":"r1"}"""), automationCtx()).status,
        )
        assertTrue(ports.automations.ranIds.isEmpty())
        assertTrue(ports.automations.rules.first { it.id == "r1" }.enabled)
    }

    @Test
    fun `automations maps a park refusal and a missing rule`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = AutomationsTool(ports.automations)

        ports.automations.failure = PortFailure.PERMISSION_DENIED
        assertEquals(
            "park_required",
            tool.execute(validatedArgs(tool, """{"action":"run","id":"r1"}"""), scope.context()).status,
        )

        ports.automations.failure = null
        assertEquals(
            "not_found",
            tool.execute(validatedArgs(tool, """{"action":"run","id":"ghost"}"""), scope.context()).status,
        )
        assertEquals(
            "invalid_args",
            tool.execute(validatedArgs(tool, """{"action":"run"}"""), scope.context()).status,
        )
    }

    // ---------- create_automation ----------

    @Test
    fun `create_automation without a spec returns the guide and the saved places`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = CreateAutomationTool(ports.automations)

        val result = tool.execute(validatedArgs(tool, """{}"""), scope.context())

        assertEquals("guide", result.status)
        val body = json(result)
        assertEquals("Create a rule with a trigger and an action.", body.getString("guide"))
        val places = body.getJSONArray("saved_places")
        assertEquals(2, places.length())
        assertEquals("Home", places.getString(0))
        assertEquals(ToolAutomation.DENIED, tool.policy.automation)
    }

    @Test
    fun `create_automation sends the spec and maps rejections to invalid_spec`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = CreateAutomationTool(ports.automations)

        val created = tool.execute(
            validatedArgs(tool, """{"spec_json":"{\"name\":\"Lights\"}"}"""),
            scope.context(),
        )
        assertEquals("created", created.status)
        assertEquals(listOf("{\"name\":\"Lights\"}"), ports.automations.createdSpecs)

        ports.automations.failure = PortFailure.FAILED
        val rejected = tool.execute(
            validatedArgs(tool, """{"spec_json":"{}"}"""),
            scope.context(),
        )
        assertEquals("invalid_spec", rejected.status)

        ports.automations.failure = PortFailure.NOT_FOUND
        assertEquals(
            "not_found",
            tool.execute(validatedArgs(tool, """{"spec_json":"{}"}"""), scope.context()).status,
        )
    }

    // ---------- app_help / end_conversation ----------

    @Test
    fun `app_help answers a topic and rejects a blank one`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = AppHelpTool(ports.appHelp)

        val answer = tool.execute(validatedArgs(tool, """{"topic":"changelog"}"""), scope.context())
        assertEquals("answer", answer.status)
        assertEquals("changelog", json(answer).getString("topic"))
        assertTrue(json(answer).getString("answer").contains("Changelog"))

        assertEquals(
            "invalid_args",
            tool.execute(validatedArgs(tool, """{"topic":"  "}"""), scope.context()).status,
        )

        ports.appHelp.failure = PortFailure.UNAVAILABLE
        assertEquals(
            "unavailable",
            tool.execute(validatedArgs(tool, """{"topic":"status"}"""), scope.context()).status,
        )
    }

    @Test
    fun `end_conversation closes ok and ends the turn`() = runTest {
        val scope = ScopeFixture()
        val tool = EndConversationTool()

        val result = tool.execute(validatedArgs(tool, """{}"""), scope.context())

        assertEquals("closed", result.status)
        assertTrue(result.ok)
        assertTrue("endsTurn", result.endsTurn)
        assertTrue(tool.policy.finalWhenOk)
        assertEquals(ToolConcurrency.EXCLUSIVE, tool.policy.concurrency)
        assertEquals(ToolAutomation.ALLOWED, tool.policy.automation)
    }

    // ---------- car_data / log_charge ----------

    @Test
    fun `car_data passes query and period through and maps each failure kind`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = CarDataTool(ports.carData)

        val result = tool.execute(
            validatedArgs(tool, """{"query":"trips_summary","period":"today"}"""),
            scope.context(),
        )
        assertEquals("result", result.status)
        assertEquals("trips_summary", ports.carData.queries.single().query)
        assertEquals("today", ports.carData.queries.single().period)
        assertEquals(2, json(result).getJSONArray("fields").length())

        ports.carData.failure = PortFailure.NOT_FOUND
        assertEquals(
            "not_found",
            tool.execute(validatedArgs(tool, """{"query":"recent_trips"}"""), scope.context()).status,
        )
        ports.carData.failure = PortFailure.UNSUPPORTED
        assertEquals(
            "unsupported",
            tool.execute(validatedArgs(tool, """{"query":"consumption"}"""), scope.context()).status,
        )
        ports.carData.failure = PortFailure.TIMEOUT
        val timeout = tool.execute(validatedArgs(tool, """{"query":"charges"}"""), scope.context())
        assertEquals("timeout", timeout.status)
        assertEquals(null, timeout.hint)
    }

    @Test
    fun `log_charge without a place logs plainly and with a place flags place_stored false`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = LogChargeTool(ports.carData)

        val plain = tool.execute(validatedArgs(tool, """{"kwh":12.5}"""), scope.context())
        assertEquals("logged", plain.status)
        assertFalse(json(plain).has("place_stored"))

        val placed = tool.execute(
            validatedArgs(tool, """{"kwh":12.5,"place":"Home"}"""),
            scope.context(),
        )
        assertEquals("logged", placed.status)
        assertFalse(json(placed).getBoolean("place_stored"))
        assertTrue(placed.hint.orEmpty().contains("no place field"))
    }

    @Test
    fun `log_charge an unparseable when is rejected as not saved`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        ports.carData.failure = PortFailure.UNSUPPORTED
        val tool = LogChargeTool(ports.carData)

        val result = tool.execute(
            validatedArgs(tool, """{"kwh":10.0,"when":"last friday-ish"}"""),
            scope.context(),
        )

        assertEquals("failed", result.status)
        assertFalse(result.ok)
        assertTrue(result.hint.orEmpty().contains("was not saved"))
    }

    @Test
    fun `log_charge schema requires kwh`() {
        val ports = FakePorts()
        val tool = LogChargeTool(ports.carData)
        val outcome = ToolValidator.validate(tool.schema, """{"cost":3.0}""")
        assertTrue(outcome is ValidationResult.Invalid)
    }
}

/** A [SystemPort] whose every detail is the ambiguous-apps sentinel. */
private class AmbiguousSystemPort : SystemPort {
    override suspend fun perform(request: SystemRequest): SystemOutcome =
        SystemOutcome.Done(detail = "ambiguous_apps:Maps|Music|Mail")
}

/** An [AutomationPort] whose run always reports the confirmation-pending sentinel. */
private class ConfirmingAutomationPort : AutomationPort {
    override suspend fun list(): AutomationListOutcome = AutomationListOutcome.Rules(emptyList())

    override suspend fun run(id: String): AutomationOutcome =
        AutomationOutcome.Done(detail = "confirmation_required")

    override suspend fun setEnabled(id: String, enabled: Boolean): AutomationOutcome =
        AutomationOutcome.Done(detail = "unused")

    override suspend fun builderGuide(): AutomationGuideOutcome =
        AutomationGuideOutcome.Guide(text = "unused", savedPlaces = emptyList())

    override suspend fun create(specJson: String): AutomationOutcome =
        AutomationOutcome.Done(detail = "unused")
}
