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
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * Wave B route-plan starts and stops through the real [RouteStarter] over a mocked Google
 * provider: `legs` append/relaunch (D2.3), `native` preview + Start press + confirmation
 * (D2.4), plain single destinations unchanged, and the D2.6 refusal. Command and URI captures
 * pin the D2.1 invariant at the provider boundary. Robolectric because the preview URL is
 * built through android.net.Uri.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RoutePlanStarterTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
    }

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
    private val stopOneCoords = RouteDestination.Coordinates(52.2, 5.2, "Stop one")
    private val stopTwoCoords = RouteDestination.Coordinates(52.3, 5.3, "Stop two")
    private val homeCoords = RouteDestination.Coordinates(52.0, 5.1, "Home street")

    private class Fixture(scope: CoroutineScope, mode: GoogleMultistopMode) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val geocode: GeocodeChain = mockk()
        val state = NavigationStateStore()
        val commands = mutableListOf<NavigationCommand>()
        val launchedUris = mutableListOf<Pair<String, String?>>()
        val waits = mutableListOf<Long>()
        var a11yConnected = true
        var buttonVisibleAfterLaunch = true
        var clickResult = true
        var confirmGuidanceOnClick = true
        var clicks = 0

        /** When set, guidance appears this many recorded waits after the Start press. */
        var confirmDelayWaits: Int? = null
        private var pendingConfirmAtWait = -1

        val starter = RouteStarter(
            context = mockk<Context>(relaxed = true),
            resolver = resolver,
            googleMaps = googleMaps,
            googlePackages = googlePackages,
            state = state,
            launcher = launcher,
            navigatorApps = FakeNavigatorAppsPort(),
            geocode = geocode,
            travelTime = FakeTravelTimePort(),
            memory = FakeMemoryPort(),
            events = NavigationEventSink.None,
            scope = scope,
            googleMultistopMode = { mode },
        ).apply {
            nowMs = { NOW }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
            routeLaunchWait = { ms ->
                waits += ms
                if (waits.size == pendingConfirmAtWait) confirmGuidanceInHub()
            }
            autoGoAccessibilityConnected = { a11yConnected }
            googleStartButtonVisible = { buttonVisibleAfterLaunch && launchedUris.isNotEmpty() && clicks == 0 }
            googleStartButtonClick = {
                clicks++
                if (clickResult && confirmGuidanceOnClick) confirmGuidanceInHub()
                confirmDelayWaits?.let { pendingConfirmAtWait = waits.size + it }
                clickResult
            }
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

        fun seedPlan(
            current: NavigationStateStore.RouteTarget,
            remaining: List<NavigationStateStore.RouteTarget>,
            strategy: GoogleMultistopMode = GoogleMultistopMode.LEGS,
        ) {
            state.set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Home street",
                    waypoints = remaining.dropLast(1).map { it.routingText },
                    startedAtMs = NOW - 1_000L,
                    destinationLat = 52.0,
                    destinationLon = 5.1,
                    routingQuery = "52,5.1",
                    currentTarget = current,
                    remainingStops = remaining,
                    strategy = strategy,
                ),
            )
        }

        fun confirmGuidanceInHub() {
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
                nowMs = NOW,
            )
        }
    }

    @Test fun `plain single destination keeps the auto-start form and a null mode`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)

        val outcome = f.starter.launch(RouteLaunchRequest(homeCoords)) as RouteLaunchOutcome.Started

        assertNull(outcome.mode)
        assertNull(outcome.guidingTo)
        assertFalse(outcome.relaunched)
        val start = f.commands.single() as NavigationCommand.Start
        assertEquals("52,5.1", start.destination)
        assertEquals(emptyList<String>(), start.waypoints)
        val tracked = f.state.current()
        assertEquals(finalTarget, tracked?.currentTarget)
        assertEquals(emptyList<NavigationStateStore.RouteTarget>(), tracked?.remainingStops)
        assertEquals(GoogleMultistopMode.LEGS, tracked?.strategy)
    }

    // D3.5: a text final destination re-geocoded only at AREA level leaves the plan's final
    // target and the route-level coordinates unset; the labels stay.
    @Test fun `an imprecise final anchor leaves the plan without coordinates`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        coEvery { f.geocode.anchor("Home street 1") } returns RouteAnchor(52.0, 5.1, AddressPrecision.AREA)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("Home street 1", "Home street"),
                via = listOf(stopOneCoords),
            ),
        ) as RouteLaunchOutcome.Started

        assertEquals("legs", outcome.mode)
        val tracked = f.state.current()
        assertEquals("Home street", tracked?.destination)
        assertNull("no route-level coordinates from an AREA anchor", tracked?.destinationLat)
        assertNull(tracked?.destinationLon)
        val final = tracked?.remainingStops?.lastOrNull()
        assertEquals("Home street", final?.label)
        assertNull("the final target keeps no coordinates", final?.lat)
        assertEquals(AddressPrecision.UNKNOWN, final?.precision)
    }

    // D3.5 counterpart: a STREET-level final anchor fills the final target and route coords.
    @Test fun `a street-level final anchor fills the plan coordinates`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        coEvery { f.geocode.anchor("Home street 1") } returns RouteAnchor(52.0, 5.1, AddressPrecision.STREET)

        f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("Home street 1", "Home street"),
                via = listOf(stopOneCoords),
            ),
        )

        val tracked = f.state.current()
        assertEquals(52.0, tracked?.destinationLat)
        assertEquals(5.1, tracked?.destinationLon)
        val final = tracked?.remainingStops?.lastOrNull()
        assertEquals(52.0, final?.lat)
        assertEquals(AddressPrecision.STREET, final?.precision)
    }

    @Test fun `add stop with pending stops appends without relaunching`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        val stopOne = target("Stop one", "Stop one street")
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.seedPlan(stopOne, listOf(stopTwo, finalTarget))

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals("legs", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertFalse("appending to the plan must not relaunch guidance", outcome.relaunched)
        assertTrue("no provider command may be issued", f.commands.isEmpty())
        assertTrue(f.launchedUris.isEmpty())
        val tracked = f.state.current()
        assertEquals(stopOne, tracked?.currentTarget)
        assertEquals(listOf("Stop two", "Fuel stop", "Home street"), tracked?.remainingStops?.map { it.label })
        assertEquals(listOf("Stop one street", "52.3,5.3", "52.4,5.4"), tracked?.waypoints)
    }

    @Test fun `add stop while heading to the final destination relaunches to the stop`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        f.seedPlan(finalTarget, emptyList())

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals("legs", outcome.mode)
        assertEquals("Fuel stop", outcome.guidingTo)
        assertTrue(outcome.relaunched)
        val start = f.commands.single() as NavigationCommand.Start
        assertEquals("52.4,5.4", start.destination)
        assertEquals(emptyList<String>(), start.waypoints)
        val tracked = f.state.current()
        assertEquals("Fuel stop", tracked?.currentTarget?.label)
        assertEquals(listOf(finalTarget), tracked?.remainingStops)
    }

    @Test fun `add stop with google guidance but no tracked plan asks for the final destination`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        f.confirmGuidanceInHub()

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NEEDS_FINAL_DESTINATION), outcome)
        assertTrue("D2.6 launches nothing", f.commands.isEmpty() && f.launchedUris.isEmpty())
        assertNull("D2.6 commits no state", f.state.current())
    }

    @Test fun `native start presses Start and confirms guidance`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords, stopTwoCoords)),
        ) as RouteLaunchOutcome.Started

        assertEquals("native", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertFalse(outcome.relaunched)
        assertEquals(1, f.clicks)
        val uri = f.launchedUris.single().first
        assertTrue("preview carries the stops: $uri", uri.contains("waypoints=") && uri.contains("%7C"))
        assertFalse("preview never carries dir_action: $uri", uri.contains("dir_action"))
        assertTrue("native opens the preview directly, no provider start", f.commands.isEmpty())
        val tracked = f.state.current()
        assertEquals(GoogleMultistopMode.NATIVE, tracked?.strategy)
        assertEquals("Stop one", tracked?.currentTarget?.label)
        assertEquals(listOf("Stop two", "Home street"), tracked?.remainingStops?.map { it.label })
        assertNull(tracked?.previewDeadlineMs)
        assertEquals(NOW, tracked?.startedAtMs)
    }

    // D2.4 is multi-stop only: a plain single destination under the native setting keeps
    // today's documented auto-start form (dir_action=navigate via the provider start, no
    // preview, no Start-button press) and reports no mode.
    @Test fun `native single destination keeps the auto-start form and a null mode`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)

        val outcome = f.starter.launch(RouteLaunchRequest(homeCoords)) as RouteLaunchOutcome.Started

        assertNull(outcome.mode)
        assertNull(outcome.guidingTo)
        assertFalse(outcome.relaunched)
        val start = f.commands.single() as NavigationCommand.Start
        assertEquals("52,5.1", start.destination)
        assertEquals("a guidance start carries no waypoints (D2.1)", emptyList<String>(), start.waypoints)
        assertTrue("no preview URI is opened for a single destination", f.launchedUris.isEmpty())
        assertEquals("the Start-button seams are never consulted", 0, f.clicks)
    }

    // Guidance that only appears after a couple of polls, still inside the confirm window,
    // confirms the native start.
    @Test fun `native start confirmed on a later poll still starts`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.confirmGuidanceOnClick = false
        f.confirmDelayWaits = 2

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        ) as RouteLaunchOutcome.Started

        assertEquals("native", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertEquals(1, f.clicks)
        assertNull(f.state.current()?.previewDeadlineMs)
    }

    // A hub stamp from BEFORE the preview launch must not confirm it: only guidance seen
    // since the preview opened counts.
    @Test fun `native start ignores guidance stamped before the preview launch`() = runTest {
        NavGuidanceHub.reset()
        NavGuidanceHub.updateGoogle(
            NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
            nowMs = NOW - 1_000L,
        )
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.confirmGuidanceOnClick = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("native", outcome.mode)
        assertEquals(1, f.clicks)
        assertEquals(NOW + 120_000L, f.state.current()?.previewDeadlineMs)
    }

    // Guidance from a foreign navigator family never confirms a Google preview.
    @Test fun `native start is not confirmed by another navigator family`() = runTest {
        NavGuidanceHub.reset()
        NavGuidanceHub.update(
            NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
            NavGuidanceHub.Source.NOTIFICATION,
            nowMs = NOW,
        )
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.confirmGuidanceOnClick = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("native", outcome.mode)
        assertEquals(1, f.clicks)
        assertEquals(NOW + 120_000L, f.state.current()?.previewDeadlineMs)
    }

    @Test fun `native start without a visible Start button shows the preview and records the plan`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.buttonVisibleAfterLaunch = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords, stopTwoCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("google_maps", outcome.provider)
        assertEquals("Home street", outcome.destination)
        assertEquals("intermediate stops only, final destination excluded", 2, outcome.stopCount)
        assertEquals("native", outcome.mode)
        assertEquals(0, f.clicks)
        val tracked = f.state.current()
        assertEquals(GoogleMultistopMode.NATIVE, tracked?.strategy)
        assertEquals(NOW + 120_000L, tracked?.previewDeadlineMs)
        assertEquals("Stop one", tracked?.currentTarget?.label)
    }

    @Test fun `native start with accessibility off shows the preview and never presses`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.a11yConnected = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("native", outcome.mode)
        assertEquals(1, outcome.stopCount)
        assertEquals(0, f.clicks)
        assertEquals(NOW + 120_000L, f.state.current()?.previewDeadlineMs)
    }

    @Test fun `native start with a refused press shows the preview`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.clickResult = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords, stopTwoCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals(1, f.clicks)
        assertEquals(2, outcome.stopCount)
        assertEquals("native", outcome.mode)
    }

    @Test fun `native start pressed but unconfirmed shows the preview`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.confirmGuidanceOnClick = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords, stopTwoCoords)),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals(1, f.clicks)
        assertEquals(2, outcome.stopCount)
        assertEquals(NOW + 120_000L, f.state.current()?.previewDeadlineMs)
    }

    @Test fun `native button wait is capped by the remaining post-launch deadline`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.buttonVisibleAfterLaunch = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                homeCoords,
                via = listOf(stopOneCoords),
                postLaunchDeadlineMs = NOW + 2_000L,
            ),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("native", outcome.mode)
        assertEquals(
            "minOf(NATIVE_START_CONFIRM_MS, remaining deadline) bounds the button wait",
            2_000L,
            f.waits.sum(),
        )
    }

    @Test fun `native launch failure when maps is not installed is a failure not a preview`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        every { f.googlePackages.installedPackages() } returns emptyList()

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED), outcome)
        assertNull(f.state.current())
        assertTrue(f.launchedUris.isEmpty())
    }

    @Test fun `native launch with an over-long URL is a failure not a preview`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Text("x".repeat(3_000), "Far away"),
                via = listOf(stopOneCoords),
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED), outcome)
        assertNull(f.state.current())
        assertTrue(f.launchedUris.isEmpty())
    }

    @Test fun `native add stop reopens the preview with every stop and confirms`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        val stopOne = target("Stop one", "52.2,5.2", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.seedPlan(stopOne, listOf(stopTwo, finalTarget), GoogleMultistopMode.NATIVE)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals("native", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        assertTrue(outcome.relaunched)
        assertEquals(1, f.clicks)
        val uri = f.launchedUris.single().first
        assertTrue(uri.contains("waypoints="))
        assertFalse(uri.contains("dir_action"))
        val tracked = f.state.current()
        assertEquals(listOf("Stop two", "Fuel stop", "Home street"), tracked?.remainingStops?.map { it.label })
        assertNull(tracked?.previewDeadlineMs)
    }
}
