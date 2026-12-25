package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteStatusService
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4.2 tool surface: `route_status` reports `destination_known` derived from the destination
 * itself, omits `destination` when the navigator does not expose it (INV-308), and carries the
 * `not_exposed_by_navigator` reason plus the verbatim do-not-guess hint.
 */
class RouteStatusDestinationTest {

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private suspend fun execute(ports: FakePorts): com.bydmate.app.assistant.tools.ToolResult {
        val tool = RouteStatusTool(ports.routeStatus)
        return tool.execute(validatedArgs(tool, """{}"""), ScopeFixture().context())
    }

    @Test
    fun `a known destination reports destination_known true with no reason and no hint`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(ActiveRoute(destination = "Home street", eta = "14:15"))

        val result = execute(ports)
        val body = json(result)

        assertEquals("Home street", body.getString("destination"))
        assertTrue(body.getBoolean("destination_known"))
        assertFalse("no reason when the destination is known: $body", body.has("destination_reason"))
        assertNull("no hint when the destination is known", result.hint)
    }

    @Test
    fun `an unknown destination is omitted with destination_known false the reason and the hint`() = runTest {
        val ports = FakePorts()
        ports.routeStatus.showRoute(
            ActiveRoute(
                destination = null,
                destinationReason = "not_exposed_by_navigator",
                eta = "14:15",
                remainingMin = 9,
            ),
        )

        val result = execute(ports)
        val body = json(result)

        assertFalse("destination omitted, never fabricated: $body", body.has("destination"))
        assertFalse(body.getBoolean("destination_known"))
        assertEquals("not_exposed_by_navigator", body.getString("destination_reason"))
        assertEquals(
            "Google Maps does not expose the destination of a route started in Maps; " +
                "ask the driver if it matters.",
            result.hint,
        )
        assertEquals("the rest of the route is still reported", "14:15", body.getString("eta"))
        assertEquals(9, body.getInt("remaining_min"))
    }

    @Test
    fun `a null destination without a reason still reports destination_known false and no hint`() = runTest {
        // The tool derives knowledge from the destination itself; the hint follows only the reason.
        val ports = FakePorts()
        ports.routeStatus.showRoute(ActiveRoute(destination = null, destinationReason = null))

        val result = execute(ports)
        val body = json(result)

        assertFalse(body.has("destination"))
        assertFalse(body.getBoolean("destination_known"))
        assertFalse(body.has("destination_reason"))
        assertNull(result.hint)
    }

    @Test
    fun `a route started by hand in Maps reports the captured destination as known`() = runTest {
        val now = 1_700_000_000_000L
        NavGuidanceHub.reset()
        try {
            NavGuidanceHub.sightGoogleDestination("Dam 1", now)
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(arrivalTime = "14:15", source = "google_notification"),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = now,
            )
            val service = RouteStatusService(
                NavigationStateStore(),
                mockk<RangeAssessor>(),
                NavigationEventSink { },
                backgroundScope,
            )
            service.nowMs = { now }
            val tool = RouteStatusTool(service)

            val body = json(tool.execute(validatedArgs(tool, """{}"""), ScopeFixture().context()))

            assertEquals("Dam 1", body.getString("destination"))
            assertTrue(body.getBoolean("destination_known"))
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `the description states the destination is omitted when Maps does not expose it`() {
        val tool = RouteStatusTool(FakePorts().routeStatus)
        assertTrue(tool.description.contains("destination (omitted when Maps does not expose it)"))
        assertTrue(tool.description.contains("destination_known:false with destination_reason"))
        assertTrue(tool.description.length <= 600)
    }
}
