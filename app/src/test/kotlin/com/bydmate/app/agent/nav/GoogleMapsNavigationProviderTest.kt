package com.bydmate.app.agent.nav

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.navdata.NavRouteFacts
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * U1: the Google provider pins its launch to the installed Maps variants in preference order,
 * driven by the real [GoogleMapsPackageResolver] probe. Robolectric because the universal URL
 * builder encodes through android.net.Uri and the probe reads the package manager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoogleMapsNavigationProviderTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val googlePackages = GoogleMapsPackageResolver(app)
    private val launched = mutableListOf<Pair<String, String?>>()
    private var accept: (String?) -> Boolean = { true }
    private val launcher = NavigationUriLauncher { uri, pkg ->
        launched += uri to pkg
        accept(pkg)
    }
    private val state = NavigationStateStore()
    private val provider = GoogleMapsNavigationProvider(launcher, state, googlePackages)

    @Before @After fun resetHub() = NavGuidanceHub.reset()

    /** The destination the hub reports for the Google route once evidence arrives at [atMs]. */
    private fun hubDestination(atMs: Long): String {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(remainingDistanceMeters = 3_000),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = atMs,
        )
        return NavGuidanceHub.snapshot(atMs).routeFacts.destination
    }

    @Test fun `a guided launch reports its destination and a coordinate launch replaces it with unknown`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 100_000L }
        provider.execute(NavigationCommand.Start("Dam 1", emptyList()))
        assertEquals("Dam 1", hubDestination(101_000L))

        provider.nowMs = { 200_000L }
        provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertEquals("", hubDestination(201_000L))
    }

    @Test fun `a refused launch reports no destination`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 100_000L }
        provider.execute(NavigationCommand.Start("Dam 1", emptyList()))
        assertEquals("Dam 1", hubDestination(101_000L))
        accept = { false }

        provider.nowMs = { 200_000L }
        provider.execute(NavigationCommand.Start("Centraal", emptyList()))

        assertEquals("Dam 1", hubDestination(201_000L))
    }

    @Test fun `start with both variants installed launches the microG build`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    @Test fun `start with only stock installed launches stock`() = runTest {
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_ORIGINAL), launched.map { it.second })
    }

    @Test fun `start with only microG installed launches microG`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    @Test fun `start with neither variant installed fails as not installed`() = runTest {
        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Failed, was $result", result is NavigationResult.Failed)
        assertEquals("google_maps_not_installed", (result as NavigationResult.Failed).reason)
        assertTrue("no launch may be attempted, was $launched", launched.isEmpty())
    }

    @Test fun `start fails as launch failed when every installed variant refuses`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)
        accept = { false }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Failed, was $result", result is NavigationResult.Failed)
        assertEquals("google_maps_launch_failed", (result as NavigationResult.Failed).reason)
        assertEquals(
            "every installed variant must be attempted in preference order",
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            launched.map { it.second },
        )
    }

    @Test fun `start falls through to stock when microG refuses the intent`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)
        accept = { pkg -> pkg != NavPackages.GOOGLE_MAPS_MICROG }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(
            "preference order must be tried in order",
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            launched.map { it.second },
        )
    }

    // U3 §3: recording on the Google provider — coordinates parsed from the destination text,
    // preserved across a same-provider/same-destination reissue, dropped otherwise.
    @Test fun `start with coordinate destination records parsed coordinates and start time`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 777L }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(
            NavigationStateStore.Route("google", "55.75,37.62", emptyList(), 777L, 55.75, 37.62),
            state.current(),
        )
    }

    @Test fun `start with semicolon coordinate destination records parsed coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)

        provider.execute(NavigationCommand.Start("55.75;37.62", emptyList()))

        assertEquals(55.75, state.current()?.destinationLat)
        assertEquals(37.62, state.current()?.destinationLon)
    }

    // D2.1: a guidance start cannot carry waypoints, so the reissue reports the stop as
    // dropped instead of pretending it was added; the same-route coordinates still survive.
    @Test fun `reissue to the same label destination preserves stored coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 9_000L }
        state.set(NavigationStateStore.Route("google", "Казань", emptyList(), 1L, 55.79, 49.12))

        val result = provider.execute(NavigationCommand.AddStop(null, "Казань", listOf("Остановка А")))

        assertEquals(NavigationResult.Degraded("waypoints_dropped_1", "stops_dropped_add_them_in_maps"), result)
        val recorded = state.current()
        assertEquals(emptyList<String>(), recorded?.waypoints)
        assertEquals(55.79, recorded?.destinationLat)
        assertEquals(49.12, recorded?.destinationLon)
        assertEquals(9_000L, recorded?.startedAtMs)
    }

    @Test fun `reissue to a different destination does not carry old coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        state.set(NavigationStateStore.Route("google", "Казань", emptyList(), 1L, 55.79, 49.12))

        provider.execute(NavigationCommand.AddStop(null, "Москва", listOf("Остановка А")))

        assertNull(state.current()?.destinationLat)
        assertNull(state.current()?.destinationLon)
    }

    @Test fun `reissue from another provider route does not carry its coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        state.set(NavigationStateStore.Route("yandex", "Казань", emptyList(), 1L, 55.79, 49.12))

        provider.execute(NavigationCommand.AddStop(null, "Казань", listOf("Остановка А")))

        assertNull(state.current()?.destinationLat)
        assertNull(state.current()?.destinationLon)
    }

    @Test fun `new coordinate destination replaces previously preserved coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        state.set(NavigationStateStore.Route("google", "Казань", emptyList(), 1L, 55.79, 49.12))

        provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertEquals(55.75, state.current()?.destinationLat)
        assertEquals(37.62, state.current()?.destinationLon)
    }

    // D2.1: guidance starts carry no waypoints at all, so every requested stop is reported
    // dropped (12 here, including the ones beyond the preview cap of 9).
    @Test fun `stops beyond the waypoint cap are all reported dropped on a guidance start`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        val stops = (1..12).map { "Остановка $it" }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", stops))

        assertEquals(NavigationResult.Degraded("waypoints_dropped_12", "stops_dropped_add_them_in_maps"), result)
        assertEquals(emptyList<String>(), state.current()?.waypoints)
        assertEquals(55.75, state.current()?.destinationLat)
    }

    // D2.1: with guidance start every stop is dropped up front, so the degraded count is the
    // full non-blank request (9) regardless of URL length, and no waypoints are recorded.
    @Test fun `guidance start with stops degrades waypoints_dropped and still records the route`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        val stops = (1..9).map { "Остановка номер $it " + "а".repeat(300) }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", stops))

        assertEquals(NavigationResult.Degraded("waypoints_dropped_9", "stops_dropped_add_them_in_maps"), result)
        val recorded = state.current()
        assertEquals(emptyList<String>(), recorded?.waypoints)
        assertEquals(55.75, recorded?.destinationLat)
        assertEquals(37.62, recorded?.destinationLon)
    }

    @Test fun `failed launch writes no route and keeps the previous one`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        accept = { false }
        val preset = NavigationStateStore.Route("google", "Казань", listOf("A"), 1L, 55.79, 49.12)
        state.set(preset)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Failed, was $result", result is NavigationResult.Failed)
        assertEquals(preset, state.current())
    }

    // L1.4: the preservation rule lives in the shared setTrackedRoute, so a plain Start
    // (issue) to the same label destination keeps the stored coordinates just like AddStop.
    @Test fun `start to the same label destination preserves stored coordinates`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 10_000L }
        state.set(NavigationStateStore.Route("google", "Казань", listOf("A"), 1L, 55.79, 49.12))

        val result = provider.execute(NavigationCommand.Start("Казань", listOf("B")))

        // D2.1: the stop cannot ride a guidance start, so it is reported dropped, not recorded.
        assertEquals(NavigationResult.Degraded("waypoints_dropped_1", "stops_dropped_add_them_in_maps"), result)
        val recorded = state.current()
        assertEquals(emptyList<String>(), recorded?.waypoints)
        assertEquals(55.79, recorded?.destinationLat)
        assertEquals(49.12, recorded?.destinationLon)
        assertEquals(10_000L, recorded?.startedAtMs)
    }

    // L1.4: ReplaceDestination is a fresh issue — the old stops go away with the old route.
    @Test fun `replace destination issues a fresh route without the old stops`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        provider.nowMs = { 11_000L }
        state.set(NavigationStateStore.Route("google", "Казань", listOf("A", "B"), 1L, 55.79, 49.12))

        val result = provider.execute(NavigationCommand.ReplaceDestination("Москва"))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        val recorded = state.current()
        assertEquals("Москва", recorded?.destination)
        assertEquals("the fresh issue starts with no stops", emptyList<String>(), recorded?.waypoints)
        assertNull(recorded?.destinationLat)
        assertNull(recorded?.destinationLon)
        assertEquals(11_000L, recorded?.startedAtMs)
    }

    // L1.4: replacing with the same label destination still goes through the shared
    // preservation rule (coordinates survive) but the stops are cleared by the fresh issue.
    @Test fun `replace to the same label keeps coordinates but drops the stops`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        state.set(NavigationStateStore.Route("google", "Казань", listOf("A", "B"), 1L, 55.79, 49.12))

        val result = provider.execute(NavigationCommand.ReplaceDestination("Казань"))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        val recorded = state.current()
        assertEquals(emptyList<String>(), recorded?.waypoints)
        assertEquals(55.79, recorded?.destinationLat)
        assertEquals(49.12, recorded?.destinationLon)
    }

    @Test fun `add stop reissues the route pinned to microG`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.AddStop(null, "Казань", listOf("Роснефть, Мира 5")))

        // D2.1: the pin still wins, but the stop is dropped from the guidance link and reported.
        assertEquals(NavigationResult.Degraded("waypoints_dropped_1", "stops_dropped_add_them_in_maps"), result)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    /** The probe is `getLaunchIntentForPackage`, so the shadow needs a launcher activity. */
    private fun install(pkg: String) {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(ComponentName(pkg, "$pkg.Main"))
        pm.addIntentFilterForActivity(
            ComponentName(pkg, "$pkg.Main"),
            IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }
}
