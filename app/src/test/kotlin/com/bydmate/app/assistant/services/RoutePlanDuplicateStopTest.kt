package com.bydmate.app.assistant.services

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
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavGuidanceHub
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `add_stop` duplicate guard (unit D): a stop the tracked Google plan already carries — its
 * current target, a remaining stop or the final destination — is answered with the
 * `already on the route` warning and changes nothing, in both strategies. Matching is by
 * normalized routing text, or by points within 80 m when at least one side is
 * coordinate-shaped; a different-shape re-add without a point on both sides is not matched.
 * Split out of [RoutePlanStarterTest] (detekt LargeClass); the provider boundary is mocked
 * there as here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RoutePlanDuplicateStopTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
    }

    @Before fun resetHubBefore() = NavGuidanceHub.reset()

    @After fun resetHub() = NavGuidanceHub.reset()

    private fun target(
        label: String,
        routing: String,
        lat: Double? = null,
        lon: Double? = null,
    ) = NavigationStateStore.RouteTarget(
        label = label,
        routingText = routing,
        lat = lat,
        lon = lon,
        precision = if (lat != null) AddressPrecision.HOUSE else AddressPrecision.UNKNOWN,
    )

    private val finalTarget = target("Home street", "52,5.1", 52.0, 5.1)
    private val finalTextTarget = target("Home street", "Home street 1")

    private class Fixture(scope: CoroutineScope) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val state = NavigationStateStore()
        val commands = mutableListOf<NavigationCommand>()
        val launchedUris = mutableListOf<Pair<String, String?>>()

        val starter = RouteStarter(
            context = mockk<Context>(relaxed = true),
            resolver = resolver,
            googleMaps = googleMaps,
            googlePackages = googlePackages,
            state = state,
            launcher = launcher,
            navigatorApps = FakeNavigatorAppsPort(),
            geocode = mockk(),
            travelTime = FakeTravelTimePort(),
            memory = FakeMemoryPort(),
            events = NavigationEventSink.None,
            scope = scope,
        ).apply {
            nowMs = { NOW }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
            routeLaunchWait = { }
        }

        init {
            every { googleMaps.id } returns GoogleMapsNavigationProvider.ID
            every { googleMaps.capabilities } returns NavigationCapabilities(
                canStart = true, canAddStop = true, canManageRoute = true, canObserveGuidance = true,
            )
            every { resolver.resolve() } returns googleMaps
            every { resolver.chosen() } returns RouteNavigatorUris.GOOGLE
            every { googlePackages.installedPackages() } returns listOf("com.google.android.apps.maps")
            every { launcher.launch(any(), any()) } answers {
                launchedUris += firstArg<String>() to secondArg<String?>()
                true
            }
            coEvery { googleMaps.execute(any()) } coAnswers {
                commands += firstArg<NavigationCommand>()
                NavigationResult.Ok("ok")
            }
        }

        fun assertNothingLaunched() {
            assertTrue("no provider command may be issued", commands.isEmpty())
            assertTrue("no preview or relaunch may be opened", launchedUris.isEmpty())
        }
    }

    /** The route-shape knobs a case varies; grouped to keep the builder signature small. */
    private data class PlanOptions(
        val strategy: GoogleMultistopMode = GoogleMultistopMode.LEGS,
        val destinationLat: Double? = 52.0,
        val destinationLon: Double? = 5.1,
        val destinationQuery: String = "52,5.1",
        val destination: String = "Home street",
    )

    private fun planRoute(
        current: NavigationStateStore.RouteTarget?,
        remaining: List<NavigationStateStore.RouteTarget>,
        options: PlanOptions = PlanOptions(),
    ) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = options.destination,
        waypoints = remaining.dropLast(1).map { it.routingText },
        startedAtMs = NOW - 1_000L,
        destinationLat = options.destinationLat,
        destinationLon = options.destinationLon,
        routingQuery = options.destinationQuery,
        currentTarget = current,
        remainingStops = remaining,
        strategy = options.strategy,
    )

    private fun addStop(destination: RouteDestination) =
        RouteLaunchRequest(destination = destination, mode = RouteMode.ADD_STOP)

    private fun assertDuplicate(
        outcome: RouteLaunchOutcome.StopAdded,
        mode: String,
        guidingTo: String,
        destination: String,
    ) {
        assertEquals(listOf("already on the route"), outcome.warnings)
        assertEquals(mode, outcome.mode)
        assertEquals(guidingTo, outcome.guidingTo)
        assertEquals(destination, outcome.destination)
        assertFalse("a duplicate must never relaunch", outcome.relaunched)
    }

    @Test fun `legs add stop repeating the current target by normalized text changes nothing`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street")
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))
        val seeded = f.state.current()

        val outcome = f.starter.launch(
            addStop(RouteDestination.Text("  stop   ONE street ", "Stop one again")),
        ) as RouteLaunchOutcome.StopAdded

        assertDuplicate(outcome, "legs", "Stop one", "Stop one again")
        f.assertNothingLaunched()
        assertEquals("the tracked plan is untouched", seeded, f.state.current())
    }

    @Test fun `native add stop repeating a remaining stop within eighty metres changes nothing`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "52.2,5.2", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget), PlanOptions(strategy = GoogleMultistopMode.NATIVE)))
        val seeded = f.state.current()

        // About 55 m from stop two's point, coordinate-shaped on both sides.
        val outcome = f.starter.launch(
            addStop(RouteDestination.Coordinates(52.3005, 5.3, "Stop two again")),
        ) as RouteLaunchOutcome.StopAdded

        assertDuplicate(outcome, "native", "Stop one", "Stop two again")
        f.assertNothingLaunched()
        assertEquals("the tracked plan is untouched", seeded, f.state.current())
    }

    // Mixed shapes, both carrying a point: the planned stop is named by its address with an
    // anchored point, the re-add is coordinate-shaped metres away — one stop, already on the route.
    @Test fun `legs add stop repeating an anchored address stop by nearby coordinates changes nothing`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))
        val seeded = f.state.current()

        val outcome = f.starter.launch(
            addStop(RouteDestination.Coordinates(52.2001, 5.2, "Stop one by coords")),
        ) as RouteLaunchOutcome.StopAdded

        assertDuplicate(outcome, "legs", "Stop one", "Stop one by coords")
        f.assertNothingLaunched()
        assertEquals("the tracked plan is untouched", seeded, f.state.current())
    }

    @Test fun `legs add stop repeating the final destination by normalized text changes nothing`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street")
        f.state.set(
            planRoute(
                stopOne,
                listOf(finalTextTarget),
                PlanOptions(destinationLat = null, destinationLon = null, destinationQuery = "Home street 1"),
            ),
        )
        val seeded = f.state.current()

        val outcome = f.starter.launch(
            addStop(RouteDestination.Text("home   STREET 1", "Home")),
        ) as RouteLaunchOutcome.StopAdded

        assertDuplicate(outcome, "legs", "Stop one", "Home")
        f.assertNothingLaunched()
        assertEquals("the tracked plan is untouched", seeded, f.state.current())
    }

    // Legacy route without a plan target: the final destination comes from the route's own
    // destination fields, and guidingTo falls back to the matched final label.
    @Test fun `add stop repeating the final destination of a targetless route changes nothing`() = runTest {
        val f = Fixture(backgroundScope)
        f.state.set(
            planRoute(
                current = null,
                remaining = emptyList(),
                PlanOptions(destinationLat = null, destinationLon = null, destinationQuery = "Home street 1"),
            ),
        )
        val seeded = f.state.current()

        val outcome = f.starter.launch(
            addStop(RouteDestination.Text("HOME street 1", "Home")),
        ) as RouteLaunchOutcome.StopAdded

        assertDuplicate(outcome, "legs", "Home street", "Home")
        f.assertNothingLaunched()
        assertEquals("the tracked route is untouched", seeded, f.state.current())
    }

    // Two distinct named places near each other stay separate: the planned target carries a
    // point but an address routing text, and the new stop is address text without a point,
    // so the coordinate branch cannot merge them.
    @Test fun `distinct named address stop near an anchored planned stop is appended`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))

        val outcome = f.starter.launch(
            addStop(RouteDestination.Text("Bakery street 9", "Bakery")),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals(emptyList<String>(), outcome.warnings)
        assertEquals("legs", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertFalse(outcome.relaunched)
        f.assertNothingLaunched()
        assertEquals(
            listOf("Stop two", "Bakery", "Home street"),
            f.state.current()?.remainingStops?.map { it.label },
        )
    }

    // Documented cross-shape gap, first direction: the planned stop is coordinate-shaped
    // but the re-added address-text stop carries no point, so no match and it appends.
    @Test fun `address-text re-add of a coordinate-shaped planned stop is not matched`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street")
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))

        val outcome = f.starter.launch(
            addStop(RouteDestination.Text("Stop two street", "Stop two by street")),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals(emptyList<String>(), outcome.warnings)
        assertFalse(outcome.relaunched)
        f.assertNothingLaunched()
        assertEquals(
            listOf("Stop two", "Stop two by street", "Home street"),
            f.state.current()?.remainingStops?.map { it.label },
        )
    }

    // Documented cross-shape gap, reverse direction: the planned text target has no anchor
    // point, so a coordinate re-add cannot be matched against it and appends.
    @Test fun `coordinate re-add of an unanchored text planned stop is not matched`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "Stop one street")
        val stopTwo = target("Stop two", "Stop two street")
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))

        val outcome = f.starter.launch(
            addStop(RouteDestination.Coordinates(52.3, 5.3, "Stop two by coords")),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals(emptyList<String>(), outcome.warnings)
        assertFalse(outcome.relaunched)
        f.assertNothingLaunched()
        assertEquals(
            listOf("Stop two", "Stop two by coords", "Home street"),
            f.state.current()?.remainingStops?.map { it.label },
        )
    }

    // Coordinate-shaped on both sides but beyond the 80 m radius: a new stop, appended.
    @Test fun `coordinate stop beyond eighty metres from every planned stop is appended`() = runTest {
        val f = Fixture(backgroundScope)
        val stopOne = target("Stop one", "52.2,5.2", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.state.set(planRoute(stopOne, listOf(stopTwo, finalTarget)))

        val outcome = f.starter.launch(
            addStop(RouteDestination.Coordinates(52.31, 5.3, "Far bakery")),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals(emptyList<String>(), outcome.warnings)
        assertEquals("legs", outcome.mode)
        assertFalse(outcome.relaunched)
        f.assertNothingLaunched()
        assertEquals(
            listOf("Stop two", "Far bakery", "Home street"),
            f.state.current()?.remainingStops?.map { it.label },
        )
    }
}
