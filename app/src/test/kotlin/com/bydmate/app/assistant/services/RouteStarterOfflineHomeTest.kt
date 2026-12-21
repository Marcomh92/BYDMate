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
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.COORD_PRECISION_HOUSE
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.data.automation.RouteNavigatorUris
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * U3b/D3.4 offline path: `launchHomeWork` routes a Google slot by its address text when the
 * address carries a house number and the slot coordinates are not EXACT/HOUSE (legacy slots
 * included); every other slot keeps coordinates-first, and non-Google navigators are unchanged.
 * The issued provider command text is the observable routing choice. The slot-shape log line
 * carries booleans and the precision token only — never the address or coordinates (D3.6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteStarterOfflineHomeTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val HOUSE_ADDRESS = "Kerkstraat 12, Haarlem"
    }

    @Before
    fun clearLog() {
        ShadowLog.clear()
    }

    private class Fixture(scope: CoroutineScope, navigator: String) {
        val googleMaps: GoogleMapsNavigationProvider = mockk()
        val resolver: NavigationProviderResolver = mockk()
        val googlePackages: GoogleMapsPackageResolver = mockk()
        val launcher: NavigationUriLauncher = mockk()
        val geocode: GeocodeChain = mockk()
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
            travelTime = FakeTravelTimePort(),
            memory = memory,
            events = NavigationEventSink.None,
            scope = scope,
            navigatorId = { navigator },
        ).apply {
            nowMs = { NOW }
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
                NavigationResult.Ok("ok")
            }
        }

        fun seedHome(slot: PlaceSlot) {
            memory.seedSlot(slot.copy(label = "home"))
        }

        fun issuedDestination(): String = (commands.single() as NavigationCommand.Start).destination
    }

    private fun slotLogs(): List<String> = ShadowLog.getLogsForTag("RouteStarter").map { it.msg }

    @Test
    fun `a legacy house-number slot routes by address text on google`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646))

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("google geocodes the full address itself", HOUSE_ADDRESS, f.issuedDestination())
    }

    @Test
    fun `an exact slot routes by coordinates`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(
            PlaceSlot(
                label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646,
                coordPrecision = COORD_PRECISION_EXACT,
            ),
        )

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertTrue(outcome is RouteLaunchOutcome.Started)
        assertEquals("52.387,4.646", f.issuedDestination())
    }

    @Test
    fun `a house-precision slot routes by coordinates`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(
            PlaceSlot(
                label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646,
                coordPrecision = COORD_PRECISION_HOUSE,
            ),
        )

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("52.387,4.646", f.issuedDestination())
    }

    @Test
    fun `a legacy slot without a house number routes by coordinates`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = "Home street", lat = 52.387, lon = 4.646))

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("52.387,4.646", f.issuedDestination())
    }

    @Test
    fun `a legacy slot without an address routes by coordinates`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = null, lat = 52.387, lon = 4.646))

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("52.387,4.646", f.issuedDestination())
    }

    @Test
    fun `a legacy house-number slot routes by coordinates on a non-google navigator`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.WAZE)
        f.seedHome(PlaceSlot(label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646))

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("non-google navigators keep coordinates-first", "52.387,4.646", f.issuedDestination())
    }

    @Test
    fun `an address-only slot without coordinates routes by its address text`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = "Home street", lat = null, lon = null))

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("Home street", f.issuedDestination())
        val line = slotLogs().single { it.contains("slot route:") }
        assertEquals(
            "slot route: has_coords=false coord_precision=none has_house_number=false route_by_text=false",
            line,
        )
    }

    @Test
    fun `an area precision slot routes by address text`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(
            PlaceSlot(
                label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646,
                coordPrecision = "AREA",
            ),
        )

        assertTrue(f.starter.launchHomeWork(HomeWorkSlot.HOME) is RouteLaunchOutcome.Started)
        assertEquals("AREA is not EXACT/HOUSE, so the text rule applies", HOUSE_ADDRESS, f.issuedDestination())
    }

    @Test
    fun `a slot with neither address nor coordinates falls back to the shortcut`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = null, lat = null, lon = null))

        val outcome = f.starter.launchHomeWork(HomeWorkSlot.HOME)

        assertEquals(RouteLaunchOutcome.Failure(RouteLaunchFailure.NOT_FOUND), outcome)
        assertTrue("no slot-routed command is issued", f.commands.isEmpty())
        val line = slotLogs().single { it.contains("slot route:") }
        assertEquals(
            "slot route: has_coords=false coord_precision=none has_house_number=false route_by_text=false",
            line,
        )
    }

    @Test
    fun `the slot shape log names the routing choice and no values`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(PlaceSlot(label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646))

        f.starter.launchHomeWork(HomeWorkSlot.HOME)

        val line = slotLogs().single { it.contains("slot route:") }
        assertEquals(
            "slot route: has_coords=true coord_precision=none has_house_number=true route_by_text=true",
            line,
        )
        assertFalse("the log never carries the address", line.contains("Kerkstraat"))
        assertFalse("the log never carries coordinates", line.contains("52.387"))
    }

    @Test
    fun `the slot shape log reports an exact slot as coordinate routed`() = runTest {
        val f = Fixture(backgroundScope, RouteNavigatorUris.GOOGLE)
        f.seedHome(
            PlaceSlot(
                label = "home", address = HOUSE_ADDRESS, lat = 52.387, lon = 4.646,
                coordPrecision = COORD_PRECISION_EXACT,
            ),
        )

        f.starter.launchHomeWork(HomeWorkSlot.HOME)

        val line = slotLogs().single { it.contains("slot route:") }
        assertEquals(
            "slot route: has_coords=true coord_precision=EXACT has_house_number=true route_by_text=false",
            line,
        )
    }
}
