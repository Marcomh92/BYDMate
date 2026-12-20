package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.capabilities.navigation.TravelTimeTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** navigate, travel_time and route_status result shapes and resolution order (Section 4.13). */
class NavigateToolsTest {

    private companion object {
        /**
         * NavigateTool's post-launch deadline offset: its 10 s tool timeout minus the 500 ms
         * post-launch safety margin. The deadline test below pins the launch request to this
         * offset from the execute start, so a timeout/margin change must update it here.
         */
        const val POST_LAUNCH_DEADLINE_OFFSET_MS = 9_500L
    }

    private val settings = AssistantSettings(FakeSharedPreferences())

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun navigateTool(ports: FakePorts) =
        NavigateTool(ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings)

    /** [NavigateTool] whose Home/Work keyword matching runs in [language]. */
    private fun navigateTool(ports: FakePorts, language: VoiceLanguage) =
        NavigateTool(
            ports.routeLauncher,
            ports.memory,
            ports.savedPlaces,
            ports.contacts,
            AssistantSettings(FakeSharedPreferences().seed(VoiceLanguage.PREF_KEY, language.code)),
        )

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

    // --- C4.5 routing precedence (round-3 fix): only an exact saved-place name outranks a
    // localized Home/Work keyword; a contains-only match never hijacks the slot. ---

