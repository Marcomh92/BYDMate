package com.bydmate.app.assistant

import android.content.Context
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeContactsPort
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeSavedPlacesPort
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.services.RouteStarter
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase B Stage C integration (B1/B2): the real `NavigateTool` wired to the real
 * `RouteStarter` (mocked leaf providers/geocode, fake travel time), driven through validated
 * tool arguments exactly as the engine's executor would.
 *
 * `NavigateToolsTest` pins the tool against a stub launcher and `NavigationServicesTest` pins
 * the starter alone; neither proves the composition — approximate/hint shaping on top of the
 * starter's launch and tracked-state commit, the tool's post-launch deadline bounding the
 * starter's assessment budget, nor that an ambiguous free text never reaches a provider
 * execution through the real resolve delegation. The fixture therefore runs the starter on
 * the same real clock `NavigateTool` takes its deadline from; the budget test additionally
 * parks the starter clock 8.8 s past the tool's start so only ~700 ms of the tool's 9.5 s
 * post-launch window remains — a 1.5 s estimate then misses the budget, whereas a missing
 * deadline (the starter's 2 s fallback) would let it through and the ETA would appear.
 *
 * Adversary angles: a no-house-number text silently launching to the first candidate, a slow
 * range estimate after launch duplicating the provider start or inventing ETA fields in the
 * tool JSON, a text-only start losing its approximate hint or its committed coordinates, and
 * a `via` stop forwarded as raw text instead of geocoded coordinates.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhaseBNavigationIntegrationTest {

    private class Fixture(scope: CoroutineScope, language: VoiceLanguage? = null) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val geocode: GeocodeChain = mockk()
        val travelTime = FakeTravelTimePort()
        val memory = FakeMemoryPort()
        val state = NavigationStateStore()
        val commands = mutableListOf<NavigationCommand>()

        val starter = RouteStarter(
            context = mockk<Context>(relaxed = true),
            resolver = resolver,
            googleMaps = googleMaps,
            googlePackages = googlePackages,
            state = state,
            launcher = launcher,
            navigatorApps = FakeNavigatorAppsPort(),
            geocode = geocode,
            travelTime = travelTime,
            memory = memory,
            events = { _ -> },
            scope = scope,
        ).apply {
            // Same real-clock domain as NavigateTool's System.currentTimeMillis() deadline;
            // a frozen foreign epoch would leave the tool deadline unable to bind the budget.
            nowMs = { System.currentTimeMillis() }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
        }

        val tool: NavigateTool = NavigateTool(
            starter,
            memory,
            FakeSavedPlacesPort(places = emptyList()),
            FakeContactsPort(),
            AssistantSettings(
                if (language == null) {
                    FakeSharedPreferences()
                } else {
                    FakeSharedPreferences().seed(VoiceLanguage.PREF_KEY, language.code)
                },
            ),
        )

        init {
            every { googleMaps.id } returns GoogleMapsNavigationProvider.ID
            every { googleMaps.capabilities } returns NavigationCapabilities(
                canStart = true,
                canAddStop = true,
                canManageRoute = true,
                canObserveGuidance = true,
            )
            every { resolver.resolve() } returns googleMaps
            every { resolver.chosen() } returns RouteNavigatorUris.GOOGLE
            every { googlePackages.installedPackages() } returns listOf("com.google.android.apps.maps")
            every { launcher.launch(any(), any()) } returns true
            coEvery { googleMaps.execute(any()) } coAnswers {
                val command = firstArg<NavigationCommand>()
                commands += command
                // Like the real provider, a started route registers itself in the state
                // store; the starter then relabels it and commits re-geocoded coordinates.
                if (command is NavigationCommand.Start) {
                    state.set(
                        NavigationStateStore.Route(
                            providerId = GoogleMapsNavigationProvider.ID,
                            destination = command.destination,
                            waypoints = command.waypoints,
                            startedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
                NavigationResult.Ok("ok")
            }
        }
    }

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    @Test
    fun `ambiguous free text without a house number returns multiple through the real starter and launches nothing`() = runTest {
        val f = Fixture(backgroundScope)
        coEvery { f.geocode.resolve(any()) } returns AddressResolveOutcome.Candidates(
            candidates = listOf(
                AddressCandidate(formatted = "Kerkstraat, Haarlem", lat = 52.387, lon = 4.646),
                AddressCandidate(formatted = "Kerkstraat, Amsterdam", lat = 52.374, lon = 4.899),
            ),
            backend = "google-geocoder",
        )
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Kerkstraat"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("multiple", body.getString("status"))
        assertEquals(2, body.getInt("total_found"))
        assertEquals(2, body.getJSONArray("matches").length())
        assertTrue("no provider execution for an ambiguous text", f.commands.isEmpty())
        assertEquals("no route is tracked", null, f.state.current())
        assertEquals("both candidates are registered for the follow-up pick", 2, scope.entities.all().size)
    }

    @Test
    fun `text-only start through the tool reports approximate with its hint and commits the re-geocoded coordinates`() = runTest {
        val f = Fixture(backgroundScope)
        coEvery { f.geocode.resolve(any()) } returns AddressResolveOutcome.Unresolved
        // D3.5: the re-geocode commits only at HOUSE/STREET precision — a street-level
        // anchor for the town text is precise enough to arm the arrival gate.
        coEvery { f.geocode.anchor(any()) } returns RouteAnchor(
            lat = 52.420,
            lon = 4.608,
            precision = AddressPrecision.STREET,
        )
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Dorpsstraat Bloemendaal"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertTrue("a text-only start is approximate", body.getBoolean("approximate"))
        assertTrue(
            "the hint names what was used, was: ${body.optString("hint")}",
            body.getString("hint").contains("Dorpsstraat Bloemendaal"),
        )
        val start = f.commands.single() as NavigationCommand.Start
        assertTrue(
            "the provider received the spoken text, was: ${start.destination}",
            start.destination.contains("Dorpsstraat"),
        )
        val tracked = f.state.current()
        assertNotNull("the started route is tracked", tracked)
        assertEquals(
            "the post-launch re-geocode commits coordinates onto the tracked route",
            52.420,
            tracked?.destinationLat ?: -1.0,
            0.0,
        )
    }

    // D3.5 negative companion: an AREA-precision re-geocode must NOT commit coordinates
    // onto the tracked route (a town-centre point can never arm the 80 m arrival gate),
    // while the approximate/hint outcome of the text-only start stays unchanged.
    @Test
    fun `text-only start with an area precision re-geocode keeps the destination label but commits no coordinates`() = runTest {
        val f = Fixture(backgroundScope)
        coEvery { f.geocode.resolve(any()) } returns AddressResolveOutcome.Unresolved
        coEvery { f.geocode.anchor(any()) } returns RouteAnchor(
            lat = 52.420,
            lon = 4.608,
            precision = AddressPrecision.AREA,
        )
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Dorpsstraat Bloemendaal"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertTrue("a text-only start is approximate", body.getBoolean("approximate"))
        assertTrue(
            "the hint names what was used, was: ${body.optString("hint")}",
            body.getString("hint").contains("Dorpsstraat Bloemendaal"),
        )
        val tracked = f.state.current()
        assertNotNull("the started route is tracked", tracked)
        assertNull(
            "an AREA re-geocode leaves the anchor coordinates unset",
            tracked?.destinationLat,
        )
        assertNull(tracked?.destinationLon)
        assertTrue(
            "the destination label is kept, was: ${tracked?.destination}",
            tracked?.destination?.contains("Dorpsstraat") == true,
        )
    }

    @Test
    fun `assessment past the tool deadline budget is omitted but launches exactly once through the tool`() = runTest {
        val f = Fixture(backgroundScope)
        // An exact coordinate match under the converged D3.4 rule is a HOUSE-precision
        // resolution: a weaker precision on a house-number query would route by text and
        // never reach the assessment budget this test exists to pin.
        coEvery { f.geocode.resolve(any()) } returns AddressResolveOutcome.Resolved(
            destination = RouteDestination.Coordinates(
                lat = 52.387,
                lon = 4.646,
                label = "Kerkstraat 12, Haarlem",
            ),
            backend = "google-geocoder",
            precision = AddressPrecision.HOUSE,
        )
        // 1.5 s estimate: inside the starter's 2 s fallback budget, outside the ~700 ms
        // left of the tool's post-launch deadline once the starter clock is parked 8.8 s
        // past the tool start below. If NavigateTool stopped sending the deadline, the
        // fallback would apply and the ETA would appear — failing the assertions.
        f.travelTime.delayMs = 1_500L
        val toolStartApprox = System.currentTimeMillis()
        f.starter.nowMs = { toolStartApprox + 8_800L }
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Kerkstraat 12 Haarlem"}"""),
            scope.context(),
        )

        val body = json(result)
        assertEquals("started", body.getString("status"))
        assertFalse("an exact coordinate match is not approximate", body.has("approximate"))
        assertFalse("the over-budget eta is omitted, never invented", body.has("eta_min"))
        assertFalse(body.has("arrival_battery_pct"))
        assertEquals("exactly one provider start despite the slow estimate", 1, f.commands.size)
        assertEquals("the estimate was attempted once, inside the post-launch budget", 1, f.travelTime.requests.size)
    }

    // D2.3 legs (the fixture starter's default strategy): the via stop resolves through the
    // same chain, then guidance launches to that stop alone — the provider never sees
    // waypoints next to a guidance start. Under the D3.4 text-routing rule both house-number
    // queries matched below HOUSE precision route by their original text, so the provider
    // receives the via query as spoken and the plan labels follow the query texts.
    @Test
    fun `via stops resolve through the same chain and legs launches to the first stop`() = runTest {
        val f = Fixture(backgroundScope)
        coEvery { f.geocode.resolve(any()) } coAnswers {
            val query = firstArg<String>()
            when {
                "Kerkstraat" in query -> AddressResolveOutcome.Resolved(
                    destination = RouteDestination.Coordinates(
                        lat = 52.387,
                        lon = 4.646,
                        label = "Kerkstraat 12, Haarlem",
                    ),
                    backend = "google-geocoder",
                )
                "Stationsplein" in query -> AddressResolveOutcome.Resolved(
                    destination = RouteDestination.Coordinates(
                        lat = 52.378,
                        lon = 4.900,
                        label = "Stationsplein 11, Amsterdam",
                    ),
                    backend = "google-geocoder",
                )
                else -> AddressResolveOutcome.Unresolved
            }
        }
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Kerkstraat 12 Haarlem","via":["Stationsplein 11 Amsterdam"]}"""),
            scope.context(),
        )

        assertEquals("started", result.status)
        val start = f.commands.single() as NavigationCommand.Start
        assertEquals(
            "legs guidance starts at the via stop's routed text (D3.4 below-HOUSE match)",
            "Stationsplein 11 Amsterdam",
            start.destination,
        )
        assertEquals("a guidance start carries no waypoints (D2.1)", emptyList<String>(), start.waypoints)
        val body = json(result)
        assertEquals("legs", body.getString("mode"))
        assertEquals("Stationsplein 11 Amsterdam", body.getString("guiding_to"))
        assertTrue("text-routed stops report approximate", body.getBoolean("approximate"))
        assertFalse(body.getBoolean("relaunched"))
        assertEquals("Kerkstraat 12 Haarlem", f.state.current()?.destination)
        assertEquals("Stationsplein 11 Amsterdam", f.state.current()?.currentTarget?.label)
        assertEquals(listOf("Kerkstraat 12 Haarlem"), f.state.current()?.remainingStops?.map { it.label })
    }

    // --- M2: Home/Work keyword language scope through DestinationResolver wiring ---

    @Test
    fun `M2 Casa with a Spanish voice language addresses the home slot`() = runTest {
        val f = Fixture(backgroundScope, language = VoiceLanguage.ES)
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Casa"}"""),
            scope.context(),
        )

        assertEquals("home_not_set", result.status)
        assertTrue("Casa in Spanish must not launch to a place search", f.commands.isEmpty())
    }

    @Test
    fun `M2 Casa with an English voice language is a free-text place, not the home slot`() = runTest {
        val f = Fixture(backgroundScope, language = VoiceLanguage.EN)
        coEvery { f.geocode.resolve(any()) } returns AddressResolveOutcome.Unresolved
        coEvery { f.geocode.anchor(any()) } returns RouteAnchor(lat = 52.420, lon = 4.608)
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Casa"}"""),
            scope.context(),
        )

        assertEquals("started", result.status)
        val start = f.commands.single() as NavigationCommand.Start
        assertTrue(
            "the provider received the spoken text, was: ${start.destination}",
            start.destination.contains("Casa"),
        )
    }

    @Test
    fun `M2 Werk with a Dutch voice language addresses the work slot`() = runTest {
        val f = Fixture(backgroundScope, language = VoiceLanguage.NL)
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Werk"}"""),
            scope.context(),
        )

        assertEquals("work_not_set", result.status)
        assertTrue("Werk in Dutch must not launch to a place search", f.commands.isEmpty())
    }

    @Test
    fun `M2 Eve with a Turkish voice language addresses the home slot`() = runTest {
        val f = Fixture(backgroundScope, language = VoiceLanguage.TR)
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"Eve"}"""),
            scope.context(),
        )

        assertEquals("home_not_set", result.status)
        assertTrue("Eve in Turkish must not launch to a place search", f.commands.isEmpty())
    }

    @Test
    fun `M2 canonical home addresses the slot in any voice language`() = runTest {
        val f = Fixture(backgroundScope, language = VoiceLanguage.DE)
        val scope = ScopeFixture()

        val result = f.tool.execute(
            validatedArgs(f.tool, """{"to":"home"}"""),
            scope.context(),
        )

        assertEquals("home_not_set", result.status)
        assertTrue(f.commands.isEmpty())
    }
}
