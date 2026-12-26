package com.bydmate.app.assistant.services

import android.content.Context
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.LegacyNavigationProvider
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
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C-4: a launch with a deadline returns at the latest 0.3 s after it and says what is true;
 * the split restore outlives the launch. The starter's clock follows virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteStarterDeadlineTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val DEADLINE_MS = 2_000L
        const val LATEST_MS = DEADLINE_MS + 300L
        const val SLOW_MS = 60_000L
    }

    @After fun resetHub() = NavGuidanceHub.reset()

    private val pair = SplitPair("com.google.android.apps.maps", "com.byd.music", SplitSide.LEFT)
    private val fuel = RouteDestination.Coordinates(52.4, 5.4, "Fuel stop")
    private val home = RouteDestination.Coordinates(52.0, 5.1, "Home street")
    private val homeTarget = NavigationStateStore.RouteTarget(
        label = "Home street",
        routingText = "52,5.1",
        lat = 52.0,
        lon = 5.1,
        precision = AddressPrecision.HOUSE,
    )
    private val fuelTarget = NavigationStateStore.RouteTarget(
        label = "Fuel stop",
        routingText = "52.4,5.4",
        lat = 52.4,
        lon = 5.4,
        precision = AddressPrecision.HOUSE,
    )

    private class Fixture(
        val test: TestScope,
        mode: GoogleMultistopMode = GoogleMultistopMode.LEGS,
    ) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val state = NavigationStateStore()
        val planLock = RoutePlanLock()
        val commands = mutableListOf<NavigationCommand>()
        val splitEvents = mutableListOf<String>()

        /** How long the provider takes to answer after it was handed the command. */
        var providerDelayMs = 0L

        /** Runs as soon as the provider was handed the command, before it answers. */
        var onProviderCall: () -> Unit = {}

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
            scope = test.backgroundScope,
            googleMultistopMode = { mode },
            planLock = planLock,
        ).apply {
            nowMs = { NOW + test.testScheduler.currentTime }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
        }

        init {
            every { googleMaps.id } returns GoogleMapsNavigationProvider.ID
            every { googleMaps.capabilities } returns NavigationCapabilities(
                canStart = true, canAddStop = true, canManageRoute = true, canObserveGuidance = true,
            )
            every { resolver.resolve() } returns googleMaps
            every { resolver.chosen() } returns RouteNavigatorUris.GOOGLE
            every { googlePackages.installedPackages() } returns listOf("com.google.android.apps.maps")
            every { launcher.launch(any(), any()) } returns true
            coEvery { googleMaps.execute(any()) } coAnswers {
                commands += firstArg<NavigationCommand>()
                onProviderCall()
                delay(providerDelayMs)
                NavigationResult.Ok("ok")
            }
        }

        /** An active split whose exit and restore take the given virtual time. */
        fun splitScreen(pair: SplitPair, exitMs: Long = 0L, restoreMs: Long = 0L, restoreWorks: Boolean = true) {
            var active = true
            starter.splitActivePair = { pair.takeIf { active } }
            starter.splitExit = {
                splitEvents += "exit"
                delay(exitMs)
                active = false
                true
            }
            starter.splitRestore = {
                splitEvents += "restore started"
                delay(restoreMs)
                splitEvents += "restore done"
                active = restoreWorks
                restoreWorks
            }
        }

        fun now(): Long = test.testScheduler.currentTime
    }

    private fun Fixture.seedRouteToHome() {
        state.set(
            NavigationStateStore.Route(
                providerId = GoogleMapsNavigationProvider.ID,
                destination = "Home street",
                waypoints = emptyList(),
                startedAtMs = NOW - 1_000L,
                destinationLat = 52.0,
                destinationLon = 5.1,
                routingQuery = "52,5.1",
                currentTarget = homeTarget,
                remainingStops = emptyList(),
                strategy = GoogleMultistopMode.LEGS,
            ),
        )
    }

    private fun addStop(deadlineMs: Long? = NOW + DEADLINE_MS) =
        RouteLaunchRequest(destination = fuel, mode = RouteMode.ADD_STOP, postLaunchDeadlineMs = deadlineMs)

    private fun start(deadlineMs: Long?) = RouteLaunchRequest(destination = home, postLaunchDeadlineMs = deadlineMs)

    private val timeout = RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
    private val unknown = RouteLaunchOutcome.Failure(RouteLaunchFailure.OUTCOME_UNKNOWN)

    // --- Nothing sent yet ---

    @Test fun `a slow split exit ends as timeout, never sends later and puts the pair back`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        val before = f.state.current()
        f.splitScreen(pair, exitMs = SLOW_MS)

        val outcome = f.starter.launch(addStop())

        assertEquals(timeout, outcome)
        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        advanceTimeBy(SLOW_MS * 2)
        runCurrent()
        assertTrue("a given-up launch must not reach the navigator", f.commands.isEmpty())
        assertEquals(before, f.state.current())
        assertEquals("the split must not stay ended", "restore done", f.splitEvents.last())
    }

    @Test fun `a step that ignores cancellation cannot hold the caller or send late`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.splitScreen(pair)
        f.starter.splitExit = { withContext(NonCancellable) { delay(SLOW_MS) }; true }

        val outcome = f.starter.launch(addStop())

        assertEquals(timeout, outcome)
        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        advanceTimeBy(SLOW_MS * 2)
        runCurrent()
        assertTrue("the exit finished later, but nothing may be sent", f.commands.isEmpty())
    }

    @Test fun `add stop still waiting for the plan lock times out and is never added`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        val before = f.state.current()
        f.planLock.mutex.lock()

        val outcome = f.starter.launch(addStop())

        assertEquals(timeout, outcome)
        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        f.planLock.mutex.unlock()
        advanceTimeBy(SLOW_MS)
        runCurrent()
        assertTrue(f.commands.isEmpty())
        assertEquals(before, f.state.current())
    }

    @Test fun `a caller cancelled before anything was sent never sends`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.splitScreen(pair, exitMs = 1_000L)

        val call = async { f.starter.launch(addStop(NOW + 10_000L)) }
        advanceTimeBy(500L)
        call.cancel()
        advanceTimeBy(SLOW_MS)
        runCurrent()

        assertTrue(f.commands.isEmpty())
        assertEquals("restore done", f.splitEvents.last())
    }

    // --- Already sent ---

    @Test fun `add stop sent but unconfirmed is outcome unknown and the retry does not add it twice`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.providerDelayMs = 5_000L

        val first = f.starter.launch(addStop())

        assertEquals(unknown, first)
        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("the sent launch goes on and records the stop", fuelTarget, f.state.current()?.currentTarget)

        val retry = f.starter.launch(addStop(NOW + f.now() + DEADLINE_MS)) as RouteLaunchOutcome.StopAdded

        assertEquals(listOf("already on the route"), retry.warnings)
        assertEquals(1, f.commands.size)
        assertEquals(listOf(homeTarget), f.state.current()?.remainingStops)
    }

    @Test fun `a retry while the first add stop is still running never sends a second time`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.providerDelayMs = 8_000L
        assertEquals(unknown, f.starter.launch(addStop()))

        val impatient = f.starter.launch(addStop(NOW + f.now() + DEADLINE_MS))
        val patient = f.starter.launch(addStop(NOW + f.now() + 10_000L))

        assertEquals("the second launch sent nothing", timeout, impatient)
        assertEquals(listOf("already on the route"), (patient as RouteLaunchOutcome.StopAdded).warnings)
        assertEquals(1, f.commands.size)
    }

    @Test fun `add stop still running with the stop in the tracked plan is stop added`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.providerDelayMs = SLOW_MS
        f.onProviderCall = {
            f.state.set(f.state.current()!!.copy(currentTarget = fuelTarget, remainingStops = listOf(homeTarget)))
        }

        val outcome = f.starter.launch(addStop())

        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        val added = outcome as RouteLaunchOutcome.StopAdded
        assertEquals("Fuel stop", added.destination)
        assertEquals("google_maps", added.provider)
        assertEquals("Fuel stop", added.guidingTo)
        assertEquals("legs", added.mode)
    }

    @Test fun `a start sent but unconfirmed is outcome unknown and still completes`() = runTest {
        val f = Fixture(this)
        f.providerDelayMs = 5_000L

        val outcome = f.starter.launch(start(NOW + DEADLINE_MS))

        assertEquals(unknown, outcome)
        assertTrue("returned at ${f.now()}", f.now() <= LATEST_MS)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(homeTarget, f.state.current()?.currentTarget)
        assertEquals(1, f.commands.size)
    }

    // --- Split restore ---

    @Test fun `a restore still running is not a failure and the pair comes back after the return`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = SLOW_MS)

        val outcome = f.starter.launch(start(NOW + 5_000L))

        assertTrue("$outcome", outcome is RouteLaunchOutcome.Started)
        assertTrue("returned at ${f.now()}", f.now() <= 5_300L)
        assertEquals("restore started", f.splitEvents.last())
        advanceTimeBy(SLOW_MS)
        runCurrent()
        assertEquals("restore done", f.splitEvents.last())
        assertEquals(homeTarget, f.state.current()?.currentTarget)
    }

    @Test fun `a launch during a pending restore times out without touching split or navigator`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = SLOW_MS)
        f.starter.launch(start(NOW + 5_000L))
        val startedAt = f.now()

        val second = f.starter.launch(start(NOW + startedAt + DEADLINE_MS))

        assertEquals(timeout, second)
        assertTrue("returned after ${f.now() - startedAt}", f.now() - startedAt <= LATEST_MS)
        assertEquals(1, f.commands.size)
        assertEquals(listOf("exit", "restore started"), f.splitEvents)
    }

    @Test fun `a launch without a deadline waits at most ten seconds for a pending restore`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = SLOW_MS)
        f.starter.launch(start(NOW + 5_000L))
        val startedAt = f.now()

        val second = f.starter.launch(start(deadlineMs = null))

        assertEquals(timeout, second)
        assertEquals(10_000L, f.now() - startedAt)
        assertEquals(1, f.commands.size)
    }

    @Test fun `the next launch starts only after the pending restore finished`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = 8_000L)
        f.onProviderCall = { f.splitEvents += "sent" }
        f.starter.launch(start(NOW + 5_000L))

        val second = f.starter.launch(start(NOW + f.now() + 9_000L))

        assertTrue("$second", second is RouteLaunchOutcome.Started)
        assertEquals(
            listOf("exit", "sent", "restore started", "restore done", "exit", "sent"),
            f.splitEvents.take(6),
        )
    }

    @Test fun `a split that really failed after an added stop only warns and keeps the route`() = runTest {
        val f = Fixture(this)
        f.seedRouteToHome()
        f.splitScreen(pair, restoreWorks = false)

        val outcome = f.starter.launch(addStop(NOW + 9_000L)) as RouteLaunchOutcome.StopAdded

        assertEquals(listOf("split screen was not restored"), outcome.warnings)
        assertEquals(fuelTarget, f.state.current()?.currentTarget)
        assertEquals(listOf(homeTarget), f.state.current()?.remainingStops)
    }

    /** A Google Maps preview whose Start press is confirmed by guidance in the hub. */
    private fun Fixture.confirmingNativePreview() {
        var launched = false
        var pressed = false
        every { launcher.launch(any(), any()) } answers { launched = true; true }
        starter.autoGoAccessibilityConnected = { true }
        starter.googleStartButtonVisible = { launched && !pressed }
        starter.googleStartButtonClick = {
            pressed = true
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
                nowMs = NOW + now(),
            )
            true
        }
    }

    // ADR-018 native add_stop: Start was pressed and guidance confirmed, so the stop is added.
    @Test fun `a split that failed after a confirmed native add stop is stop added with a warning`() = runTest {
        val f = Fixture(this, GoogleMultistopMode.NATIVE)
        f.seedRouteToHome()
        f.state.set(f.state.current()!!.copy(strategy = GoogleMultistopMode.NATIVE))
        f.splitScreen(pair, restoreWorks = false)
        f.confirmingNativePreview()

        val outcome = f.starter.launch(addStop(NOW + 9_000L))

        assertTrue("$outcome", outcome is RouteLaunchOutcome.StopAdded)
        assertTrue((outcome as RouteLaunchOutcome.StopAdded).warnings.contains("split screen was not restored"))
        assertNull(f.state.current()?.previewDeadlineMs)
    }

    @Test fun `a split that failed after a confirmed native start is started with a warning`() = runTest {
        val f = Fixture(this, GoogleMultistopMode.NATIVE)
        f.splitScreen(pair, restoreWorks = false)
        f.confirmingNativePreview()

        val outcome = f.starter.launch(
            RouteLaunchRequest(destination = home, via = listOf(fuel), postLaunchDeadlineMs = NOW + 9_000L),
        )

        assertTrue("$outcome", outcome is RouteLaunchOutcome.Started)
        assertTrue((outcome as RouteLaunchOutcome.Started).warnings.contains("split screen was not restored"))
        assertEquals("Fuel stop", f.state.current()?.currentTarget?.label)
        assertNull(f.state.current()?.previewDeadlineMs)
    }

    // --- Cancellation, takeover and launches without a deadline ---

    @Test fun `a turn cancelled after the send still commits the plan with every stop`() = runTest {
        val f = Fixture(this)
        f.providerDelayMs = 3_000L
        val request = RouteLaunchRequest(destination = home, via = listOf(fuel), postLaunchDeadlineMs = NOW + 9_000L)

        val call = async { f.starter.launch(request) }
        advanceTimeBy(1_000L)
        assertEquals("sent", 1, f.commands.size)
        call.cancel()
        advanceTimeBy(SLOW_MS)
        runCurrent()

        assertEquals("Fuel stop", f.state.current()?.currentTarget?.label)
        assertEquals(listOf("Home street"), f.state.current()?.remainingStops?.map { it.label })
        assertEquals(1, f.commands.size)
    }

    @Test fun `a newer launch takes over a restore still settling so it never lands on the new route`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair)
        f.providerDelayMs = 100L
        f.onProviderCall = { f.splitEvents += "sent" }
        f.starter.launch(start(NOW + 900L))

        f.starter.launch(start(NOW + f.now() + 9_000L))
        advanceTimeBy(SLOW_MS)
        runCurrent()

        assertEquals("one restore only", 1, f.splitEvents.count { it == "restore started" })
        assertTrue("${f.splitEvents}", f.splitEvents.lastIndexOf("sent") < f.splitEvents.indexOf("restore started"))
        assertEquals("restore done", f.splitEvents.last())
    }

    @Test fun `without a deadline a slow split start that succeeds is a success`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = 15_000L)

        val outcome = f.starter.launch(start(deadlineMs = null))

        assertTrue("$outcome", outcome is RouteLaunchOutcome.Started)
        advanceTimeBy(SLOW_MS)
        runCurrent()
        assertEquals("restore done", f.splitEvents.last())
        assertEquals(homeTarget, f.state.current()?.currentTarget)
    }

    @Test fun `a hanging restore does not block later launches for good`() = runTest {
        val f = Fixture(this)
        f.splitScreen(pair, restoreMs = 3_600_000L)
        f.starter.launch(start(NOW + 5_000L))
        advanceTimeBy(SLOW_MS)
        runCurrent()

        val later = f.starter.launch(start(NOW + f.now() + 5_000L))

        assertTrue("$later", later is RouteLaunchOutcome.Started)
        assertEquals(2, f.commands.size)
    }

    // --- Yandex Navigator ---

    @Test fun `a yandex route sent but out of time on its screen is outcome unknown and stays`() = runTest {
        val f = Fixture(this)
        every { f.resolver.resolve() } returns LegacyNavigationProvider(f.launcher, RouteNavigatorUris.YANDEX, f.state)
        f.starter.autoGoAccessibilityConnected = { true }
        f.starter.autoGoButtonVisible = { false }

        val outcome = f.starter.launch(
            RouteLaunchRequest(destination = home, autoGo = true, postLaunchDeadlineMs = NOW + 5_000L),
        )

        assertEquals(unknown, outcome)
        assertEquals(RouteNavigatorUris.YANDEX, f.state.current()?.providerId)
    }
}
