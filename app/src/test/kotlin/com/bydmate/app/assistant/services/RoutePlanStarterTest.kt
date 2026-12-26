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
import com.bydmate.app.media.GoogleMapsScreen
import kotlinx.coroutines.test.runCurrent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
@Suppress("LargeClass") // one route-plan scenario per test over one shared fixture
@OptIn(ExperimentalCoroutinesApi::class)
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

    private class Fixture(
        scope: CoroutineScope,
        mode: GoogleMultistopMode,
        val planLock: RoutePlanLock = RoutePlanLock(),
    ) {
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

        /** Mutable clock: stays at [NOW] unless [advanceClockOnWait] advances it per wait. */
        var clockMs = NOW
        var advanceClockOnWait = false

        /** The Start button becomes visible only after this many recorded waits. */
        var buttonAfterWaits = 0

        /** Guidance is seeded into the hub when this many waits have been recorded. */
        var guidanceAtWait: Int? = null

        /** Confirmations write notification-only route facts instead of active guidance. */
        var confirmWithFactsOnly = false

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
            planLock = planLock,
        ).apply {
            nowMs = { clockMs }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
            routeLaunchWait = { ms ->
                waits += ms
                if (advanceClockOnWait) clockMs += ms
                if (waits.size == pendingConfirmAtWait) confirmGuidanceInHub()
                if (waits.size == guidanceAtWait) confirmGuidanceInHub()
            }
            autoGoAccessibilityConnected = { a11yConnected }
            googleStartButtonVisible = {
                buttonVisibleAfterLaunch && launchedUris.isNotEmpty() && clicks == 0 && waits.size >= buttonAfterWaits
            }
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
            if (confirmWithFactsOnly) {
                NavGuidanceHub.updateRouteFacts(
                    NavRouteFacts(
                        destination = "Home street",
                        remainingDistanceMeters = 5_000,
                        remainingTimeSec = 600,
                        updatedAtMs = clockMs,
                    ),
                    NavGuidanceHub.GuidanceFamily.GOOGLE,
                    nowMs = clockMs,
                )
            } else {
                NavGuidanceHub.updateGoogle(
                    NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
                    nowMs = clockMs,
                )
            }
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

    // Bounded restore: a restore still running at the deadline is not waited for and is not a
    // failure, so a confirmed Start stays Started with the plan committed; the pair comes back
    // later. Timeline on the advancing clock: 750 ms settle leaves 9250 ms of the 10 s
    // deadline; the restore delay and the restore run on the restore scope.
    @Test fun `native start with a slow split restore returns at the deadline as started`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.advanceClockOnWait = true
        val splitPair = SplitPair("com.google.android.apps.maps", "com.byd.music", SplitSide.LEFT)
        var exitCalls = 0
        var restoreCalls = 0
        f.starter.splitActivePair = { splitPair }
        f.starter.splitExit = { exitCalls++; true }
        var restored = false
        f.starter.splitRestore = { restoreCalls++; delay(60_000L); restored = true; true }

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                homeCoords,
                via = listOf(stopOneCoords),
                postLaunchDeadlineMs = NOW + 10_000L,
            ),
        ) as RouteLaunchOutcome.Started

        assertEquals("native", outcome.mode)
        assertEquals("Start was really pressed", 1, f.clicks)
        assertEquals("the active split is exited before the launch", 1, exitCalls)
        assertEquals("the hanging restore is attempted exactly once", 1, restoreCalls)
        assertTrue("returned at ${testScheduler.currentTime}", testScheduler.currentTime <= 10_300L)
        assertFalse("the restore is still running at return", restored)
        val tracked = f.state.current()
        assertEquals(GoogleMultistopMode.NATIVE, tracked?.strategy)
        assertEquals("Stop one", tracked?.currentTarget?.label)
        assertEquals(listOf("Home street"), tracked?.remainingStops?.map { it.label })
        assertNull(tracked?.previewDeadlineMs)
        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue("the pair still comes back", restored)
    }

    // A route that takes Maps 15 s to calculate: the tool reports the preview, the late presser
    // presses once the button shows. An ignored press never turns into a claimed start.
    @Test fun `native start on a slow route reports the preview and presses later`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.advanceClockOnWait = true
        f.confirmGuidanceOnClick = false
        val pressedAt = mutableListOf<Long>()
        f.starter.googleScreen = {
            val shown = f.launchedUris.isNotEmpty()
            GoogleMapsScreen(windowFound = true, preview = shown, previewKey = "new".takeIf { shown })
        }
        f.starter.googleStartButtonVisible = { f.launchedUris.isNotEmpty() && f.clockMs - NOW >= 15_000L }
        f.starter.googleStartButtonClick = {
            pressedAt += f.clockMs - NOW
            true
        }
        f.starter.lateStartWait = { ms -> f.clockMs += ms }

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        )

        assertEquals(RouteLaunchOutcome.PreviewShown::class, outcome::class)
        assertTrue("the button was not there while the tool ran", pressedAt.isEmpty())
        runCurrent()
        assertEquals(listOf(15_000L, 17_000L, 19_000L), pressedAt)
        assertTrue("still only a preview", f.state.current()?.previewDeadlineMs != null)
    }

    /**
     * A preview with a header is up before the launch and stays up, Start included; the launch
     * changes its header only when [headerAfterLaunch] differs. Returns the press times.
     */
    private fun Fixture.previewAlreadyUp(headerAfterLaunch: String = "OLD"): List<Long> {
        val pressedAt = mutableListOf<Long>()
        advanceClockOnWait = true
        starter.googleScreen = {
            val key = if (launchedUris.isEmpty()) "OLD" else headerAfterLaunch
            GoogleMapsScreen(windowFound = true, preview = true, previewKey = key)
        }
        starter.googleStartButtonVisible = { pressedAt.isEmpty() }
        starter.googleStartButtonClick = {
            pressedAt += clockMs - NOW
            confirmGuidanceInHub()
            true
        }
        starter.lateStartWait = { ms -> clockMs += ms }
        return pressedAt
    }

    /** The tracked plan is a preview of stop one and home; [previewDeadlineMs] null once confirmed. */
    private fun Fixture.seedPreview(stop: String, previewDeadlineMs: Long?) {
        seedPlan(target("Stop one", stop), listOf(finalTarget), GoogleMultistopMode.NATIVE)
        state.set(state.current()!!.copy(previewDeadlineMs = previewDeadlineMs))
    }

    @Test fun `an unchanged preview that is not this trip's is never pressed`() = runTest {
        val plans: Map<String, (Fixture) -> Unit> = mapOf(
            "no tracked plan" to { _ -> },
            "preview of other stops" to { it.seedPreview("52.9,5.9", NOW + 60_000L) },
            "same stops already confirmed" to { it.seedPreview("52.2,5.2", null) },
        )
        for ((name, seed) in plans) {
            NavGuidanceHub.reset()
            val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
            val pressedAt = f.previewAlreadyUp()
            seed(f)

            val outcome = f.starter.launch(RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)))
            runCurrent()

            assertEquals(name, RouteLaunchOutcome.PreviewShown::class, outcome::class)
            assertTrue("$name: the late presser ran to its end", f.clockMs - NOW >= 55_000L)
            assertEquals(name, emptyList<Long>(), pressedAt)
        }
    }

    @Test fun `an unchanged preview of exactly the same stops is pressed after the settle`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        val pressedAt = f.previewAlreadyUp()
        f.seedPreview("52.2,5.2", NOW + 60_000L)

        val outcome = f.starter.launch(RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)))

        assertEquals(RouteLaunchOutcome.Started::class, outcome::class)
        assertEquals(listOf(3_500L), pressedAt)
    }

    @Test fun `a preview whose header the launch changed is pressed`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        val pressedAt = f.previewAlreadyUp(headerAfterLaunch = "NEW")

        val outcome = f.starter.launch(RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)))

        assertEquals(RouteLaunchOutcome.Started::class, outcome::class)
        assertEquals(listOf(0L), pressedAt)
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

    // add_stop follows the tracked plan's recorded strategy, not the current setting: a legs
    // plan under a native setting still appends without relaunching.
    @Test fun `add stop on a legs plan appends even when the setting is native`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        val stopOne = target("Stop one", "Stop one street")
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.seedPlan(stopOne, listOf(stopTwo, finalTarget), GoogleMultistopMode.LEGS)

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        ) as RouteLaunchOutcome.StopAdded

        assertEquals("legs", outcome.mode)
        assertFalse(outcome.relaunched)
        assertTrue("no preview is reopened for a legs plan", f.launchedUris.isEmpty() && f.commands.isEmpty())
        assertEquals(
            listOf("Stop two", "Fuel stop", "Home street"),
            f.state.current()?.remainingStops?.map { it.label },
        )
    }

    // And the converse: a native plan under a legs setting still reopens the native preview.
    @Test fun `add stop on a native plan reopens the preview even when the setting is legs`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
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
        assertTrue(outcome.relaunched)
        assertEquals(1, f.clicks)
        assertTrue("the native preview reopened", f.launchedUris.isNotEmpty())
    }

    // Native add_stop offers only the stops still ahead: a stop already passed (dropped from
    // the tracked plan by the native progress pop below) is not included in the reopened
    // preview, even though it was part of the plan when the watcher last ticked.
    @Test fun `native add stop preview includes pending stops but not passed stops`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        val stopOne = target("Stop one", "52.2,5.2", 52.2, 5.2)
        val stopTwo = target("Stop two", "52.3,5.3", 52.3, 5.3)
        f.seedPlan(stopOne, listOf(stopTwo, finalTarget), GoogleMultistopMode.NATIVE)
        val progress = NativeStopProgress(
            object : com.bydmate.app.agent.place.CurrentLocationSource {
                override fun current() = RouteAnchor(52.2, 5.2)
            },
        )
        val popped = progress.onTick(
            f.state.current()!!,
            NavGuidanceHub.Snapshot(),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        ).route
        assertEquals("precondition: the passed stop was popped", stopTwo, popped.currentTarget)
        f.state.set(popped)

        f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        val decoded = android.net.Uri.decode(f.launchedUris.single().first)
        assertTrue("pending stop is in the preview: $decoded", decoded.contains("52.3,5.3"))
        assertTrue("the new stop is in the preview: $decoded", decoded.contains("52.4,5.4"))
        assertFalse("the passed stop is gone from the preview: $decoded", decoded.contains("52.2,5.2"))
    }

    // Notification-only confirmation: route facts without active guidance confirm the Start
    // press of a native start.
    @Test fun `native start confirmed by notification-only route facts starts`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.confirmWithFactsOnly = true

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords)),
        ) as RouteLaunchOutcome.Started

        assertEquals("native", outcome.mode)
        assertEquals(1, f.clicks)
        assertFalse(
            "premise: the hub never became actively guiding",
            NavGuidanceHub.snapshot(f.clockMs).active,
        )
        assertNull(f.state.current()?.previewDeadlineMs)
    }

    // Notification-only facts also count as untracked Google guidance for the D2.6 refusal.
    @Test fun `add stop with only notification-only facts and no plan asks for the final destination`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        f.confirmWithFactsOnly = true
        f.confirmGuidanceInHub()

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                mode = RouteMode.ADD_STOP,
            ),
        )

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NEEDS_FINAL_DESTINATION), outcome)
        assertTrue(f.commands.isEmpty() && f.launchedUris.isEmpty())
        assertNull(f.state.current())
    }

    // The confirmation window is measured from the actual Start press: guidance stamped
    // after the preview launched but before the press does not confirm the start.
    @Test fun `native guidance stamped before the start press does not confirm`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.advanceClockOnWait = true
        f.buttonAfterWaits = 6 // press lands 3000 ms after the launch on the advancing clock
        f.guidanceAtWait = 2 // guidance appears 1000 ms in, still before the press
        f.confirmGuidanceOnClick = false

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                homeCoords,
                via = listOf(stopOneCoords),
                postLaunchDeadlineMs = NOW + 4_000L,
            ),
        )

        assertEquals("pre-press guidance must not confirm", RouteLaunchOutcome.PreviewShown::class, outcome::class)
        assertEquals(1, f.clicks)
    }

    // The press-anchored window is capped by the tool deadline without subtracting it twice:
    // late guidance past the deadline never confirms, and total waiting stops at the deadline.
    @Test fun `native confirmation is capped by the tool deadline measured from the press`() = runTest {
        NavGuidanceHub.reset()
        val f = Fixture(backgroundScope, GoogleMultistopMode.NATIVE)
        f.advanceClockOnWait = true
        f.buttonAfterWaits = 6
        f.confirmGuidanceOnClick = false
        f.confirmDelayWaits = 10 // guidance would only appear long after the deadline

        val outcome = f.starter.launch(
            RouteLaunchRequest(
                homeCoords,
                via = listOf(stopOneCoords),
                postLaunchDeadlineMs = NOW + 4_000L,
            ),
        ) as RouteLaunchOutcome.PreviewShown

        assertEquals("native", outcome.mode)
        assertEquals(1, f.clicks)
        assertEquals(
            "button wait (6x500) + press readback (500) + confirm polls (2x250) stop exactly at the deadline",
            4_000L,
            f.waits.sum(),
        )
        assertEquals("the advancing clock agrees with the recorded waits", 4_000L, f.clockMs - NOW)
    }

    // An explicit app="google maps" resolves the Google plan path even when the configured
    // navigator (resolver.resolve) is a legacy provider.
    @Test fun `explicit google maps app takes the google plan path`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        val legacy = mockk<com.bydmate.app.agent.nav.NavigationProvider>(relaxed = true)
        every { legacy.id } returns "yandex_navi"
        every { legacy.capabilities } returns NavigationCapabilities(
            canStart = true, canAddStop = true, canManageRoute = true, canObserveGuidance = true,
        )
        every { f.resolver.resolve() } returns legacy
        // Discriminates F9: the configured navigator is Yandex, so the pre-F9 condition
        // (provider is Google AND chosen() is Google) would take the legacy path here.
        every { f.resolver.chosen() } returns RouteNavigatorUris.YANDEX

        val outcome = f.starter.launch(
            RouteLaunchRequest(homeCoords, via = listOf(stopOneCoords), app = "google maps"),
        ) as RouteLaunchOutcome.Started

        assertEquals("legs", outcome.mode)
        assertEquals("Stop one", outcome.guidingTo)
        val start = f.commands.single() as NavigationCommand.Start
        assertEquals("legs launches to the first stop alone", "52.2,5.2", start.destination)
        assertEquals(emptyList<String>(), start.waypoints)
    }

    // A concurrent add_stop waits behind the shared plan lock while a leg advance is in its
    // launch, then appends to the advanced plan instead of being lost or interleaved.
    @Test fun `add stop during a leg advance is not lost`() = runTest {
        val f = Fixture(backgroundScope, GoogleMultistopMode.LEGS)
        val stopOne = target("Stop one", "52.1,5.1", 52.1, 5.1)
        val stopTwo = target("Stop two", "52.2,5.2", 52.2, 5.2)
        f.seedPlan(stopOne, listOf(stopTwo, finalTarget), GoogleMultistopMode.LEGS)
        val route = f.state.current()!!

        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val legStarter = object : RouteLauncherPort {
            override suspend fun resolveAddress(query: String): AddressResolveOutcome =
                AddressResolveOutcome.Unresolved

            override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
                entered.complete(Unit)
                gate.await()
                return RouteLaunchOutcome.Started("google_maps", "Stop two")
            }
        }
        val advancer = RouteLegAdvancer(f.state, legStarter, NavigationEventSink.None, f.planLock)
        val arrival = NavGuidanceHub.Snapshot(
            active = true,
            maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
            maneuverGaodeMs = NOW - 500L,
            lastUpdateMs = NOW - 500L,
        )
        val advancing = async {
            advancer.onWatcherTick(NOW, route, arrival, NavGuidanceHub.GuidanceFamily.GOOGLE)
        }
        entered.await() // the advance holds the plan lock inside its launch now

        val adding = async {
            f.starter.launch(
                RouteLaunchRequest(
                    destination = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop"),
                    mode = RouteMode.ADD_STOP,
                ),
            )
        }
        advanceUntilIdle()
        assertFalse("add_stop must wait for the in-flight advance", adding.isCompleted)

        gate.complete(Unit)
        assertEquals(RouteLegAdvancer.Action.ADVANCED, advancing.await())
        val outcome = adding.await() as RouteLaunchOutcome.StopAdded
        assertEquals("legs", outcome.mode)
        assertFalse("the stop appends to the advanced leg without a relaunch", outcome.relaunched)

        val tracked = f.state.current()
        assertEquals("Stop two", tracked?.currentTarget?.label)
        assertEquals(
            "the concurrent stop survived the advance",
            listOf("Fuel stop", "Home street"),
            tracked?.remainingStops?.map { it.label },
        )
    }
}
