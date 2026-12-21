package com.bydmate.app.assistant.capabilities

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteMode
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave B (D2.2-D2.6) result shapes of navigate/route_status: legs and native outcome fields,
 * the preview and needs-final-destination statuses with their verbatim hints, and the
 * plan-aware route_status payload. Split from NavigateToolsTest for the class-size budget.
 */
class NavigatePlanToolsTest {

    private val settings = AssistantSettings(FakeSharedPreferences())

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun navigateTool(ports: FakePorts) =
        NavigateTool(ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings)

    private companion object {
        const val NEEDS_FINAL_HINT =
            "Google Maps does not expose this route's destination. Ask the driver for the final " +
                "destination, then call navigate with mode=start, to=<final>, via=[<stop>]."
    }

    /** One `add_stop` against a launcher that refuses with NEEDS_FINAL_DESTINATION; asserts the shared shape. */
    private suspend fun addStopNeedsFinalDestination(
        ports: FakePorts,
        scope: ScopeFixture,
        to: String,
    ): JSONObject {
        ports.routeLauncher.failure = RouteLaunchFailure.NEEDS_FINAL_DESTINATION
        val tool = navigateTool(ports)
        val result = tool.execute(
            validatedArgs(tool, """{"to":"$to","mode":"add_stop"}"""),
            scope.context(),
        )
        val body = json(result)
        assertFalse(result.ok)
        assertEquals("needs_final_destination", body.getString("status"))
        assertEquals(NEEDS_FINAL_HINT, body.getString("hint"))
        return body
    }

