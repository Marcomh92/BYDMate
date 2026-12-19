package com.bydmate.app.assistant.services

import android.content.Context
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.TravelEstimate
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.NavigatorApp
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-U4 navigation services against mocked leaves and seams: range math honesty, travel-time
 * basis rules, RouteStarter's navigator honoring (AV-10), destination relabelling (INV-327),
 * shortcut fallback rules, the foreground event and route-status reads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // one suite per P3-U4 service family, sharing the RouteFixture wiring
class NavigationServicesTest {

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }

    // --- RangeAssessor ---

    private fun snapshot(evRangeKm: Int? = null, fuelRangeKm: Int? = null) = DiParsData(
        soc = 80, speed = 0, mileage = null, power = null, chargeGunState = null,
        maxBatTemp = null, avgBatTemp = 20, minBatTemp = null, chargingStatus = null,
        batteryCapacityKwh = null, totalElecConsumption = 1000.0, voltage12v = null,
        maxCellVoltage = null, minCellVoltage = null, exteriorTemp = null,
        gear = null, powerState = null, insideTemp = null, acStatus = null, acTemp = null,
        fanLevel = null, acCirc = null, doorFL = null, doorFR = null, doorRL = null,
        doorRR = null, windowFL = null, windowFR = null, windowRL = null, windowRR = null,
        sunroof = null, trunk = null, hood = null, seatbeltFL = null, lockFL = null,
        tirePressFL = null, tirePressFR = null, tirePressRL = null, tirePressRR = null,
        driveMode = null, workMode = null, autoPark = null, rain = null,
        lightLow = null, drl = null,
        evRangeKm = evRangeKm, fuelRangeKm = fuelRangeKm,
    )

    private fun fakeGate(data: DiParsData?) = object : VoiceGate {
        override fun isEnabled(): Boolean = true
        override fun vehicleSnapshot(): DiParsData? = data
        override fun ttsEnabled(): Boolean = true
    }

    private fun rangeAssessor(
        data: DiParsData?,
        kind: VehicleKind,
        estimate: RangeEstimate? = RangeEstimate(
            rangeKm = 200.0, avgKwhPer100 = 15.0, capacityKwh = 60.0, remainingKwh = 48.0,
        ),
    ): RangeAssessor {
        val calculator = mockk<RangeCalculator>()
        if (estimate != null) {
            coEvery {
                calculator.estimateDetailed(any(), any(), any())
            } returns estimate
        } else {
            coEvery {
                calculator.estimateDetailed(any(), any(), any())
            } throws IllegalStateException("no average yet")
        }
        val monitor = mockk<VehicleKindMonitor>()
        every { monitor.kind } returns MutableStateFlow(kind)
        return RangeAssessor(fakeGate(data), calculator, monitor)
    }

    @Test
    fun `electric verdict compares range with distance and derives arrival battery`() = runTest {
        val assessor = rangeAssessor(snapshot(), VehicleKind.EV)

        val verdict = assessor.forDistance(100.0)!!

        assertTrue(verdict.enough)
        assertEquals(100, verdict.reserveKm)
        assertFalse(verdict.lowReserve)
        // (48 - 100*15/100) / 60 * 100 = 55%
        assertEquals(55, verdict.arrivalBatteryPct)
    }

    @Test
    fun `out-of-range verdict is not enough and warns about low reserve`() = runTest {
        val assessor = rangeAssessor(snapshot(), VehicleKind.EV)

        val verdict = assessor.forDistance(250.0)!!

        assertFalse(verdict.enough)
        assertTrue(verdict.lowReserve)
        assertEquals(-50, verdict.reserveKm)
    }

    @Test
    fun `invalid distance and missing snapshot yield no verdict`() = runTest {
        val assessor = rangeAssessor(snapshot(), VehicleKind.EV)
        assertNull(assessor.forDistance(-1.0))
        assertNull(assessor.forDistance(Double.NaN))
        assertNull(assessor.forDistance(Double.POSITIVE_INFINITY))

        val noData = rangeAssessor(null, VehicleKind.EV)
        assertNull(noData.forDistance(10.0))
    }

    @Test
    fun `estimate failure yields no verdict instead of an invented range`() = runTest {
        val assessor = rangeAssessor(snapshot(), VehicleKind.EV, estimate = null)
        assertNull(assessor.forDistance(10.0))
    }

    @Test
    fun `hybrid verdict needs both dashboard ranges`() = runTest {
        val both = rangeAssessor(snapshot(evRangeKm = 60, fuelRangeKm = 400), VehicleKind.HYBRID)
        val verdict = both.forDistance(300.0)!!
        assertEquals(460, verdict.rangeKm)
        assertEquals(60, verdict.evRangeKm)
        assertEquals(400, verdict.fuelRangeKm)

        val partial = rangeAssessor(snapshot(evRangeKm = 60), VehicleKind.HYBRID)
        assertNull("a hybrid reporting only one range gets no verdict", partial.forDistance(10.0))
    }

    @Test
    fun `assessTrip scales the straight line by the road factor`() = runTest {
        val assessor = rangeAssessor(snapshot(), VehicleKind.EV)
        val origin = GeoFix(52.0, 5.0)
        val destination = GeoFix(52.0, 5.1)
        val straightKm = PlaceGeometry.distanceMeters(52.0, 5.0, 52.0, 5.1) / 1000.0

        val verdict = assessor.assessTrip(origin, destination)!!

        assertEquals(
            "verdict distance must be straight-line * 1.25, rounded",
            kotlin.math.round(straightKm * 1.25).toInt(),
            verdict.distanceKm,
        )
    }

    // --- LocationService ---

    @Test
    fun `location service validates the cached fix`() = runTest {
        val service = LocationService()

        service.fixProvider = { GeoFix(52.0, 5.0) }
        assertEquals(LocationOutcome.Fix(GeoFix(52.0, 5.0)), service.currentFix())

        service.fixProvider = { null }
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())

        service.fixProvider = { GeoFix(91.0, 5.0) }
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())

        service.fixProvider = { GeoFix(Double.NaN, 5.0) }
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())

        service.fixProvider = { throw IllegalStateException("cache down") }
        assertEquals(LocationOutcome.Failure(PortFailure.FAILED), service.currentFix())
    }

    // --- TravelTimeService ---

    private class TravelFixture(
        var fix: LocationOutcome = LocationOutcome.Fix(GeoFix(52.0, 5.0)),
    ) {
        val location = object : LocationPort {
            override suspend fun currentFix(): LocationOutcome = fix
        }
        val geocode: GeocodeChain = mockk()
        val travel: PlaceTravelTime = mockk()
        val assessor: RangeAssessor = mockk()
        val settings: AssistantSettings = mockk()
        val service = TravelTimeService(location, geocode, travel, assessor, settings)

        init {
            coEvery { settings.googleMapsApiKey() } returns ""
            coEvery { assessor.forDistance(any()) } returns null
        }
    }

    @Test
    fun `traffic-aware measurement supplies minutes and routed kilometers`() = runTest {
        val f = TravelFixture()
        coEvery { f.travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = 900, meters = 12_000, basis = TravelBasis.TRAFFIC_AWARE)

        val outcome = f.service.estimate(
            TravelTimeRequest(RouteDestination.Coordinates(52.0, 5.1, "Somewhere")),
        ) as TravelTimeOutcome.Estimate

        assertEquals(15, outcome.estimate.minutes)
        assertEquals(12.0, outcome.estimate.km!!, 1e-9)
    }

    @Test
    fun `unmeasured estimate degrades to straight-line kilometers times road factor and no minutes`() = runTest {
        val f = TravelFixture()
        coEvery { f.travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = 900, meters = 99_000, basis = TravelBasis.ESTIMATE)
        val straightKm = PlaceGeometry.distanceMeters(52.0, 5.0, 52.0, 5.1) / 1000.0

        val outcome = f.service.estimate(
            TravelTimeRequest(RouteDestination.Coordinates(52.0, 5.1, "Somewhere")),
        ) as TravelTimeOutcome.Estimate

        assertNull("minutes are never invented from a distance estimate", outcome.estimate.minutes)
        assertEquals(straightKm * 1.25, outcome.estimate.km!!, 0.06)
    }

    @Test
    fun `keyless travel never reports minutes even with a duration`() = runTest {
        val f = TravelFixture()
        coEvery { f.travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = 600, meters = 8_000, basis = TravelBasis.DISTANCE_UNKNOWN)

        val outcome = f.service.estimate(
            TravelTimeRequest(RouteDestination.Coordinates(52.0, 5.1, "Somewhere")),
        ) as TravelTimeOutcome.Estimate

        assertNull(outcome.estimate.minutes)
    }

    @Test
    fun `unresolved or ambiguous text destination is not_found`() = runTest {
        val f = TravelFixture()
        coEvery { f.geocode.resolve("Nowhere") } returns AddressResolveOutcome.Unresolved
        coEvery { f.geocode.resolve("Somewhere ambiguous") } returns
            AddressResolveOutcome.Candidates(emptyList(), "backend")

        assertEquals(
            TravelTimeOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.estimate(TravelTimeRequest(RouteDestination.Text("Nowhere", "Nowhere"))),
        )
        assertEquals(
            TravelTimeOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.estimate(
                TravelTimeRequest(RouteDestination.Text("Somewhere ambiguous", "Somewhere ambiguous")),
            ),
        )
    }

    @Test
    fun `location failure propagates verbatim`() = runTest {
        val f = TravelFixture(fix = LocationOutcome.Failure(PortFailure.NO_LOCATION))

        assertEquals(
            TravelTimeOutcome.Failure(PortFailure.NO_LOCATION),
            f.service.estimate(TravelTimeRequest(RouteDestination.Coordinates(52.0, 5.1, "X"))),
        )
    }

    // --- RouteStarter ---

    private class RouteFixture(scope: kotlinx.coroutines.CoroutineScope) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val geocode: GeocodeChain = mockk()
        val travelTime = FakeTravelTimePort()
        val memory = FakeMemoryPort()
        val navigatorApps = FakeNavigatorAppsPort()
        val state = NavigationStateStore()
        val events = mutableListOf<ConversationEvent>()
        val launchedUris = mutableListOf<Pair<String, String?>>()
        val starter = RouteStarter(
            context = mockk<Context>(relaxed = true),
            resolver = resolver,
            googleMaps = googleMaps,
            googlePackages = googlePackages,
            state = state,
            launcher = launcher,
            navigatorApps = navigatorApps,
            geocode = geocode,
            travelTime = travelTime,
            memory = memory,
            events = NavigationEventSink { event -> events += event },
            scope = scope,
        ).apply {
            nowMs = { NOW_MS }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
        }

        init {
            every { googleMaps.id } returns GoogleMapsNavigationProvider.ID
            every { googleMaps.capabilities } returns
                NavigationCapabilities(canStart = true, canAddStop = true, canManageRoute = true, canObserveGuidance = true)
            every { resolver.resolve() } returns googleMaps
            every { resolver.chosen() } returns RouteNavigatorUris.GOOGLE
            every { googlePackages.installedPackages() } returns
                listOf("com.google.android.apps.maps")
            every { launcher.launch(any(), any()) } answers {
                launchedUris += firstArg<String>() to secondArg<String?>()
                true
            }
        }

        fun googleExecutes(result: NavigationResult) {
            coEvery { googleMaps.execute(any()) } returns result
        }

        /** Stubs Google to succeed and returns the list its commands are recorded into. */
        fun captureGoogleCommands(): MutableList<NavigationCommand> {
            val commands = mutableListOf<NavigationCommand>()
            coEvery { googleMaps.execute(any()) } coAnswers {
                commands += firstArg<NavigationCommand>()
                NavigationResult.Ok("ok")
            }
            return commands
        }

        fun googleCapabilities(canStart: Boolean = true, canAddStop: Boolean = true) {
            every { googleMaps.capabilities } returns NavigationCapabilities(
                canStart = canStart,
                canAddStop = canAddStop,
                canManageRoute = true,
                canObserveGuidance = true,
            )
        }

        fun seedTrackedRoute(destination: String = "52.0,5.1") {
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = destination,
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                ),
            )
        }
    }

    @Test
    fun `google start with coordinates sends lat lon and relabels the tracked destination`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleExecutes(NavigationResult.Ok("started"))
        f.seedTrackedRoute()
        var command: NavigationCommand? = null
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            command = firstArg()
            NavigationResult.Ok("started")
        }

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        )

        val started = outcome as RouteLaunchOutcome.Started
        assertEquals("google_maps", started.provider)
        assertEquals("Home street", started.destination)
        assertEquals(24, started.assessment.etaMin)
        val start = command as NavigationCommand.Start
        assertEquals("52,5.1", start.destination)
        assertEquals(
            "tracked destination is relabelled for route_status and the route-ended event",
            "Home street",
            f.state.current()?.destination,
        )
    }

    @Test
    fun `google start with dropped waypoints still starts and warns`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleExecutes(NavigationResult.Degraded("waypoints_dropped_3", "manual hint"))

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("Some street address", "Some street address"),
                via = listOf(RouteDestination.Text("Stop one", "Stop one")),
            ),
        ) as RouteLaunchOutcome.Started

        assertEquals(
            listOf("3 stops did not fit in the navigation link and were not added"),
            outcome.warnings,
        )
    }

    @Test
    fun `named app that is not installed fails with navigator_not_installed`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Waze", packageName = RouteNavigatorUris.WAZE_PACKAGE),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                app = "yandex maps",
            ),
        )

        assertEquals(
            RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED),
            outcome,
        )
    }

    @Test
    fun `start with via forwards the mapped waypoints to the provider`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                via = listOf(
                    RouteDestination.Text("  Stop one  ", "Stop one"),
                    RouteDestination.Coordinates(52.2, 5.2, "Stop two"),
                ),
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        val start = commands.single() as NavigationCommand.Start
        assertEquals("52,5.1", start.destination)
        assertEquals(listOf("Stop one", "52.2,5.2"), start.waypoints)
    }

    @Test
    fun `named installed navigator by package is honored over the configured default`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                app = RouteNavigatorUris.YANDEX_PACKAGE,
            ),
        )

        val started = outcome as RouteLaunchOutcome.Started
        assertEquals("yandex_navi", started.provider)
        assertEquals("Home street", started.destination)
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
        val (uri, pkg) = f.launchedUris.single()
        assertNull("legacy providers launch unaddressed", pkg)
        assertTrue("legacy route uri carries the point: $uri", uri.contains("52") && uri.contains("5.1"))
        assertEquals(RouteNavigatorUris.YANDEX, f.state.current()?.providerId)
        assertEquals("Home street", f.state.current()?.destination)
    }

    @Test
    fun `named installed navigator by spoken alias is honored`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                app = "Yandex",
            ),
        )

        assertEquals("yandex_navi", (outcome as RouteLaunchOutcome.Started).provider)
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
    }

    @Test
    fun `named installed app without a known navigator package fails honestly`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Maps", packageName = "com.example.maps"),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                app = "Maps",
            ),
        )

        assertEquals(
            RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED),
            outcome,
        )
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
        assertTrue(f.launchedUris.isEmpty())
    }

    @Test
    fun `legacy navigator refuses waypoint starts honestly`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                via = listOf(RouteDestination.Text("Stop one", "Stop one")),
                app = "Yandex",
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED), outcome)
        assertTrue("a legacy search screen is not a started route", f.launchedUris.isEmpty())
    }

    @Test
    fun `provider that cannot start refuses without executing`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleCapabilities(canStart = false)

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED), outcome)
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
    }

    @Test
    fun `add stop is refused when the provider cannot add stops`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleCapabilities(canAddStop = false)
        f.seedTrackedRoute(destination = "Home street")

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED), outcome)
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
    }

    @Test
    fun `add stop is refused once five stops are already tracked`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.state.set(
            NavigationStateStore.Route(
                providerId = GoogleMapsNavigationProvider.ID,
                destination = "Home street",
                waypoints = listOf("Stop 1", "Stop 2", "Stop 3", "Stop 4", "Stop 5"),
                startedAtMs = NOW_MS,
                destinationLat = 52.0,
                destinationLon = 5.1,
            ),
        )

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED), outcome)
        coVerify(exactly = 0) { f.googleMaps.execute(any()) }
    }

    @Test
    fun `preview for a legacy navigator launches its search uri through the launcher`() = runTest {
        val f = RouteFixture(backgroundScope)
        val legacy = mockk<com.bydmate.app.agent.nav.NavigationProvider>()
        every { legacy.id } returns RouteNavigatorUris.YANDEX
        every { legacy.capabilities } returns NavigationCapabilities(
            canStart = true, canAddStop = false, canManageRoute = false, canObserveGuidance = true,
        )
        every { f.resolver.resolve() } returns legacy

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("Some street address", "Some street address"),
                mode = RouteMode.PREVIEW,
            ),
        )

        val shown = outcome as RouteLaunchOutcome.PreviewShown
        assertEquals("yandex_navi", shown.provider)
        val (uri, pkg) = f.launchedUris.single()
        assertEquals(RouteNavigatorUris.search(RouteNavigatorUris.YANDEX, "Some street address"), uri)
        assertNull(pkg)
        assertNull("preview must not commit route state (INV-327)", f.state.current())
    }

    @Test
    fun `add stop without an active route fails with no_active_route`() = runTest {
        val f = RouteFixture(backgroundScope)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NO_ACTIVE_ROUTE), outcome)
    }

    @Test
    fun `add stop reissues through the provider and keeps the route label`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.seedTrackedRoute(destination = "Home street")

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        val added = outcome as RouteLaunchOutcome.StopAdded
        assertEquals("Petrol station", added.destination)
        assertEquals("Home street", f.state.current()?.destination)
        val command = commands.single() as NavigationCommand.AddStop
        assertEquals("reissue uses the tracked destination coordinates", "52,5.1", command.destination)
        assertEquals("stop appended after the tracked waypoints", listOf("52,5.05"), command.waypoints)
    }

    @Test
    fun `preview launches the uri and touches no route state`() = runTest {
        val f = RouteFixture(backgroundScope)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                mode = RouteMode.PREVIEW,
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.PreviewShown)
        assertNull("preview must not commit route state (INV-327)", f.state.current())
    }

    @Test
    fun `home-work uses the memory slot before any navigator shortcut`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.memory.seedSlot(
            PlaceSlot(label = "home", address = "Home street", lat = 52.0, lon = 5.1),
        )
        f.googleExecutes(NavigationResult.Ok("started"))

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("Home · Home street", (outcome as RouteLaunchOutcome.Started).destination)
    }

    @Test
    fun `home-work shortcut of an installed but refusing navigator fails without fallback`() = runTest {
        val f = RouteFixture(backgroundScope)
        every { f.resolver.chosen() } returns RouteNavigatorUris.WAZE
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Waze", packageName = RouteNavigatorUris.WAZE_PACKAGE),
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )
        every { f.launcher.launch(any(), RouteNavigatorUris.WAZE_PACKAGE) } returns false
        var shortcutLaunched = false
        f.starter.shortcutIntentLauncher = { _, _ -> shortcutLaunched = true; true }

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED), outcome)
        assertFalse("AV-10: no silent fallback to another navigator", shortcutLaunched)
    }

    @Test
    fun `home-work shortcut falls back to yandex navigator only when the configured app is missing`() = runTest {
        val f = RouteFixture(backgroundScope)
        every { f.resolver.chosen() } returns RouteNavigatorUris.WAZE
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )
        f.starter.shortcutIntentLauncher = { _, _ -> true }

        // go=false: preview the shortcut without asking Yandex to press Go (P4-U1: the
        // default go=true additionally requires the auto-go accessibility seam, covered by
        // the companion test below).
        val outcome = f.starter.launchHomeWork(HomeWorkSlot.WORK, go = false)

        val started = outcome as RouteLaunchOutcome.Started
        assertEquals("yandex_navi", started.provider)
        assertEquals("Work", started.destination)
        assertEquals("Work", f.state.current()?.destination)
    }

    @Test
    fun `home-work shortcut with go default and auto-go unavailable fails and clears state`() = runTest {
        val f = RouteFixture(backgroundScope)
        every { f.resolver.chosen() } returns RouteNavigatorUris.WAZE
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )
        f.starter.shortcutIntentLauncher = { _, _ -> true }
        f.starter.autoGoAccessibilityConnected = { false }
        f.seedTrackedRoute()
        assertNotNull(f.state.current())

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.WORK)

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED), outcome)
        assertNull("P4-U1: a failed auto-go clears the committed route state", f.state.current())
    }

    @Test
    fun `home-work with google configured and no slot has no shortcut`() = runTest {
        val f = RouteFixture(backgroundScope)

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NOT_FOUND), outcome)
    }

    @Test
    fun `navigator that never foregrounds emits the event after the wait window`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleExecutes(NavigationResult.Ok("started"))
        f.starter.foregroundPackagesSince = { emptyList() }

        f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        )
        advanceTimeBy(6_500)

        assertTrue(
            "expected the not-foreground event, got ${f.events}",
            f.events.any { it.text == "navigator did not come to the foreground" },
        )
    }

    @Test
    fun `navigator already in foreground emits no event`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.googleExecutes(NavigationResult.Ok("started"))
        // Seam default in the fixture already reports the Google package as foregrounded.

        f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        )
        advanceTimeBy(6_500)

        assertTrue(f.events.isEmpty())
    }

    @Test
    fun `resolveAddress delegates to the geocode chain and never throws`() = runTest {
        val f = RouteFixture(backgroundScope)
        coEvery { f.geocode.resolve("Kerkstraat") } returns
            AddressResolveOutcome.Resolved(
                RouteDestination.Coordinates(52.0, 5.0, "Kerkstraat"),
                backend = "fake-geocoder",
            )
        coEvery { f.geocode.resolve("boom") } throws IllegalStateException("chain down")

        assertTrue(f.starter.resolveAddress("Kerkstraat") is AddressResolveOutcome.Resolved)
        assertEquals(AddressResolveOutcome.Unresolved, f.starter.resolveAddress("boom"))
    }

    // --- RouteStatusService ---

    private fun routeStatusService(
        state: NavigationStateStore,
        scope: kotlinx.coroutines.CoroutineScope,
        events: MutableList<ConversationEvent> = mutableListOf(),
        now: () -> Long = { NOW_MS },
        verdict: RangeAssessor.RangeVerdict? = null,
    ): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns verdict
        return RouteStatusService(
            state,
            assessor,
            NavigationEventSink { event -> events += event },
            scope,
        ).apply {
            nowMs = now
        }
    }

    @Test
    fun `route status reports the tracked route with its label and stops`() = runTest {
        val state = NavigationStateStore()
        state.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Home street",
                waypoints = listOf("Petrol station"),
                startedAtMs = NOW_MS,
            ),
        )
        val service = routeStatusService(state, backgroundScope)

        val outcome = service.current() as RouteStatusOutcome.Active

        assertEquals("Home street", outcome.route.destination)
        assertEquals(listOf("Petrol station"), outcome.route.stops)
        assertNull(outcome.route.rangeOk)
    }

    @Test
    fun `route status is none without a tracked route`() = runTest {
        val service = routeStatusService(NavigationStateStore(), backgroundScope)
        assertEquals(RouteStatusOutcome.None, service.current())
    }

    @Test
    fun `expired tracked route no longer counts as active`() = runTest {
        val state = NavigationStateStore()
        state.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Home street",
                waypoints = emptyList(),
                startedAtMs = NOW_MS - NavigationStateStore.MAX_ROUTE_AGE_MS - 1,
            ),
        )
        val service = routeStatusService(state, backgroundScope)
        assertEquals(RouteStatusOutcome.None, service.current())
    }

    @Test
    fun `route status populates every active field and the range verdict`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "52,5.1",
                    waypoints = listOf("Petrol station"),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                ),
            )
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 900,
                    totalDistMeters = 12_340,
                    routeFacts = NavRouteFacts(destination = "Office park", arrivalTime = "18:45"),
                ),
                nowMs = NOW_MS,
            )
            val verdict = RangeAssessor.RangeVerdict(
                distanceKm = 13,
                rangeKm = 200,
                enough = true,
                reserveKm = 187,
                lowReserve = false,
                arrivalBatteryPct = 55,
            )
            val service = routeStatusService(state, backgroundScope, verdict = verdict)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("coordinate-only tracked label yields to the fact destination", "Office park", route.destination)
            assertEquals("18:45", route.eta)
            assertEquals(15, route.remainingMin)
            assertEquals(12.3, route.remainingKm!!, 1e-9)
            assertEquals("turn left", route.nextManeuver)
            assertEquals(listOf("Petrol station"), route.stops)
            assertEquals(55, route.arrivalBatteryPct)
            assertEquals(true, route.rangeOk)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher emits the cancelled event once and clears the tracked route`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Home street", remainingTimeSec = 600, remainingDistanceMeters = 5_000),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("no event while the route is live: $events", events.isEmpty())
            assertNotNull(state.current())

            now += NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 1_000
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
            assertNull("the finished tracked route is cleared", state.current())

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no duplicate route-end event", 1, events.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher reports arrived when the arrival maneuver was seen`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Home street"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            now += NavGuidanceHub.ACTIVE_TIMEOUT_MS + 1_000
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // --- NavigatorApps ---

    @Test
    fun `navigator apps honors the stored preference and the installed-apps seam`() = runTest {
        val prefs = FakeSharedPreferences().seed(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, "waze")
        val context = mockk<Context>()
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val apps = NavigatorApps(context)
        apps.installedAppsProvider = {
            listOf(NavigatorApp(label = "Waze", packageName = RouteNavigatorUris.WAZE_PACKAGE))
        }

        assertEquals(
            listOf(RouteNavigatorUris.WAZE_PACKAGE, RouteNavigatorUris.YANDEX_PACKAGE),
            apps.configuredPackages(),
        )
        assertEquals("Waze", apps.installedApps().single().label)
    }

    @Test
    fun `straight-line sanity for the fixture coordinates`() {
        // Guards the fixture math used above against a geometry regression.
        val meters = PlaceGeometry.distanceMeters(52.0, 5.0, 52.0, 5.1)
        assertTrue("0.1 degree of longitude at 52N is about 6.8 km, got $meters", meters in 6_500.0..7_200.0)
    }
}
