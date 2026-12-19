package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.capabilities.navigation.TravelTimeTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteMode
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** navigate, travel_time and route_status result shapes and resolution order (Section 4.13). */
class NavigateToolsTest {

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun navigateTool(ports: FakePorts) =
        NavigateTool(ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts)

    private fun putPlace(scope: ScopeFixture): EntityRef {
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
                openNow = true,
                closesAt = "22:00",
            ),
        )
        return ref
    }

    @Test
    fun `navigate to a place ref starts with a computed eta only`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = putPlace(scope)
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"${ref.value}"}"""), scope.context())

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertEquals("google_maps", body.getString("provider"))
        assertEquals(6, body.getInt("eta_min"))
        assertEquals("Albert Heijn Damrak", body.getString("destination"))
        assertEquals(1, ports.routeLauncher.launches.size)
        assertEquals(RouteMode.START, ports.routeLauncher.launches.single().mode)
    }

    @Test
    fun `navigate home without a slot asks for the address`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context())

        assertFalse(result.ok)
        assertEquals("home_not_set", result.status)
        assertTrue(json(result).getString("hint").contains("home address"))
        assertTrue(ports.routeLauncher.launches.isEmpty())
    }

    @Test
    fun `navigate home uses the saved slot coordinates`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context())

        assertEquals("started", result.status)
        assertEquals(24, json(result).getInt("eta_min"))
        val launch = ports.routeLauncher.launches.single()
        assertEquals("Home \u00b7 Kerkstraat 12, Haarlem", launch.destination.label)
    }

    @Test
    fun `navigate to a spoken address resolves through the geocoder`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12 in Haarlem"}"""),
            scope.context(),
        )

        assertEquals("started", result.status)
        assertTrue(ports.routeLauncher.resolveQueries.contains("Kerkstraat 12 in Haarlem"))
    }

    @Test
    fun `ambiguous spoken address returns multiple address refs`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"ambiguous Kerkstraat"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("multiple", body.getString("status"))
        val matches = body.getJSONArray("matches")
        assertEquals(2, matches.length())
        assertEquals("a1", matches.getJSONObject(0).getString("ref"))
        assertEquals("a2", matches.getJSONObject(1).getString("ref"))
        assertTrue("no launch before the driver picks", ports.routeLauncher.launches.isEmpty())
    }

    @Test
    fun `navigate by picked address ref starts the route`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)
        tool.execute(validatedArgs(tool, """{"to":"ambiguous Kerkstraat"}"""), scope.context())

        val result = tool.execute(validatedArgs(tool, """{"to":"a2"}"""), scope.context())

        assertEquals("started", result.status)
        assertEquals(1, ports.routeLauncher.launches.size)
    }

    @Test
    fun `navigate to a contact with an address starts the route`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        scope.entities.put(
            Entity.Contact(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("contact_details", "fake-contacts", scope.turnId),
                name = "Anna de Vries",
                lookupKey = "anna-de-vries",
                addresses = listOf("Prinsengracht 420, Amsterdam"),
            ),
        )
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"${ref.value}"}"""), scope.context())

        assertEquals("started", result.status)
        assertEquals(1, ports.routeLauncher.launches.size)
    }

    @Test
    fun `add stop without an active route fails honestly`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"add_stop"}"""),
            scope.context(),
        )

        assertEquals("no_active_route", result.status)
    }

    @Test
    fun `preview mode reports preview shown without eta`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"preview"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("preview_shown", body.getString("status"))
        assertFalse(body.has("eta_min"))
    }

    @Test
    fun `driver named app is honored only when installed`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val waze = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","app":"Waze"}"""),
            scope.context(),
        )
        assertEquals("started", waze.status)
        assertEquals("waze", json(waze).getString("provider"))

        val missing = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","app":"HereWeGo"}"""),
            scope.context(),
        )
        assertEquals("navigator_not_installed", missing.status)
    }

    @Test
    fun `launch failures map to statuses`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.failure = RouteLaunchFailure.LAUNCH_FAILED
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem"}"""),
            scope.context(),
        )
        assertEquals("launch_failed", result.status)
    }

    @Test
    fun `via stops resolve in order for a start`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","via":["Jumbo Centrum"]}"""),
            scope.context(),
        )

        assertEquals("started", result.status)
        assertEquals(1, ports.routeLauncher.launches.single().via.size)
        assertTrue(
            "via stop is the resolved Jumbo destination",
            ports.routeLauncher.launches.single().via.single().label.contains("Jumbo"),
        )
    }

    @Test
    fun `add stop with an active route starts the stop`() = runTest {
        val ports = FakePorts()
        ports.routeLauncher.activeRoute = true
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem","mode":"add_stop"}"""),
            scope.context(),
        )

        assertEquals("stop_added", result.status)
        assertEquals(1, ports.routeLauncher.launches.size)
        assertEquals(RouteMode.ADD_STOP, ports.routeLauncher.launches.single().mode)
    }

    @Test
    fun `travel_time estimates without starting a route`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        val scope = ScopeFixture()
        val tool = TravelTimeTool(ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context())

        val body = json(result)
        assertEquals("estimated", body.getString("status"))
        assertEquals(24, body.getInt("minutes"))
        assertTrue(body.getBoolean("range_ok"))
        assertTrue(ports.routeLauncher.launches.isEmpty())
    }

    @Test
    fun `travel_time rejects a malformed depart_at`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = TravelTimeTool(ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"home","depart_at":"soon"}"""),
            scope.context(),
        )
        assertEquals("invalid_args", result.status)
    }

    @Test
    fun `route_status reports inactive and active shapes`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = RouteStatusTool(ports.routeStatus)

        val inactive = tool.execute(validatedArgs(tool, """{}"""), scope.context())
        assertTrue(inactive.ok)
        assertEquals("inactive", json(inactive).getString("status"))
        assertFalse(json(inactive).getBoolean("active"))

        ports.routeStatus.showRoute()
        val active = tool.execute(validatedArgs(tool, """{}"""), scope.context())
        val body = json(active)
        assertEquals("active", body.getString("status"))
        assertTrue(body.getBoolean("active"))
        assertEquals("Albert Heijn Damrak", body.getString("destination"))
        assertEquals(6, body.getInt("remaining_min"))
        assertTrue(body.getBoolean("range_ok"))
    }
}