    @Test
    fun `exact saved place named like a keyword wins over the slot`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        ports.savedPlaces.places = listOf(SavedPlace(id = 1L, name = "Casa", address = "Casa street", lat = 51.0, lon = 5.0))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"casa"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals("the exact saved place wins", 51.0, destination.lat, 1e-9)
        assertEquals("Casa", destination.label)
    }

    @Test
    fun `exact saved place named Office wins over the work slot`() = runTest {
        val ports = FakePorts()
        ports.seedWork()
        ports.savedPlaces.places = listOf(SavedPlace(id = 2L, name = "Office", address = "Office lane 1", lat = 51.0, lon = 5.0))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"office"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals("the exact saved place wins over the spoken work keyword", 51.0, destination.lat, 1e-9)
        assertEquals("Office", destination.label)
    }

    @Test
    fun `contains-only saved places do not hijack localized home and work keywords`() = runTest {
        val dom = "\u0434\u043E\u043C"
        val domodedovo = "\u0414\u043E\u043C\u043E\u0434\u0435\u0434\u043E\u0432\u043E"
        val isWord = "i\u015F"
        val isMerkezi = "\u0130\u015F Merkezi"
        // input, saved place merely containing the input, slot labellised home/work.
        // M2 language scope: each keyword only beats the contains-match in its own
        // voice language (plus English), so every case runs in that language; under
        // another language the same word is just a place name and the contains-match
        // would legitimately win instead.
        val cases = listOf(
            Triple("casa", "Casablanca", "home"),
            Triple(dom, domodedovo, "home"),
            Triple("office", "Office park", "work"),
            Triple("werk", "Werkplaats", "work"),
            Triple(isWord, isMerkezi, "work"),
        )
        val languages = mapOf(
            "casa" to VoiceLanguage.ES,
            dom to VoiceLanguage.RU,
            "office" to VoiceLanguage.EN,
            "werk" to VoiceLanguage.NL,
            isWord to VoiceLanguage.TR,
        )
        for ((input, savedName, slot) in cases) {
            val ports = FakePorts()
            if (slot == "home") ports.seedHome() else ports.seedWork()
            ports.savedPlaces.places = listOf(
                SavedPlace(id = 9L, name = savedName, address = "Far away 1", lat = 51.0, lon = 5.0),
            )
            val tool = navigateTool(ports, languages.getValue(input))
            val args = JSONObject().put("to", input).toString()

            val result = tool.execute(validatedArgs(tool, args), ScopeFixture().context())

            assertEquals("input=$input status", "started", result.status)
            val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
            val expectedLat = if (slot == "home") 52.387 else 52.385
            assertEquals("input=$input must reach the $slot slot, not $savedName", expectedLat, destination.lat, 1e-9)
            assertTrue(
                "input=$input label must name the slot: ${destination.label}",
                destination.label.startsWith(if (slot == "home") "Home" else "Work"),
            )
        }
    }

    @Test
    fun `canonical home word wins over an exact saved place named Home`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        ports.savedPlaces.places = listOf(SavedPlace(id = 1L, name = "Home", address = "Elsewhere 1", lat = 51.0, lon = 5.0))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals("canonical home addresses the slot", 52.387, destination.lat, 1e-9)
    }

    @Test
    fun `contains-only saved place still resolves when the input is no keyword`() = runTest {
        val ports = FakePorts()
        ports.savedPlaces.places = listOf(SavedPlace(id = 3L, name = "Home Gym", address = "Gym street 2", lat = 51.5, lon = 5.5))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"gym"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals(51.5, destination.lat, 1e-9)
        assertEquals("Home Gym", destination.label)
    }

    @Test
    fun `localized spoken home form resolves the slot when no saved place matches`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        ports.savedPlaces.places = emptyList()
        val tool = navigateTool(ports)
        val args = JSONObject().put("to", "\u0434\u043E\u043C\u043E\u0439").toString()

        val result = tool.execute(validatedArgs(tool, args), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals(52.387, destination.lat, 1e-9)
    }

    @Test
    fun `navigate to raw coordinates is unchanged by saved places and slots`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        ports.savedPlaces.places = listOf(SavedPlace(id = 1L, name = "52", address = "Nowhere", lat = 51.0, lon = 5.0))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"52.37, 4.89"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals(52.37, destination.lat, 1e-9)
        assertEquals(4.89, destination.lon, 1e-9)
        assertEquals("52.37, 4.89", destination.label)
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

    // --- B1 approximate starts and via attribution (B-NAV) ---

    /** Launcher stub whose resolution outcome each test sets; echoes the request flag back. */
    private class StubLauncher(var resolveOutcome: AddressResolveOutcome) : RouteLauncherPort {
        val launches = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome = resolveOutcome

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            launches += request
            return RouteLaunchOutcome.Started(
                provider = "google_maps",
                destination = request.destination.label,
                approximate = request.approximate,
            )
        }
    }

    @Test
    fun `text only start reports approximate with a hint naming the address and passes a deadline`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)
        val beforeMs = System.currentTimeMillis()

        val result = tool.execute(validatedArgs(tool, """{"to":"Zwartewaterplein"}"""), scope.context())
        val afterMs = System.currentTimeMillis()

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertTrue("text the navigator must resolve is approximate", body.getBoolean("approximate"))
        val hint = body.getString("hint")
        assertTrue(hint, hint.contains("approximate destination"))
        assertTrue(hint, hint.contains("the address \"Zwartewaterplein\""))
        val launch = ports.routeLauncher.launches.single()
        assertTrue(launch.destination is RouteDestination.Text)
        assertTrue(launch.approximate)
        val deadline = launch.postLaunchDeadlineMs
        assertNotNull("the tool must bound post-launch enrichment", deadline)
        // The window assumes the wall clock does not step backwards during this synchronous
        // fake launch; NavigateTool reads System.currentTimeMillis() directly (no clock seam).
        assertTrue(
            "deadline $deadline within [now+$POST_LAUNCH_DEADLINE_OFFSET_MS] window",
            deadline!! in beforeMs + POST_LAUNCH_DEADLINE_OFFSET_MS..afterMs + POST_LAUNCH_DEADLINE_OFFSET_MS,
        )
    }

    @Test
    fun `exact coordinate start carries no approximate flag or hint`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"52.37,4.899"}"""), scope.context())

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertFalse("exact coordinates are not approximate", body.has("approximate"))
        assertFalse("no hint on an exact start", body.has("hint"))
        assertFalse(ports.routeLauncher.launches.single().approximate)
    }

    @Test
    fun `named place ref with coordinates and saved home carry no approximate flag or hint`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = putPlace(scope)
        val tool = navigateTool(ports)

        val byRef = json(tool.execute(validatedArgs(tool, """{"to":"${ref.value}"}"""), scope.context()))
        assertEquals("started", byRef.getString("status"))
        assertFalse("place ref with coordinates", byRef.has("approximate"))
        assertFalse(byRef.has("hint"))

        ports.seedHome()
        val byHome = json(tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context()))
        assertEquals("started", byHome.getString("status"))
        assertFalse("saved home with coordinates", byHome.has("approximate"))
        assertFalse(byHome.has("hint"))
        assertFalse(ports.routeLauncher.launches.last().approximate)
    }

    @Test
    fun `place ref without coordinates starts approximate with a hint naming its address`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = scope.entities.allocate(EntityKind.PLACE)
        scope.entities.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake-places", scope.turnId),
                name = "Koffiehuis",
                address = "Damrak 1, Amsterdam",
                lat = null,
                lon = null,
            ),
        )
        val tool = navigateTool(ports)

        val body = json(tool.execute(validatedArgs(tool, """{"to":"${ref.value}"}"""), scope.context()))

        assertEquals("started", body.getString("status"))
        assertTrue("a ref whose address is only text stays approximate", body.getBoolean("approximate"))
        val hint = body.getString("hint")
        assertTrue(hint, hint.contains("approximate destination"))
        assertTrue(hint, hint.contains("the address \"Damrak 1, Amsterdam\""))
        val launch = ports.routeLauncher.launches.single()
        assertTrue(launch.approximate)
        val destination = launch.destination as RouteDestination.Text
        assertEquals("Damrak 1, Amsterdam", destination.query)
        assertEquals("Koffiehuis", destination.label)
    }

    @Test
    fun `address only home slot starts approximate with a hint naming the address`() = runTest {
        val ports = FakePorts()
        ports.memory.seedSlot(PlaceSlot(label = "home", address = "Kerkstraat 12, Haarlem"))
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val body = json(tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context()))

        assertEquals("started", body.getString("status"))
        assertTrue("an address-only slot stays approximate", body.getBoolean("approximate"))
        val hint = body.getString("hint")
        assertTrue(hint, hint.contains("approximate destination"))
        assertTrue(hint, hint.contains("the address \"Kerkstraat 12, Haarlem\""))
        val launch = ports.routeLauncher.launches.single()
        assertTrue(launch.approximate)
        val destination = launch.destination as RouteDestination.Text
        assertEquals("Kerkstraat 12, Haarlem", destination.query)
        assertEquals("Home · Kerkstraat 12, Haarlem", destination.label)
    }

    @Test
    fun `street level resolved match reports approximate with a hint naming the match`() = runTest {
        val launcher = StubLauncher(
            AddressResolveOutcome.Resolved(
                destination = RouteDestination.Coordinates(52.38, 4.65, "Kerkstraat, Haarlem"),
                backend = "stub",
                approximate = true,
            ),
        )
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = NavigateTool(launcher, ports.memory, ports.savedPlaces, ports.contacts, settings)

        val result = tool.execute(validatedArgs(tool, """{"to":"Kerkstraat"}"""), scope.context())

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertTrue(body.getBoolean("approximate"))
        val hint = body.getString("hint")
        assertTrue(hint, hint.contains("the match \"Kerkstraat, Haarlem\""))
        assertTrue(launcher.launches.single().approximate)
    }

    @Test
    fun `exact resolved match from the chain carries no approximate flag or hint`() = runTest {
        val launcher = StubLauncher(
            AddressResolveOutcome.Resolved(
                destination = RouteDestination.Coordinates(52.387, 4.646, "Kerkstraat 12, Haarlem"),
                backend = "stub",
                approximate = false,
            ),
        )
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = NavigateTool(launcher, ports.memory, ports.savedPlaces, ports.contacts, settings)

        val result = tool.execute(validatedArgs(tool, """{"to":"Kerkstraat 12, Haarlem"}"""), scope.context())

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertFalse(body.has("approximate"))
        assertFalse(body.has("hint"))
        assertFalse(launcher.launches.single().approximate)
    }

    @Test
    fun `approximate hint names the second stop when only it is approximate`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(
                tool,
                """{"to":"52.37,4.899","via":["52.0,5.0","Zwartewaterplein"]}""",
            ),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertTrue(body.getBoolean("approximate"))
        val hint = body.getString("hint")
        assertTrue(hint, hint.contains("approximate stop"))
        assertTrue(hint, hint.contains("the stop \"Zwartewaterplein\""))
        assertFalse("the exact first stop must not be blamed: $hint", hint.contains("52.0,5.0"))
    }

    @Test
    fun `approximate destination and stop hint names both`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"Zwartewaterplein","via":["Jumbo Centrum"]}"""),
            scope.context(),
        )

        val hint = json(result).getString("hint")
        assertTrue(hint, hint.contains("approximate destination and stop"))
        assertTrue(hint, hint.contains("the address \"Zwartewaterplein\""))
        assertTrue(hint, hint.contains("the stop \"Jumbo Centrum\""))
    }

    @Test
    fun `ambiguous via stop returns multiple with refs and launches nothing`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"52.37,4.899","via":["ambiguous Kerkstraat"]}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("multiple", body.getString("status"))
        val matches = body.getJSONArray("matches")
        assertEquals(2, matches.length())
        assertEquals("a1", matches.getJSONObject(0).getString("ref"))
        assertEquals("a2", matches.getJSONObject(1).getString("ref"))
        assertTrue("no launch before the driver picks a stop", ports.routeLauncher.launches.isEmpty())
    }

    @Test
    fun `ambiguous second via stop still returns multiple and launches nothing`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(
                tool,
                """{"to":"52.37,4.899","via":["52.0,5.0","ambiguous Kerkstraat"]}""",
            ),
            scope.context(),
        )

        assertEquals("multiple", result.status)
        assertTrue(ports.routeLauncher.launches.isEmpty())
    }

    @Test
    fun `via stop resolves through the geocode chain to coordinates`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"to":"52.37,4.899","via":["Kerkstraat 12, Haarlem"]}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertFalse("a geocoded via stop is exact", body.has("approximate"))
        val via = ports.routeLauncher.launches.single().via.single()
        assertTrue("via went through resolution, not text passthrough: $via", via is RouteDestination.Coordinates)
        assertEquals("Kerkstraat 12, Haarlem", via.label)
    }

    @Test
    fun `navigate description sends business names to place_details within the 600 char budget`() {
        val tool = navigateTool(FakePorts())

        assertTrue(tool.description, tool.description.contains("place_details"))
        assertTrue(tool.description, tool.description.contains("business"))
        assertTrue(
            "description is ${tool.description.length} chars, budget 600",
            tool.description.length <= 600,
        )
    }

    @Test
    fun `travel_time estimates without starting a route`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        val scope = ScopeFixture()
        val tool = TravelTimeTool(ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings)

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
        val tool = TravelTimeTool(ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings)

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
