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
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * CAL-20 part 1 (plan `assistant-v3-production-readiness-plan.md`, W-10): `RoutePlanLock` is
 * held during launch only for event routes. A plain route start launches while the lock is
 * held by someone else; an event route (`sourceRef` set) waits for the lock, then launches
 * and stamps the content-free source ref on the tracked route under the same lock.
 *
 * The fixture is the proven `RoutePlanStarterTest` wiring (mocked Google provider, recorded
 * commands/URIs/waits), trimmed to the seams a plain LEGS launch needs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RoutePlanLockReadinessW10Test {

    private companion object {
        const val NOW = 1_700_000_000_000L
    }

    @After fun resetHub() = NavGuidanceHub.reset()

    private val homeCoords = RouteDestination.Coordinates(52.0, 5.1, "Home street")

    private class Fixture(
        scope: CoroutineScope,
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
        var clicks = 0
        var clockMs = NOW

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
            googleMultistopMode = { GoogleMultistopMode.LEGS },
            planLock = planLock,
        ).apply {
            nowMs = { clockMs }
            foregroundPackagesSince = { listOf("com.google.android.apps.maps") }
            routeLaunchWait = { ms -> waits += ms }
            autoGoAccessibilityConnected = { true }
            googleStartButtonVisible = {
                launchedUris.isNotEmpty() && clicks == 0
            }
            googleStartButtonClick = {
                clicks++
                confirmGuidanceInHub()
                true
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

        fun confirmGuidanceInHub() {
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
                nowMs = clockMs,
            )
        }
    }

    @Test
    fun `CAL-20 a plain route launches while the plan lock is held`() = runTest {
        val f = Fixture(backgroundScope)
        val release = CompletableDeferred<Unit>()
        val holder = async { f.planLock.mutex.withLock { release.await() } }
        runCurrent()

        val plain = async { f.starter.launch(RouteLaunchRequest(homeCoords)) }
        runCurrent()

        assertTrue("a plain launch never waits on the plan lock", plain.isCompleted)
        assertTrue(plain.await() is RouteLaunchOutcome.Started)
        assertTrue(f.commands.any { it is NavigationCommand.Start })

        release.complete(Unit)
        holder.await()
    }

    @Test
    fun `CAL-20 an event route waits on the plan lock during launch and stamps its source ref`() =
        runTest {
            val f = Fixture(backgroundScope)
            val release = CompletableDeferred<Unit>()
            val holder = async { f.planLock.mutex.withLock { release.await() } }
            runCurrent()

            val eventRoute = async {
                f.starter.launch(RouteLaunchRequest(homeCoords, sourceRef = "evt-1@1700000000000"))
            }
            runCurrent()

            assertFalse("an event launch waits for the plan lock", eventRoute.isCompleted)
            assertTrue("no navigation command ran before the lock", f.commands.isEmpty())

            release.complete(Unit)
            val outcome = eventRoute.await()
            holder.await()

            assertTrue(outcome is RouteLaunchOutcome.Started)
            assertTrue(f.commands.any { it is NavigationCommand.Start })
            assertEquals(
                "the source ref is stamped on the tracked route under the lock",
                "evt-1@1700000000000",
                f.state.current()?.sourceRef,
            )
            assertEquals(
                AddressPrecision.HOUSE,
                f.state.current()?.currentTarget?.precision,
            )
        }
}
