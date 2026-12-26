package com.bydmate.app.assistant.services

import android.content.Context
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.place.CurrentLocationSource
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
import com.bydmate.app.service.TrackingService
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
        val zone: java.time.ZoneId = java.time.ZoneId.of("Europe/Amsterdam")

        /** Phone now: Monday 2026-12-21 09:00 in Amsterdam. */
        val phoneNowMs: Long = java.time.ZonedDateTime.of(2026, 12, 21, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val service = TravelTimeService(
            location, geocode, travel, assessor, settings,
            com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of({ phoneNowMs }, zone),
        )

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
    fun `D10 only a departure still ahead on the phone clock is sent, in the phone's zone`() = runTest {
        val f = TravelFixture()
        val departures = mutableListOf<Long?>()
        coEvery { f.travel.estimate(any(), any(), any(), any()) } coAnswers {
            departures += arg<Long?>(3)
            TravelEstimate(seconds = 900, meters = 12_000, basis = TravelBasis.TRAFFIC_AWARE)
        }
        val destination = RouteDestination.Coordinates(52.0, 5.1, "Somewhere")

        f.service.estimate(TravelTimeRequest(destination, departAt = "08:00"))
        f.service.estimate(TravelTimeRequest(destination, departAt = "10:00"))
        f.service.estimate(TravelTimeRequest(destination, departureEpochMs = f.phoneNowMs - 60_000L))

        assertEquals(listOf(null, f.phoneNowMs + 3_600_000L, null), departures)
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
        // Seed under the exact routing text the start command carries ("52,5.1"), as
        // the real provider stores it, so the kept routingQuery is that same text.
        f.seedTrackedRoute(destination = "52,5.1")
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
        assertEquals(
            "the routing text the route was issued with is kept for re-geocoding",
            "52,5.1",
            f.state.current()?.routingQuery,
        )
        assertEquals("52,5.1", f.state.current()?.destinationQuery)
    }

    @Test
    fun `text start keeps the issued query as routingQuery when the label differs`() = runTest {
        // N3/T2: destination is the human label; routingQuery keeps the text the route
        // was issued with, so a later re-geocode does not search for the display label.
        val f = RouteFixture(backgroundScope)
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            val command = firstArg<NavigationCommand.Start>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = command.destination,
                    waypoints = command.waypoints,
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor(any()) } returns RouteAnchor(52.3, 5.3, AddressPrecision.HOUSE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                RouteDestination.Text(query = "Some street address", label = "Home street"),
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        val tracked = f.state.current()
        assertEquals("Home street", tracked?.destination)
        assertEquals("Some street address", tracked?.routingQuery)
        assertEquals("Some street address", tracked?.destinationQuery)
        assertEquals(52.3, tracked?.destinationLat)
        assertEquals(5.3, tracked?.destinationLon)
    }

    @Test
    fun `add stop relaunch keeps the original routing query for a text destination`() = runTest {
        // D2.3: a plan-less Google route heads to its final destination, so add_stop relaunches
        // guidance to the new stop; the final destination keeps its original routingQuery
        // ("Some street address"), never the human label, as the plan's last target.
        val f = RouteFixture(backgroundScope)
        f.state.set(
            NavigationStateStore.Route(
                providerId = GoogleMapsNavigationProvider.ID,
                destination = "Home street",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
                routingQuery = "Some street address",
            ),
        )
        var command: NavigationCommand? = null
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            val start = firstArg<NavigationCommand.Start>()
            command = start
            // Like the real provider: the relaunched route is stored under the stop routing text.
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = start.destination,
                    waypoints = start.waypoints,
                    startedAtMs = NOW_MS + 1_000L,
                ),
            )
            NavigationResult.Ok("started")
        }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        val added = outcome as RouteLaunchOutcome.StopAdded
        assertEquals("legs", added.mode)
        assertEquals("Petrol station", added.guidingTo)
        assertTrue("relaunching to the stop reports relaunched", added.relaunched)
        val start = command as NavigationCommand.Start
        assertEquals("guidance relaunches to the stop only", "52,5.05", start.destination)
        assertEquals(emptyList<String>(), start.waypoints)
        val tracked = f.state.current()
        assertEquals("Home street", tracked?.destination)
        assertEquals("Some street address", tracked?.routingQuery)
        assertEquals("Some street address", tracked?.destinationQuery)
        assertEquals("Petrol station", tracked?.currentTarget?.label)
        assertEquals(
            "the final destination stays last, under its kept routing text",
            "Some street address",
            tracked?.remainingStops?.single()?.routingText,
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

    // D2.3 legs: guidance starts to the FIRST via stop only, with no waypoints on the link;
    // the full plan (first stop, then the rest ending at the final destination) is recorded.
    @Test
    fun `start with via launches the first stop only and records the full legs plan`() = runTest {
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
        ) as RouteLaunchOutcome.Started

        assertEquals("legs", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertFalse(outcome.relaunched)
        val start = commands.single() as NavigationCommand.Start
        assertEquals("guidance goes to the first stop only", "Stop one", start.destination)
        assertEquals("a guidance start carries no waypoints (D2.1)", emptyList<String>(), start.waypoints)
        val tracked = f.state.current()
        assertEquals("Home street", tracked?.destination)
        assertEquals("Stop one", tracked?.currentTarget?.label)
        assertEquals("Stop one", tracked?.currentTarget?.routingText)
        assertEquals(listOf("Stop two", "Home street"), tracked?.remainingStops?.map { it.label })
        assertEquals(listOf("Stop one", "52.2,5.2"), tracked?.waypoints)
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

    // D2.3 legs: a plan-less Google route already heads to its final destination, so add_stop
    // relaunches guidance to the new stop and the plan becomes [stop, final].
    @Test
    fun `add stop on a plan-less google route relaunches to the stop and keeps the final label`() = runTest {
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
        assertEquals("legs", added.mode)
        assertEquals("Petrol station", added.guidingTo)
        assertTrue(added.relaunched)
        assertEquals("Home street", f.state.current()?.destination)
        val command = commands.single() as NavigationCommand.Start
        assertEquals("guidance relaunches to the new stop", "52,5.05", command.destination)
        assertEquals(emptyList<String>(), command.waypoints)
        assertEquals("Petrol station", f.state.current()?.currentTarget?.label)
        assertEquals(listOf("Home street"), f.state.current()?.remainingStops?.map { it.label })
    }

    @Test
    fun `coordinate destination coordinates are committed to the tracked route`() = runTest {
        // A9: the provider only stored its routing text; the resolved destination's
        // coordinates must land in the store so arrival and searches can anchor on them.
        val f = RouteFixture(backgroundScope)
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "52,5.1",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("Home street", f.state.current()?.destination)
        assertEquals(52.0, f.state.current()?.destinationLat)
        assertEquals(5.1, f.state.current()?.destinationLon)
    }

    @Test
    fun `text destination is re-geocoded through the geocode chain and coordinates committed`() = runTest {
        val f = RouteFixture(backgroundScope)
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Some street address",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor("Some street address") } returns RouteAnchor(52.3, 5.3, AddressPrecision.HOUSE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Text("Some street address", "Some street address")),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("Some street address", f.state.current()?.destination)
        assertEquals(52.3, f.state.current()?.destinationLat)
        assertEquals(5.3, f.state.current()?.destinationLon)
        coVerify(exactly = 1) { f.geocode.anchor("Some street address") }
    }

    @Test
    fun `text destination without a geocode anchor keeps the label and no coordinates`() = runTest {
        val f = RouteFixture(backgroundScope)
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Some street address",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor(any()) } returns null

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Text("Some street address", "Some street address")),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("Some street address", f.state.current()?.destination)
        assertNull(f.state.current()?.destinationLat)
        assertNull(f.state.current()?.destinationLon)
    }

    // D3.5: a town-level (AREA) or unproven (UNKNOWN) re-geocode never arms the arrival
    // gate: the label is kept and the tracked coordinates stay unknown.
    @Test
    fun `imprecise re-geocode leaves anchor coordinates unknown and keeps the label`() = runTest {
        for (precision in listOf(AddressPrecision.AREA, AddressPrecision.UNKNOWN)) {
            val f = RouteFixture(backgroundScope)
            coEvery { f.googleMaps.execute(any()) } coAnswers {
                f.state.set(
                    NavigationStateStore.Route(
                        providerId = GoogleMapsNavigationProvider.ID,
                        destination = "Some street address",
                        waypoints = emptyList(),
                        startedAtMs = NOW_MS,
                    ),
                )
                NavigationResult.Ok("started")
            }
            coEvery { f.geocode.anchor("Some street address") } returns RouteAnchor(52.3, 5.3, precision)

            val outcome = f.starter.launch(
                RouteLaunchRequest(RouteDestination.Text("Some street address", "Some street address")),
            )

            assertTrue(outcome is RouteLaunchOutcome.Started)
            assertEquals("label kept for precision=$precision", "Some street address", f.state.current()?.destination)
            assertNull("precision=$precision must not commit coordinates", f.state.current()?.destinationLat)
            assertNull(f.state.current()?.destinationLon)
        }
    }

    // D3.5: a street-level re-geocode is precise enough to commit coordinates.
    @Test
    fun `street-level re-geocode commits anchor coordinates`() = runTest {
        val f = RouteFixture(backgroundScope)
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Some street address",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor("Some street address") } returns
            RouteAnchor(52.3, 5.3, AddressPrecision.STREET)

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Text("Some street address", "Some street address")),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals(52.3, f.state.current()?.destinationLat)
        assertEquals(5.3, f.state.current()?.destinationLon)
    }

    @Test
    fun `degraded add stop restores the human destination label`() = runTest {
        // Google re-issued the route with coordinate routing text but dropped the stop:
        // the outcome is unsupported, yet the tracked route must keep its human label.
        val f = RouteFixture(backgroundScope)
        f.seedTrackedRoute(destination = "Home street")
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "52,5.1",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS + 1_000,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                ),
            )
            NavigationResult.Degraded("waypoints_dropped_1", "manual hint")
        }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED), outcome)
        assertEquals("Home street", f.state.current()?.destination)
    }

    @Test
    fun `add stop succeeds while another navigator family guides the hub`() = runTest {
        // A9: the tracked route is read through liveForRouteRead, so foreign hub guidance
        // no longer hides it from add_stop.
        NavGuidanceHub.reset()
        try {
            val f = RouteFixture(backgroundScope)
            f.captureGoogleCommands()
            f.seedTrackedRoute(destination = "Home street")
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Foreign place", remainingTimeSec = 300),
                NavGuidanceHub.GuidanceFamily.YANDEX,
                nowMs = NOW_MS,
            )

            val outcome = f.starter.launch(
                RouteLaunchRequest(
                    destination = RouteDestination.Coordinates(52.0, 5.05, "Petrol station"),
                    mode = RouteMode.ADD_STOP,
                ),
            )

            assertTrue(outcome is RouteLaunchOutcome.StopAdded)
        } finally {
            NavGuidanceHub.reset()
        }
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

    // --- B1 post-launch budget (B-NAV): assessment and text re-geocode run after the launch
    // inside a 2 s / deadline budget, so a slow estimate can neither block the launch nor
    // outlive the navigate tool timeout and retry it. Each test counts provider executions:
    // a started route is launched exactly once whatever the assessment does.

    @Test
    fun `slow assessment past the 2 second budget is omitted and the route still starts once`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.travelTime.delayMs = 5_000L

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        ) as RouteLaunchOutcome.Started

        assertNull("over-budget eta is omitted, never invented", outcome.assessment.etaMin)
        assertNull(outcome.assessment.arrivalBatteryPct)
        assertNull(outcome.assessment.rangeOk)
        assertEquals("no duplicate launch after the assessment budget expires", 1, commands.size)
        assertEquals(1, f.travelTime.requests.size)
    }

    @Test
    fun `assessment inside the budget still supplies the range fields`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.travelTime.delayMs = 1_000L

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        ) as RouteLaunchOutcome.Started

        assertEquals(24, outcome.assessment.etaMin)
        assertEquals(1, commands.size)
    }

    @Test
    fun `expired post launch deadline skips the assessment entirely`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                postLaunchDeadlineMs = NOW_MS,
            ),
        ) as RouteLaunchOutcome.Started

        assertNull(outcome.assessment.etaMin)
        assertTrue(
            "no estimate is even attempted once the deadline has passed",
            f.travelTime.requests.isEmpty(),
        )
        assertEquals(1, commands.size)
    }

    @Test
    fun `post launch deadline caps the assessment below the default budget`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.captureGoogleCommands()
        // 1.5 s is inside the default 2 s budget (see the within-budget test) but past the
        // 500 ms left until this deadline, so the fields must be omitted.
        f.travelTime.delayMs = 1_500L

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                postLaunchDeadlineMs = NOW_MS + 500L,
            ),
        ) as RouteLaunchOutcome.Started

        assertNull(outcome.assessment.etaMin)
        assertEquals(1, f.travelTime.requests.size)
    }

    @Test
    fun `failed assessment leaves the started route standing with omitted fields`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.travelTime.failure = PortFailure.FAILED

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        ) as RouteLaunchOutcome.Started

        assertNull(outcome.assessment.etaMin)
        assertEquals(1, commands.size)
    }

    @Test
    fun `throwing assessment leaves the started route standing instead of a false failure`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.travelTime.throwOnEstimate = IllegalStateException("travel estimate exploded")

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Coordinates(52.0, 5.1, "Home street")),
        ) as RouteLaunchOutcome.Started

        assertNull("thrown estimate is omitted, never a Failure after the route started", outcome.assessment.etaMin)
        assertEquals(1, commands.size)
        assertEquals(1, f.travelTime.requests.size)
    }

    @Test
    fun `text destination is never assessed because no point is known`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.captureGoogleCommands()

        val outcome = f.starter.launch(
            RouteLaunchRequest(RouteDestination.Text("Some street address", "Some street address")),
        ) as RouteLaunchOutcome.Started

        assertNull(outcome.assessment.etaMin)
        assertTrue(f.travelTime.requests.isEmpty())
        assertTrue("text starts are approximate", outcome.approximate)
    }

    // The provider stub stores the raw query, never the human label, so asserting the label
    // afterwards proves commitTrackedDestination rewrote it (Finding 6: otherwise the
    // assertion would pass from the stub alone even if the relabel write never ran).

    @Test
    fun `expired deadline skips text re-geocode but still commits the human label`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "kerkstraat 12 haarlem",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("kerkstraat 12 haarlem", "Kerkstraat 12, Haarlem"),
                postLaunchDeadlineMs = NOW_MS - 1L,
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        coVerify(exactly = 0) { f.geocode.anchor(any()) }
        assertEquals("Kerkstraat 12, Haarlem", f.state.current()?.destination)
        assertNull(f.state.current()?.destinationLat)
        assertEquals(1, commands.size)
    }

    @Test
    fun `unexpired deadline still re-geocodes a text destination and commits coordinates`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "kerkstraat 12 haarlem",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor("kerkstraat 12 haarlem") } returns RouteAnchor(52.3, 5.3, AddressPrecision.HOUSE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("kerkstraat 12 haarlem", "Kerkstraat 12, Haarlem"),
                postLaunchDeadlineMs = NOW_MS + 10_000L,
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        coVerify(exactly = 1) { f.geocode.anchor("kerkstraat 12 haarlem") }
        assertEquals("Kerkstraat 12, Haarlem", f.state.current()?.destination)
        assertEquals(52.3, f.state.current()?.destinationLat)
        assertEquals(5.3, f.state.current()?.destinationLon)
        assertEquals(1, commands.size)
    }

    @Test
    fun `slow text re-geocode without a deadline is capped by the anchor budget and starts once`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "kerkstraat 12 haarlem",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        // 5 s is past the 2 s DESTINATION_ANCHOR_TIMEOUT_MS fallback; virtual time keeps it fast.
        coEvery { f.geocode.anchor(any()) } coAnswers { delay(5_000); RouteAnchor(52.3, 5.3, AddressPrecision.HOUSE) }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("kerkstraat 12 haarlem", "Kerkstraat 12, Haarlem"),
            ),
        )

        assertTrue("started route is not turned into a failure by a slow re-geocode", outcome is RouteLaunchOutcome.Started)
        assertEquals("Kerkstraat 12, Haarlem", f.state.current()?.destination)
        assertNull("timed-out anchor leaves coordinates unknown", f.state.current()?.destinationLat)
        assertNull(f.state.current()?.destinationLon)
        assertEquals("exactly one launch, no retry after the anchor budget expires", 1, commands.size)
        coVerify(exactly = 1) { f.geocode.anchor("kerkstraat 12 haarlem") }
    }

    @Test
    fun `slow text re-geocode is capped by the post launch deadline below the anchor budget`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "kerkstraat 12 haarlem",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor(any()) } coAnswers { delay(5_000); RouteAnchor(52.3, 5.3, AddressPrecision.HOUSE) }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("kerkstraat 12 haarlem", "Kerkstraat 12, Haarlem"),
                postLaunchDeadlineMs = NOW_MS + 500L,
            ),
        )

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("Kerkstraat 12, Haarlem", f.state.current()?.destination)
        assertNull(f.state.current()?.destinationLat)
        assertEquals(1, commands.size)
        coVerify(exactly = 1) { f.geocode.anchor("kerkstraat 12 haarlem") }
    }

    @Test
    fun `throwing text re-geocode leaves the human label committed without coordinates`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            f.state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "kerkstraat 12 haarlem",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
            NavigationResult.Ok("started")
        }
        coEvery { f.geocode.anchor(any()) } throws IllegalStateException("geocode chain exploded")

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("kerkstraat 12 haarlem", "Kerkstraat 12, Haarlem"),
                postLaunchDeadlineMs = NOW_MS + 10_000L,
            ),
        )

        assertTrue("started route stands when the re-geocode throws", outcome is RouteLaunchOutcome.Started)
        assertEquals("Kerkstraat 12, Haarlem", f.state.current()?.destination)
        assertNull(f.state.current()?.destinationLat)
        assertEquals(1, commands.size)
    }

    @Test
    fun `split active start launches once restores the split and omits a slow assessment`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = f.captureGoogleCommands()
        f.seedTrackedRoute()
        // Inside the default 2 s budget, but past the 500 ms the deadline leaves after the
        // split flow: omitted only if the deadline is honoured on this path too.
        f.travelTime.delayMs = 1_500L
        val pair = SplitPair("com.example.left", "com.example.right", SplitSide.LEFT)
        var exited = false
        var restored: SplitPair? = null
        f.starter.splitActivePair = { pair }
        f.starter.splitExit = { exited = true; true }
        f.starter.splitRestore = { restored = it; true }
        // The clock follows virtual time, so the deadline and the flow's waits agree.
        f.starter.nowMs = { NOW_MS + testScheduler.currentTime }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                postLaunchDeadlineMs = NOW_MS + 500L,
            ),
        ) as RouteLaunchOutcome.Started

        assertNull("assessment runs after the split flow, within its own budget", outcome.assessment.etaMin)
        assertEquals(1, commands.size)
        assertTrue(exited)
        // The restore may outlive the call: the restore delay does not fit the 500 ms deadline.
        testScheduler.advanceTimeBy(2_000L)
        testScheduler.runCurrent()
        assertEquals(pair, restored)
        assertEquals("post-launch commit still relabels after a split launch", "Home street", f.state.current()?.destination)
    }

    @Test
    fun `yandex start with a slow assessment starts once with omitted fields`() = runTest {
        val f = RouteFixture(backgroundScope)
        f.navigatorApps.installed = listOf(
            NavigatorApp(label = "Yandex Navigator", packageName = RouteNavigatorUris.YANDEX_PACKAGE),
        )
        f.travelTime.delayMs = 5_000L

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                app = RouteNavigatorUris.YANDEX_PACKAGE,
                // Already expired: on the Yandex path too, no estimate may be attempted.
                postLaunchDeadlineMs = NOW_MS,
            ),
        ) as RouteLaunchOutcome.Started

        assertEquals("yandex_navi", outcome.provider)
        assertNull(outcome.assessment.etaMin)
        assertTrue("expired deadline skips the assessment on the Yandex path", f.travelTime.requests.isEmpty())
        assertEquals("exactly one navigator launch, no retry after the budget expires", 1, f.launchedUris.size)
        assertEquals("Home street", f.state.current()?.destination)
    }

    @Test
    fun `degraded google start keeps its warnings when the assessment times out`() = runTest {
        val f = RouteFixture(backgroundScope)
        val commands = mutableListOf<NavigationCommand>()
        coEvery { f.googleMaps.execute(any()) } coAnswers {
            commands += firstArg<NavigationCommand>()
            NavigationResult.Degraded("waypoints_dropped_1", "manual hint")
        }
        f.travelTime.delayMs = 5_000L

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.0, 5.1, "Home street"),
                via = listOf(RouteDestination.Coordinates(52.05, 5.05, "Stop one")),
            ),
        ) as RouteLaunchOutcome.Started

        assertEquals(
            listOf("1 stop did not fit in the navigation link and was not added"),
            outcome.warnings,
        )
        assertNull(outcome.assessment.etaMin)
        assertEquals(1, commands.size)
    }

    // --- RouteStatusService ---

    @Suppress("LongParameterList") // test factory: one knob per scenario dimension the watcher cases vary
    private fun routeStatusService(
        state: NavigationStateStore,
        scope: kotlinx.coroutines.CoroutineScope,
        events: MutableList<ConversationEvent> = mutableListOf(),
        now: () -> Long = { NOW_MS },
        verdict: RangeAssessor.RangeVerdict? = null,
        location: CurrentLocationSource? = null,
        // Deterministic seams by default: no parked information, car standing. Pass null to
        // leave the production probe in place (the idle-cadence tests drive the real one
        // through the tracking cache).
        parkedProbe: (() -> Boolean?)? = { null },
        movingProbe: (() -> Boolean)? = { false },
    ): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns verdict
        return RouteStatusService(
            state,
            assessor,
            NavigationEventSink { event -> events += event },
            scope,
            location,
        ).apply {
            nowMs = now
            parkedProbe?.let { carParkedProbe = it }
            movingProbe?.let { carMovingProbe = it }
        }
    }

    private fun trackedGoogleRoute(
        destination: String = "Home street",
        waypoints: List<String> = emptyList(),
        startedAtMs: Long = NOW_MS,
        destinationLat: Double? = null,
        destinationLon: Double? = null,
    ) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = destination,
        waypoints = waypoints,
        startedAtMs = startedAtMs,
        destinationLat = destinationLat,
        destinationLon = destinationLon,
    )

    /**
     * Contract behind the N4 real-probe seam: [TrackingService.lastDataAtMs] is a
     * private `@Volatile var` on the companion whose backing field is a static on
     * the outer class (javap-verified), and its setter is private, so the stamp is
     * written by reflection — the same seam style LocationServiceLivenessTest uses
     * for the private fix setter. If the field is renamed or moved, this lookup
     * fails naming the contract instead of a bare [NoSuchFieldException].
     */
    private val lastDataAtMsField: java.lang.reflect.Field by lazy {
        runCatching { TrackingService::class.java.getDeclaredField("lastDataAtMs") }
            .getOrElse { cause ->
                throw AssertionError(
                    "TrackingService.lastDataAtMs contract broken: expected a private " +
                        "@Volatile var (static backing field on the outer class); " +
                        "update the N4 seam in NavigationServicesTest",
                    cause,
                )
            }
            .apply { isAccessible = true }
    }

    private fun setLastDataAtMs(atMs: Long) {
        lastDataAtMsField.setLong(null, atMs)
        check(TrackingService.lastDataAtMs == atMs) { "lastDataAtMs did not stick" }
    }

    /** Contract: [TrackingService.lastData] is backed by a [MutableStateFlow] at runtime. */
    @Suppress("UNCHECKED_CAST")
    private fun trackingDataFlow(): MutableStateFlow<DiParsData?> =
        TrackingService.lastData as MutableStateFlow<DiParsData?>

    /** Drives the real parked probe through the tracking cache: gear 1 = P, stamped [atMs]. */
    private fun setDriveSample(gear: Int?, speed: Int?, atMs: Long) {
        trackingDataFlow().value = snapshot().copy(gear = gear, speed = speed)
        setLastDataAtMs(atMs)
    }

    private fun clearDriveSample() {
        trackingDataFlow().value = null
        setLastDataAtMs(0L)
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

    // D2.2: current() on a tracked plan reports the final destination, the target Maps is
    // guiding to, eta_scope=next_stop while a stop is being approached, and the plan's
    // remaining stops (current target not repeated; legacy waypoints ignored for a plan).
    @Test
    fun `route status on a tracked plan reports current target eta scope and plan stops`() = runTest {
        NavGuidanceHub.reset()
        try {
            val finalTarget = NavigationStateStore.RouteTarget(
                "Home street", "Home street 1", 52.0, 5.1, AddressPrecision.HOUSE,
            )
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = listOf("Stop one street", "Home street 1"),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                    currentTarget = NavigationStateStore.RouteTarget(
                        "Stop one", "Stop one street", 52.1, 5.2, AddressPrecision.HOUSE,
                    ),
                    remainingStops = listOf(finalTarget),
                ),
            )
            val service = routeStatusService(state, backgroundScope)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("final destination, not the current stop", "Home street", route.destination)
            assertEquals("Stop one", route.currentTarget)
            assertEquals("next_stop", route.etaScope)
            assertEquals("plan stops after the current target", listOf("Home street"), route.stops)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route status heading to the final destination carries no eta scope`() = runTest {
        NavGuidanceHub.reset()
        try {
            val finalTarget = NavigationStateStore.RouteTarget(
                "Home street", "Home street 1", 52.0, 5.1, AddressPrecision.HOUSE,
            )
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = listOf("Stop one street"),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                    currentTarget = finalTarget,
                    remainingStops = emptyList(),
                ),
            )
            val service = routeStatusService(state, backgroundScope)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("Home street", route.destination)
            assertEquals("Home street", route.currentTarget)
            assertNull("ETA covers the final destination: no next-stop scope", route.etaScope)
            assertEquals("plan with nothing left after the final target", emptyList<String>(), route.stops)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route status is none without a tracked route`() = runTest {
        val service = routeStatusService(NavigationStateStore(), backgroundScope)
        assertEquals(RouteStatusOutcome.None, service.current())
    }

    @Test
    fun `route past the four hour ceiling still counts as active for readers`() = runTest {
        // T2: the readers dropped their own four-hour cut; the end watcher owns the ceiling
        // and keeps a moving car's route, so route_status must not hide the route first.
        NavGuidanceHub.reset()
        try {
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

            val outcome = service.current() as RouteStatusOutcome.Active

            assertEquals("Home street", outcome.route.destination)
        } finally {
            NavGuidanceHub.reset()
        }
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

    // D4.2: a coordinate-only tracked label with no facts destination is omitted with the
    // reason, never returned raw and never replaced by a fabricated label; the rest of the
    // route (stops) is still reported.
    @Test
    fun `route status omits a coordinate-only tracked destination with the reason`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "52.0,5.1",
                    waypoints = listOf("Petrol station"),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                ),
            )
            val service = routeStatusService(state, backgroundScope)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertNull("raw coordinates are never a destination", route.destination)
            assertEquals("not_exposed_by_navigator", route.destinationReason)
            assertEquals(listOf("Petrol station"), route.stops)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D4.2: the stale path omits just like the live path and carries the reason; its ETA
    // and stale marker are unchanged.
    @Test
    fun `stale route status omits the destination with the reason when facts name none`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(
                        destination = "",
                        remainingTimeSec = 600,
                        remainingDistanceMeters = 5_000,
                        arrivalTime = "19:42",
                    ),
                ),
                nowMs = NOW_MS,
            )
            val service = routeStatusService(state, backgroundScope, now = { now })
            now = NOW_MS + NavGuidanceHub.ACTIVE_TIMEOUT_MS + 60_000L

            val stale = (service.current() as RouteStatusOutcome.Active).route

            assertTrue(stale.isStale)
            assertNull("a stale route with no known destination omits it", stale.destination)
            assertEquals("not_exposed_by_navigator", stale.destinationReason)
            assertEquals("19:42", stale.eta)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D4.2: coordinate-shaped current-target and remaining-stop labels are dropped from the
    // plan payload, while readable stops stay.
    @Test
    fun `route status drops coordinate shaped current target and stop labels`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                    currentTarget = NavigationStateStore.RouteTarget(
                        "52.1,5.2", "Stop one street", 52.1, 5.2, AddressPrecision.HOUSE,
                    ),
                    remainingStops = listOf(
                        NavigationStateStore.RouteTarget(
                            "52.2,5.3", "Stop two street", 52.2, 5.3, AddressPrecision.HOUSE,
                        ),
                        NavigationStateStore.RouteTarget(
                            "Home street", "Home street 1", 52.0, 5.1, AddressPrecision.HOUSE,
                        ),
                    ),
                ),
            )
            val service = routeStatusService(state, backgroundScope)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("Home street", route.destination)
            assertNull("a coordinate target label is dropped", route.currentTarget)
            assertNull("no readable current target means no next-stop scope", route.etaScope)
            assertEquals(listOf("Home street"), route.stops)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher ends the route once when its guidance notification removal stamp stands`() = runTest {
        // T2: the facts vanishing no longer ends a route; the hub removal stamp does, once
        // it is at least REMOVAL_GRACE_MS old with no newer route evidence. Navdata silence
        // alone never ends a tracked route and never reads as cancelled.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 600,
                    remainingDistanceMeters = 5_000,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("no event while the route is live: $events", events.isEmpty())
            assertNotNull(state.current())

            // Facts vanishing without a stamp is not an end signal any more.
            NavGuidanceHub.clearRouteFacts(NavGuidanceHub.GuidanceFamily.GOOGLE, "google_notification")
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("facts vanishing alone must not end the route: $events", events.isEmpty())
            assertNotNull(state.current())

            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 1_000L,
            )
            now = NOW_MS + 1_000L + RouteStatusService.REMOVAL_GRACE_MS - 1
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("inside the removal grace the route survives: $events", events.isEmpty())
            assertNotNull(state.current())

            now += 1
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
    fun `removal then repost within ten seconds keeps the tracked route`() = runTest {
        // N2: a removal stamp beaten by newer route evidence inside the grace is a flicker
        // (notification removed and posted again), not a cancellation.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 600,
                    remainingDistanceMeters = 5_000,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 1_000L,
            )

            // Reposted at +5 s: newer evidence than the stamp, well inside the 10 s grace.
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 590,
                    remainingDistanceMeters = 4_900,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 5_000L,
            )
            now = NOW_MS + 1_000L + RouteStatusService.REMOVAL_GRACE_MS + 5_000L
            advanceTimeBy(3 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("remove-then-repost within the grace must not end the route: $events", events.isEmpty())
            assertNotNull("the reposted route is still tracked", state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher never ends a tracked route on navdata silence alone`() = runTest {
        // A stationary car gets no location updates and Google sends little ongoing
        // navdata: the watched route must survive the hub facts going silent/expired.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 600,
                    remainingDistanceMeters = 5_000,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            now += NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 60_000
            advanceTimeBy(3 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("silence must not end the route: $events", events.isEmpty())
            assertNotNull("the tracked route survives silence", state.current())
            assertTrue(service.current() is RouteStatusOutcome.Active)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher reports arrived on the tick that sees the arrival maneuver`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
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
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no duplicate route-end event", 1, events.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D4.2/M1: a tracked route whose destination is coordinate-only ends with the literal
    // null-label event — never the raw coordinates, an empty `route to  ended`, or a
    // fabricated `unknown destination`.
    @Test
    fun `route end for a coordinate-only tracked destination emits the literal arrived event`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute(destination = "52.0,5.1"))
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = ""),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route ended: arrived"), events.map { it.text })
            assertNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D4.2/M1: a Maps-started (navdata-only) route with no facts destination ends cancelled
    // with the same literal null-label event.
    @Test
    fun `navdata route end without a destination emits the literal cancelled event`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = ""),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 1_000L,
            )
            now = NOW_MS + NavGuidanceHub.ACTIVE_TIMEOUT_MS + 20_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route ended: cancelled"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher ends the route when the car reaches the destination radius`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val events = mutableListOf<ConversationEvent>()
            val atDestination = object : CurrentLocationSource {
                override fun current() = RouteAnchor(52.0, 5.10)
            }
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS }, location = atDestination)

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher keeps the route while the car is far from the destination`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val events = mutableListOf<ConversationEvent>()
            val farAway = object : CurrentLocationSource {
                override fun current() = RouteAnchor(52.0, 5.0)
            }
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS }, location = farAway)

            advanceTimeBy(3 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue(events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `arrival radius boundary ends at 80 m and not beyond`() = runTest {
        // Pin ARRIVAL_RADIUS_METERS: a fix 79 m north of the destination ends the route;
        // the same route with a fix 81 m out does not. Along a meridian the haversine
        // distance is R * dLat, and the guard asserts the fixture geometry first.
        NavGuidanceHub.reset()
        try {
            fun latitudeMetersNorth(meters: Double): Double {
                val lat = 52.0 + meters / 111_194.93
                val actual = PlaceGeometry.distanceMeters(52.0, 5.10, lat, 5.10)
                assertTrue("fixture offset $meters m measured $actual m", kotlin.math.abs(actual - meters) < 1.0)
                return lat
            }
            fun locationAt(lat: Double) = object : CurrentLocationSource {
                override fun current() = RouteAnchor(lat, 5.10)
            }

            val insideState = NavigationStateStore()
            insideState.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val insideEvents = mutableListOf<ConversationEvent>()
            routeStatusService(
                insideState, backgroundScope, events = insideEvents, now = { NOW_MS },
                location = locationAt(latitudeMetersNorth(79.0)),
            )
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(listOf("route to Home street ended: arrived"), insideEvents.map { it.text })
            assertNull(insideState.current())

            val outsideState = NavigationStateStore()
            outsideState.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val outsideEvents = mutableListOf<ConversationEvent>()
            routeStatusService(
                outsideState, backgroundScope, events = outsideEvents, now = { NOW_MS },
                location = locationAt(latitudeMetersNorth(81.0)),
            )
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("81 m is outside the arrival radius: $outsideEvents", outsideEvents.isEmpty())
            assertNotNull(outsideState.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `arrival radius is inert without a location source even with destination coordinates`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val events = mutableListOf<ConversationEvent>()
            // No location wired (the helper default): the gate must stay inert, never crash.
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue(events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher ends the route silently at the four hour ceiling while standing`() = runTest {
        // N2: past the ceiling with the car not moving the route ends without any event;
        // the ceiling is strictly past, so exactly at it the route is still live.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            now = NOW_MS + NavigationStateStore.MAX_ROUTE_AGE_MS
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("at exactly MAX_ROUTE_AGE_MS the route survives: $events", events.isEmpty())
            assertNotNull(state.current())

            now += 1
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a ceiling end is silent, never cancelled: $events", events.isEmpty())
            assertNull("the ceiling ends the tracked route", state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route past the four hour ceiling survives while the car is moving`() = runTest {
        // N2: the ceiling does not fire while moving; only a standing car loses the route.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            var moving = true
            routeStatusService(
                state, backgroundScope, events = events, now = { now },
                movingProbe = { moving },
            )

            now = NOW_MS + NavigationStateStore.MAX_ROUTE_AGE_MS + 60_000L
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("a moving car's route outlives the ceiling: $events", events.isEmpty())
            assertNotNull(state.current())

            moving = false
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("the standing end is silent: $events", events.isEmpty())
            assertNull("once standing, the ceiling ends the route", state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `parked end needs driving first and five minutes parked, boundary inclusive`() = runTest {
        // N2: a route set up while parked is not ended before the drive begins; after a
        // not-parked sample the end fires at exactly PARKED_END_MS of continuous parking,
        // silently.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            var parked: Boolean? = true
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(
                state, backgroundScope, events = events, now = { now },
                parkedProbe = { parked },
            )

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            now += RouteStatusService.PARKED_END_MS + 60_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("parked since registration must not end the route: $events", events.isEmpty())
            assertNotNull("the car never drove, so no parked end", state.current())

            parked = false
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            parked = true
            val parkStart = now
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            now = parkStart + RouteStatusService.PARKED_END_MS - 1
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("one millisecond short of five minutes: $events", events.isEmpty())
            assertNotNull(state.current())

            now += 1
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("a parked end is silent, never cancelled: $events", events.isEmpty())
            assertNull("five minutes parked after driving ends the route", state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `parked end across the idle cadence survives stale and missing samples but needs a fresh one`() = runTest {
        // N4 (real probe through the tracking cache): a parked car on the 30 s idle
        // cadence produces samples up to ~60 s old at a watcher tick; freshness is 75 s.
        // A 75 s-old sample still counts, a null or over-75 s gap touches no timer, and
        // the end itself needs a fresh parked sample after the five minutes.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(
                state, backgroundScope, events = events, now = { now },
                parkedProbe = null,
            )

            // Driving first (gear 4 = D, moving), so the parked end is armed.
            setDriveSample(gear = 4, speed = 50, atMs = NOW_MS)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            val parkStart = NOW_MS + 10_000L
            now = parkStart
            setDriveSample(gear = 1, speed = 0, atMs = parkStart)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // Sample exactly 75 s old: still fresh information, timer keeps running.
            now = parkStart + 75_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertNotNull("a 75 s-old parked sample counts, no reset", state.current())

            // No sample at all: no information, the timer is untouched.
            now = parkStart + 120_000L
            (TrackingService.lastData as MutableStateFlow<DiParsData?>).value = null
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertNotNull(state.current())

            // Past five minutes but the only sample is far over the freshness bound:
            // a frozen sample must not end the route.
            now = parkStart + RouteStatusService.PARKED_END_MS + 10_000L
            setDriveSample(gear = 1, speed = 0, atMs = parkStart)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("no fresh sample, no end: $events", events.isEmpty())
            assertNotNull("the end needs a fresh parked sample", state.current())

            // Fresh parked sample: the timer survived both gaps, so the end fires now.
            setDriveSample(gear = 1, speed = 0, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("a parked end is silent: $events", events.isEmpty())
            assertNull("fresh sample after five minutes ends the route", state.current())
        } finally {
            clearDriveSample()
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `speed above zero resets the parked timer`() = runTest {
        // N4: one moving sample (here gear P with speed above 0) restarts the five
        // minutes; the original deadline passing must not end the route.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(
                state, backgroundScope, events = events, now = { now },
                parkedProbe = null,
            )

            setDriveSample(gear = 4, speed = 50, atMs = NOW_MS)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            val parkStart = NOW_MS + 10_000L
            now = parkStart
            setDriveSample(gear = 1, speed = 0, atMs = parkStart)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            now = parkStart + 240_000L
            setDriveSample(gear = 1, speed = 0, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertNotNull("four minutes parked, still driving the route", state.current())

            // Rolling again: the parked timer resets to zero.
            now = parkStart + 250_000L
            setDriveSample(gear = 1, speed = 12, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            val secondPark = now + 10_000L
            now = secondPark
            setDriveSample(gear = 1, speed = 0, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // The first parking's deadline passes with only 50 s on the new timer.
            now = parkStart + RouteStatusService.PARKED_END_MS + 10_000L
            setDriveSample(gear = 1, speed = 0, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("the reset timer must not end the route: $events", events.isEmpty())
            assertNotNull("speed reset the five-minute clock", state.current())

            now = secondPark + RouteStatusService.PARKED_END_MS
            setDriveSample(gear = 1, speed = 0, atMs = now)
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("the second parked end is silent: $events", events.isEmpty())
            assertNull("five minutes parked after the reset ends the route", state.current())
        } finally {
            clearDriveSample()
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route end watcher survives active guidance going silent`() = runTest {
        // The A9 fault directly: Google a11y GUIDANCE (hub active, seenActive=true) goes
        // quiet past ACTIVE_TIMEOUT_MS. Neither the activity guard nor facts expiry may
        // turn that silence into a route end.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Home street"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            now += NavGuidanceHub.ACTIVE_TIMEOUT_MS + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 60_000
            advanceTimeBy(3 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("active-guidance silence must not end the route: $events", events.isEmpty())
            assertNotNull("the tracked route survives guidance silence", state.current())
            assertTrue(service.current() is RouteStatusOutcome.Active)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `a new app-started route ends the old tracked route once and is kept`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            state.set(trackedGoogleRoute(destination = "Office park", startedAtMs = NOW_MS + 5_000))
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
            assertEquals("the replacement route is not cleared", "Office park", state.current()?.destination)

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no duplicate route-end event", 1, events.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `an add-stop reissue is a continuation and emits no ended event`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute(destinationLat = 52.0, destinationLon = 5.10))
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // The provider re-issues with a fresh stamp, coordinate routing text and the
            // new stop: same destination place, stops extending the old list.
            state.set(
                trackedGoogleRoute(
                    destination = "52,5.1",
                    waypoints = listOf("52,5.05"),
                    startedAtMs = NOW_MS + 5_000,
                    destinationLat = 52.0,
                    destinationLon = 5.10,
                ),
            )
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a stop reissue must not end the route: $events", events.isEmpty())
            assertEquals(listOf("52,5.05"), state.current()?.waypoints)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `a stop reissue that dropped stops is still a continuation`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(
                trackedGoogleRoute(
                    waypoints = listOf("Stop one", "Stop two"),
                    destinationLat = 52.0,
                    destinationLon = 5.10,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // Google dropped a stop that did not fit: the new list is a prefix of the old.
            state.set(
                trackedGoogleRoute(
                    destination = "52,5.1",
                    waypoints = listOf("Stop one"),
                    startedAtMs = NOW_MS + 5_000,
                    destinationLat = 52.0,
                    destinationLon = 5.10,
                ),
            )
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a shortened stop list must not end the route: $events", events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `the launch label commit does not look like a new route`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(
                trackedGoogleRoute(
                    destination = "52,5.1",
                    destinationLat = 52.0,
                    destinationLon = 5.10,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // Same launch stamp and waypoints; only the routing text became the human label.
            state.set(
                trackedGoogleRoute(
                    destination = "Home street",
                    destinationLat = 52.0,
                    destinationLon = 5.10,
                ),
            )
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a label commit must not end the route: $events", events.isEmpty())
            assertEquals("Home street", state.current()?.destination)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `a family switch is not misread as the notification being removed`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 600,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            var now = NOW_MS
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            // Yandex takes over the hub, then its notification is removed. Neither the
            // family switch nor the other family's removal stamp may end the tracked
            // Google route: the stamp is checked per guidance family.
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Foreign place", remainingTimeSec = 300),
                NavGuidanceHub.GuidanceFamily.YANDEX,
                nowMs = NOW_MS,
            )
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.YANDEX,
                nowMs = NOW_MS + 1_000L,
            )
            now = NOW_MS + 1_000L + RouteStatusService.REMOVAL_GRACE_MS
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a family switch must not end the route: $events", events.isEmpty())
            assertNotNull(state.current())
            val outcome = service.current() as RouteStatusOutcome.Active
            assertEquals("Home street", outcome.route.destination)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `another navigator arrival maneuver does not end the tracked route`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.update(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Foreign place"),
                ),
                NavGuidanceHub.Source.A11Y,
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("Yandex arrival must not end the Google route: $events", events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `a stale arrival maneuver from before the route launched does not end it`() = runTest {
        // N2: the hub holds a maneuver for a while; an arrival read before this route
        // started belongs to the previous trip and must not end the fresh route, even
        // in the route's own guidance family.
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Previous place"),
                ),
                nowMs = NOW_MS - 5_000L,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { NOW_MS })

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("a pre-launch arrival maneuver must not end the route: $events", events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `facts merged before the route launched never count as its notification`() = runTest {
        // A previous same-family route's facts (stamped before this route's launch) being
        // removed must not end the freshly tracked route: the removal stamp only counts
        // evidence seen at or after the tracked route started.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Previous place",
                    remainingTimeSec = 600,
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS - 10_000,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 1_000L,
            )
            now = NOW_MS + 1_000L + RouteStatusService.REMOVAL_GRACE_MS + 5_000L
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertTrue("predating facts must not end the route: $events", events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route status shows the tracked route while another navigator guides`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Foreign place",
                    remainingTimeSec = 360,
                    remainingDistanceMeters = 2_150,
                    arrivalTime = "14:15",
                ),
                NavGuidanceHub.GuidanceFamily.YANDEX,
                nowMs = NOW_MS,
            )
            val service = routeStatusService(state, backgroundScope)

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("Home street", route.destination)
            assertNull("foreign remaining time must not be borrowed", route.remainingMin)
            assertNull("foreign distance must not be borrowed", route.remainingKm)
            assertNull(route.nextManeuver)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `stale eta from before a tracked route replaced the hub route is not shown`() = runTest {
        // N6: the hub remembers a driver-started Google route (arrival 14:15) and goes
        // silent; the assistant then starts a new tracked route. The previous route's
        // arrival clock predates the tracked route and must not be presented as its ETA.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Previous place",
                    remainingTimeSec = 900,
                    remainingDistanceMeters = 9_000,
                    arrivalTime = "14:15",
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS,
            )
            val state = NavigationStateStore()
            val service = routeStatusService(state, backgroundScope, now = { now })

            // Hub silent past its TTLs; the tracked route starts only now.
            now = NOW_MS + 180_000L
            state.set(
                trackedGoogleRoute(destination = "New place", startedAtMs = NOW_MS + 120_000L),
            )

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("New place", route.destination)
            assertNull("the previous route's arrival clock must not be borrowed", route.eta)
            assertFalse("no stale borrowing happened", route.isStale)
            assertNull(route.remainingKm)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `stale eta seen after the tracked route started fills the silent hub route`() = runTest {
        // Positive control for N6: evidence of the tracked route's own navigator seen at
        // or after it started may fill the ETA when the hub goes silent, marked stale.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(
                    destination = "Home street",
                    remainingTimeSec = 900,
                    remainingDistanceMeters = 9_000,
                    arrivalTime = "14:15",
                    source = "google_notification",
                ),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 60_000L,
            )
            val service = routeStatusService(state, backgroundScope, now = { now })

            now = NOW_MS + 60_000L + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 30_000L
            val route = (service.current() as RouteStatusOutcome.Active).route

            assertEquals("Home street", route.destination)
            assertEquals("14:15", route.eta)
            assertTrue("the filled ETA is marked stale", route.isStale)
            assertNull("an old remaining sample is not presented as current", route.remainingKm)
            assertNull(route.remainingMin)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // --- Navdata-only route end (driver-started route, nothing stored) ---

    @Test
    fun `navdata-only route ends arrived on the live arrival maneuver`() = runTest {
        // No app-started route in the store: the watcher follows hub guidance alone and
        // the arrival maneuver ends it while guidance is still live, exactly once.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Driver place"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertNull("nothing is stored for a driver-started route", state.current())
            assertEquals(listOf("route to Driver place ended: arrived"), events.map { it.text })

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no duplicate route-end event", 1, events.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `navdata-only route stays stale through silence and ends silently after ten minutes`() = runTest {
        // T2/N2: hub silence never ends a driver-started route as cancelled. It serves
        // the last known facts marked stale (destination and arrival clock only), and
        // only ten minutes without any update ends it, without an event.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(
                        destination = "Driver place",
                        remainingTimeSec = 600,
                        remainingDistanceMeters = 5_000,
                        arrivalTime = "19:42",
                    ),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("ongoing guidance must not end the route: $events", events.isEmpty())

            now += NavGuidanceHub.ACTIVE_TIMEOUT_MS + 60_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("silence must never read as cancelled: $events", events.isEmpty())

            val stale = (service.current() as RouteStatusOutcome.Active).route
            assertEquals("Driver place", stale.destination)
            assertEquals("19:42", stale.eta)
            assertTrue("the expired sample is marked stale", stale.isStale)
            assertNull("an old remaining distance would read as current", stale.remainingKm)
            assertNull(stale.remainingMin)

            // Ten minutes after the last evidence the remembered route expires; the
            // silent end emits nothing and the route reads as none.
            now = NOW_MS + NavGuidanceHub.STALE_ROUTE_MS + 1_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("the ten-minute silent end emits no event: $events", events.isEmpty())
            assertEquals(RouteStatusOutcome.None, service.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `navdata-only route ends cancelled on the removal stamp after the grace`() = runTest {
        // The positive cancellation signal for a driver-started route is the guidance
        // notification removal stamp (10 s grace), not silence.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Driver place"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            NavGuidanceHub.noteNotificationRemoved(
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = NOW_MS + 1_000L,
            )
            // The stamp is consulted on the silent lane: past the hub TTLs (but well
            // inside the ten-minute stale window) and past the removal grace.
            now = NOW_MS + NavGuidanceHub.ACTIVE_TIMEOUT_MS + 20_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(listOf("route to Driver place ended: cancelled"), events.map { it.text })

            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no duplicate route-end event", 1, events.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `navdata-only route ends silently after five minutes parked`() = runTest {
        // N2 parked end on the hub-only lane: driving first, then parked; the end is
        // silent and forgets the remembered route.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            var parked: Boolean? = false
            val state = NavigationStateStore()
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Driver place"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            val service = routeStatusService(
                state, backgroundScope, events = events, now = { now },
                parkedProbe = { parked },
            )

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue(events.isEmpty())

            parked = true
            val parkStart = now
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            now = parkStart + RouteStatusService.PARKED_END_MS
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertTrue("a parked end is silent, never cancelled: $events", events.isEmpty())
            assertEquals(RouteStatusOutcome.None, service.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `leftover hub guidance after a tracked route ends does not emit a second event`() = runTest {
        // suppressNavdataRoute: the hub still reports the just-ended app-started route.
        // That leftover guidance must not be followed into a second end event, yet once
        // the hub has gone idle a later driver-started route is followed again.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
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
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())

            // Leftover guidance of the ended route: followed by neither watcher.
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("no second event for the leftover guidance", 1, events.size)

            // The hub going idle clears the suppression without emitting anything.
            now += NavGuidanceHub.ACTIVE_TIMEOUT_MS + 1_000
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(1, events.size)
            assertEquals(RouteStatusOutcome.None, service.current())

            // A later driver-started route is followed again; it ends silently after
            // ten minutes without an update, still with no second event for the first.
            val nextSeenMs = now + 1_000L
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Next place"),
                ),
                nowMs = nextSeenMs,
            )
            now = nextSeenMs
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(1, events.size)

            now = nextSeenMs + NavGuidanceHub.STALE_ROUTE_MS + 1_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(
                listOf("route to Home street ended: arrived"),
                events.map { it.text },
            )
            assertEquals(RouteStatusOutcome.None, service.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `an ended route does not return as a stale ghost when the navigator keeps posting`() = runTest {
        // N2 ended-route latch: leftover arrival-screen updates after the end re-arm
        // the hub memory; once the hub goes idle the watcher forgets that memory, so
        // route_status reads None instead of the finished trip as a stale ghost.
        NavGuidanceHub.reset()
        try {
            var now = NOW_MS
            val state = NavigationStateStore()
            state.set(trackedGoogleRoute())
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Home street", arrivalTime = "18:45"),
                ),
                nowMs = NOW_MS,
            )
            val events = mutableListOf<ConversationEvent>()
            val service = routeStatusService(state, backgroundScope, events = events, now = { now })

            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())

            // The navigator keeps posting its arrival screen after the end.
            val leftoverSeenMs = NOW_MS + 5_000L
            NavGuidanceHub.updateGoogle(
                NavGuidance(
                    maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                    etaSeconds = 600,
                    totalDistMeters = 5_000,
                    routeFacts = NavRouteFacts(destination = "Home street", arrivalTime = "18:45"),
                ),
                nowMs = leftoverSeenMs,
            )
            now = leftoverSeenMs
            advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals("the latch admits no second end event", 1, events.size)

            // The hub goes idle once: the re-armed memory is forgotten with it.
            now = leftoverSeenMs + NavGuidanceHub.ACTIVE_TIMEOUT_MS + 1_000L
            advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

            assertEquals(1, events.size)
            assertEquals(
                "no stale ghost of the ended route",
                RouteStatusOutcome.None,
                service.current(),
            )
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