    // D2.4: an unconfirmed native preview is preview_shown with the stop count and mode,
    // never a failure and never a claimed start, plus the verbatim tap-Start hint.
    @Test
    fun `native preview result reports stop_count mode and the tap start hint`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.previewStopCount = 2
        ports.routeLauncher.previewMode = "native"
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"preview"}"""),
            scope.context(),
        )

        val body = json(result)
        assertTrue(result.ok)
        assertEquals("preview_shown", body.getString("status"))
        assertEquals(2, body.getInt("stop_count"))
        assertEquals("native", body.getString("mode"))
        assertEquals(
            "The route with all stops is shown in Google Maps; tell the driver to tap Start.",
            body.getString("hint"),
        )
    }

    // D2.6: add_stop against guidance the app did not start refuses with the verbatim hint; a
    // stop resolved to a single address candidate also carries its reusable stop_ref.
    @Test
    fun `add stop without a tracked plan reports needs_final_destination with the verbatim hint`() = runTest {
        val ports = FakePorts()
        val body = addStopNeedsFinalDestination(ports, ScopeFixture(), "Kerkstraat 12, Haarlem")

        assertTrue("single resolved candidate registers a stop_ref: $body", body.has("stop_ref"))
        assertEquals("Kerkstraat 12, Haarlem", body.getString("stop"))
    }

    // D2.6 ref reuse: the registered ADDRESS entity carries the candidate's formatted text,
    // precision and backend provenance (no coordinates under text routing), and a follow-up
    // start naming the final destination resolves via=[stop_ref] back to the same stop text.
    @Test
    fun `needs_final_destination stop_ref resolves to the registered address and the follow-up reuses it`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val body = addStopNeedsFinalDestination(ports, scope, "Kerkstraat 12, Haarlem")

        val stopRef = EntityRef.parseOrNull(body.getString("stop_ref"))
        assertNotNull("stop_ref must parse as an entity ref: $body", stopRef)
        val entity = scope.entities.get(stopRef!!) as Entity.Address
        assertEquals("Kerkstraat 12, Haarlem", entity.formatted)
        // Text routing (D3.4): the house-number query matched below HOUSE precision routes by
        // its text, so the registered candidate carries no coordinates to reuse.
        assertNull("text-routed candidate keeps no latitude", entity.lat)
        assertNull("text-routed candidate keeps no longitude", entity.lon)
        assertEquals(AddressPrecision.UNKNOWN, entity.precision)
        assertEquals("fake-geocoder", entity.provenance.backend)

        ports.routeLauncher.failure = null
        val tool = navigateTool(ports)
        val followUp = tool.execute(
            validatedArgs(
                tool,
                """{"to":"Kerkstraat 12, Haarlem","mode":"start","via":["${stopRef.value}"]}""",
            ),
            scope.context(),
        )

        assertEquals("started", json(followUp).getString("status"))
        val request = ports.routeLauncher.launches.last()
        assertEquals(RouteMode.START, request.mode)
        assertEquals("Kerkstraat 12, Haarlem", request.destination.label)
        assertEquals(
            listOf(RouteDestination.Text("Kerkstraat 12, Haarlem", "Kerkstraat 12, Haarlem")),
            request.via,
        )
    }

    // D2.6 without a single address candidate (raw coordinates, Home slot, existing ref) the
    // refusal carries no stop_ref/stop: there is nothing new to register.
    @Test
    fun `needs_final_destination for raw coordinates carries no stop_ref`() = runTest {
        val body = addStopNeedsFinalDestination(FakePorts(), ScopeFixture(), "52.387,4.646")

        assertFalse("coordinates never register: $body", body.has("stop_ref"))
        assertFalse(body.has("stop"))
    }

    @Test
    fun `needs_final_destination for the home slot carries no stop_ref`() = runTest {
        val ports = FakePorts()
        ports.seedHome()

        val body = addStopNeedsFinalDestination(ports, ScopeFixture(), "home")

        assertFalse("a slot destination never registers: $body", body.has("stop_ref"))
        assertFalse(body.has("stop"))
    }

    @Test
    fun `needs_final_destination for an existing place ref carries no stop_ref`() = runTest {
        val scope = ScopeFixture()
        val ref = scope.entities.allocate(EntityKind.PLACE)
        scope.entities.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake-places", scope.turnId),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                lat = 52.374,
                lon = 4.899,
            ),
        )

        val body = addStopNeedsFinalDestination(FakePorts(), scope, ref.value)

        assertFalse("an existing ref never re-registers: $body", body.has("stop_ref"))
        assertFalse(body.has("stop"))
        assertNull(scope.entities.get(ref)?.let { it as? Entity.Address })
    }

    // D2.3/D2.5: a legs start with via exposes mode/guiding_to/relaunched and the legs hint.
    @Test
    fun `legs start with via reports mode guiding_to relaunched and the legs hint`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.startedMode = "legs"
        ports.routeLauncher.startedGuidingTo = "Stationsplein 11, Amsterdam"
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(
                tool,
                """{"to":"Kerkstraat 12, Haarlem","via":["Stationsplein 11 Amsterdam"]}""",
            ),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertEquals("legs", body.getString("mode"))
        assertEquals("Stationsplein 11, Amsterdam", body.getString("guiding_to"))
        assertFalse(body.getBoolean("relaunched"))
        assertTrue(
            "legs hint was: ${body.optString("hint")}",
            body.getString("hint").contains("guides one stop at a time"),
        )
    }

    // The legs hint is gated on a non-empty via: a (hypothetical) legs-mode result for a plain
    // single-destination start must not carry it.
    @Test
    fun `legs hint is absent when via is empty`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.startedMode = "legs"
        ports.routeLauncher.startedGuidingTo = "Kerkstraat 12, Haarlem"
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("legs", body.getString("mode"))
        assertFalse(
            "no legs hint without via stops: $body",
            body.optString("hint").contains("guides one stop at a time"),
        )
        assertTrue(
            "the only hint is the approximate-destination explanation for the text-routed " +
                "destination: $body",
            body.optString("hint")
                .startsWith("Navigation started with an approximate destination"),
        )
    }

    @Test
    fun `stop_added in legs mode reports relaunched false and the legs hint`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.activeRoute = true
        ports.routeLauncher.stopAddedMode = "legs"
        ports.routeLauncher.stopAddedGuidingTo = "Stop one"
        ports.routeLauncher.stopAddedRelaunched = false
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"add_stop"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("stop_added", body.getString("status"))
        assertEquals("legs", body.getString("mode"))
        assertEquals("Stop one", body.getString("guiding_to"))
        assertFalse(body.getBoolean("relaunched"))
        assertTrue(body.getString("hint").contains("guides one stop at a time"))
    }

    @Test
    fun `stop_added in native mode reports relaunched true without the legs hint`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.activeRoute = true
        ports.routeLauncher.stopAddedMode = "native"
        ports.routeLauncher.stopAddedGuidingTo = "Stop one"
        ports.routeLauncher.stopAddedRelaunched = true
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"add_stop"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("stop_added", body.getString("status"))
        assertEquals("native", body.getString("mode"))
        assertTrue(body.getBoolean("relaunched"))
        assertFalse("the legs hint belongs to legs mode only: $body", body.has("hint"))
    }

    // F9: plan-only fields are emitted only for Google plan results. A plain started result
    // (mode == null) omits relaunched even when the launcher flags a relaunch.
    @Test
    fun `started without a plan mode omits relaunched and mode`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.startedMode = null
        ports.routeLauncher.startedRelaunched = true
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertFalse("relaunched is a plan-only field: $body", body.has("relaunched"))
        assertFalse("mode is a plan-only field: $body", body.has("mode"))
    }

    @Test
    fun `stop_added without a plan mode omits relaunched and mode`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.activeRoute = true
        ports.routeLauncher.stopAddedMode = null
        ports.routeLauncher.stopAddedRelaunched = true
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"add_stop"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("stop_added", body.getString("status"))
        assertFalse("relaunched is a plan-only field: $body", body.has("relaunched"))
        assertFalse("mode is a plan-only field: $body", body.has("mode"))
        assertFalse("the legs hint belongs to legs-plan results: $body", body.has("hint"))
    }

    @Test
    fun `preview without a plan mode omits stop_count and mode`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.previewStopCount = 3
        ports.routeLauncher.previewMode = null
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"preview"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("preview_shown", body.getString("status"))
        assertFalse("stop_count is a plan-only field: $body", body.has("stop_count"))
        assertFalse("mode is a plan-only field: $body", body.has("mode"))
    }

    // D2.2: with a plan the payload names the current target, scopes ETA to the next stop and
    // lists the remaining stops, while the final destination stays in `destination`.
    @Test
    fun `route_status active with a plan reports current target eta scope and stops`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = RouteStatusTool(ports.routeStatus)
        ports.routeStatus.showRoute(
            ActiveRoute(
                destination = "Home street",
                eta = "14:15",
                remainingMin = 9,
                remainingKm = 4.2,
                stops = listOf("Stop two", "Home street"),
                currentTarget = "Stop one",
                etaScope = "next_stop",
            ),
        )

        val body = json(tool.execute(validatedArgs(tool, """{}"""), scope.context()))

        assertEquals("Home street", body.getString("destination"))
        assertTrue("D4.2: a known destination reports destination_known", body.getBoolean("destination_known"))
        assertFalse(body.has("destination_reason"))
        assertEquals("Stop one", body.getString("current_target"))
        assertEquals("next_stop", body.getString("eta_scope"))
        assertEquals("14:15", body.getString("eta"))
        assertEquals(9, body.getInt("remaining_min"))
        val stops = body.getJSONArray("stops")
        assertEquals(2, stops.length())
        assertEquals("Stop two", stops.getString(0))
        assertEquals("Home street", stops.getString(1))
    }

    @Test
    fun `route_status heading to the final destination carries no eta scope`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = RouteStatusTool(ports.routeStatus)
        ports.routeStatus.showRoute(
            ActiveRoute(destination = "Home street", currentTarget = "Home street"),
        )

        val body = json(tool.execute(validatedArgs(tool, """{}"""), scope.context()))

        assertEquals("Home street", body.getString("destination"))
        assertEquals("Home street", body.getString("current_target"))
        assertFalse("eta covers the final destination, no scope marker: $body", body.has("eta_scope"))
        assertFalse(body.has("stops"))
    }
}
