package com.bydmate.app.di

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.SharedPrefsRoutePlanPersistence
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.TrackingLocationSource
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteLegAdvancer
import com.bydmate.app.assistant.services.RouteStatusService
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.service.TrackingService
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Wiring pin for [AssistantPortsModule.provideRouteStatusService] (A9, reviewer round 1):
 * the arrival-radius end signal only fires when the provider passes a non-null
 * [CurrentLocationSource] into [RouteStatusService]. The class-level arrival tests in
 * NavigationServicesTest inject a fake location directly and cannot catch a provider
 * that forgets the argument, so this file builds the service THROUGH the production
 * provider and drives it with the real bound implementation ([TrackingLocationSource]
 * over the static tracking fix).
 *
 * The provider is invoked reflectively, filling parameters by type: when INT-A adds the
 * `location` parameter (any position), this file compiles and passes unchanged; until
 * then both tests FAIL — that failure is the point, it keeps the inert-signal gap red.
 *
 * Robolectric only for `android.location.Location`; all timing is virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteStatusServiceWiringTest {

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val NOW_MONOTONIC_MS = 10_000_000_000L
    }

    @After
    fun tearDown() {
        setFix(null)
        NavGuidanceHub.reset()
    }

    /**
     * Builds the service through the production provider, supplying every parameter the
     * current signature declares (matched by type, so a future `location` parameter is
     * filled automatically). Mirrors the test-only write path of TrackingLocationSourceTest.
     */
    private fun buildViaProvider(
        scope: CoroutineScope,
        state: NavigationStateStore,
        events: MutableList<ConversationEvent>,
        locationSource: CurrentLocationSource,
    ): RouteStatusService {
        val companion = AssistantPortsModule.Companion
        val method = companion.javaClass.methods.firstOrNull {
            it.name == "provideRouteStatusService" && !it.isSynthetic
        } ?: throw AssertionError("AssistantPortsModule.provideRouteStatusService not found")
        val args = method.parameterTypes.map { type ->
            when {
                type == NavigationStateStore::class.java -> state
                RangeAssessor::class.java.isAssignableFrom(type) -> mockk<RangeAssessor>(relaxed = true)
                type == NavigationEventSink::class.java -> NavigationEventSink { event -> events += event }
                CoroutineScope::class.java.isAssignableFrom(type) -> scope
                CurrentLocationSource::class.java.isAssignableFrom(type) -> locationSource
                // Wave B (D2.3): the provider also wires the leg advancer; build the real
                // one over a relaxed starter (its launcher is never driven here).
                type == RouteLegAdvancer::class.java -> RouteLegAdvancer(
                    state,
                    mockk<RouteLauncherPort>(relaxed = true),
                    NavigationEventSink { event -> events += event },
                )
                else -> throw AssertionError("unknown provideRouteStatusService parameter type: $type")
            }
        }.toTypedArray()
        return method.invoke(companion, *args) as RouteStatusService
    }

    private fun providedLocation(service: RouteStatusService): Any? {
        val field = RouteStatusService::class.java.getDeclaredField("location")
        field.isAccessible = true
        return field.get(service)
    }

    @Test
    fun `provideRouteStatusService wires the current location source into the service`() = runTest {
        val state = NavigationStateStore()
        val events = mutableListOf<ConversationEvent>()
        val locationSource = TrackingLocationSource()

        val service = buildViaProvider(backgroundScope, state, events, locationSource)

        val wired = providedLocation(service)
        assertNotNull(
            "provideRouteStatusService must pass a non-null CurrentLocationSource " +
                "or the arrival-radius end signal is inert in production (INT-A wiring)",
            wired,
        )
        assertSame(locationSource, wired)
    }

    @Test
    fun `provider-built route status service ends the route on arrival radius`() = runTest {
        NavGuidanceHub.reset()
        val state = NavigationStateStore()
        state.set(
            NavigationStateStore.Route(
                providerId = GoogleMapsNavigationProvider.ID,
                destination = "Home street",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
                destinationLat = 52.0,
                destinationLon = 5.10,
            ),
        )
        val events = mutableListOf<ConversationEvent>()
        val locationSource = TrackingLocationSource().apply {
            elapsedRealtimeMs = { NOW_MONOTONIC_MS }
        }
        setFix(
            TrackingService.LocationFix(
                location = Location("gps").apply {
                    latitude = 52.0
                    longitude = 5.10
                    elapsedRealtimeNanos = (NOW_MONOTONIC_MS - 1_000L) * 1_000_000L
                },
                isLive = true,
            ),
        )

        val service = buildViaProvider(backgroundScope, state, events, locationSource)
        service.nowMs = { NOW_MS }

        advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)

        assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        assertNull("the finished tracked route is cleared", state.current())
    }

    // D4.1 wiring pin: the provider must hand NavigationStateStore the real SharedPreferences
    // persistence, or process-restart restore is inert in production while every unit test
    // (which injects by hand) stays green. The no-arg secondary ctor stays NoOp for tests.
    @Test
    fun `provideRoutePlanPersistence wires shared prefs persistence into the store`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val persistence = AssistantPortsModule.provideRoutePlanPersistence(ctx)

        assertTrue(
            "provideRoutePlanPersistence must return SharedPrefsRoutePlanPersistence",
            persistence is SharedPrefsRoutePlanPersistence,
        )

        val route = NavigationStateStore.Route(
            providerId = GoogleMapsNavigationProvider.ID,
            destination = "Home street",
            waypoints = emptyList(),
            startedAtMs = System.currentTimeMillis(),
        )
        persistence.save(route)

        val restored = NavigationStateStore(persistence)
        assertEquals("Home street", restored.current()?.destination)
        assertNotNull("a restored plan is stamped", restored.current()?.restoredAtMs)

        assertNull("the no-arg store stays process-local (NoOp persistence)", NavigationStateStore().current())
        persistence.clear()
    }

    // D4.2/D4.1: a restored plan is the tracked destination route_status reads; a restored
    // coordinate-only label is omitted with the reason instead of being returned raw.
    @Test
    fun `a restored coordinate-only plan reads as an omitted destination`() = runTest {
        NavGuidanceHub.reset()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val persistence = AssistantPortsModule.provideRoutePlanPersistence(ctx)
        try {
            persistence.save(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "52.0,5.1",
                    waypoints = emptyList(),
                    startedAtMs = System.currentTimeMillis(),
                ),
            )
            val restored = NavigationStateStore(persistence)
            val service = buildViaProvider(
                backgroundScope,
                restored,
                mutableListOf(),
                TrackingLocationSource(),
            )

            val route = (service.current() as RouteStatusOutcome.Active).route

            assertNull("a restored coordinate-only label is never returned", route.destination)
            assertEquals("not_exposed_by_navigator", route.destinationReason)
        } finally {
            persistence.clear()
            NavGuidanceHub.reset()
        }
    }

    /** Test-only write path for `lastLocationFix` (see TrackingLocationSourceTest). */
    private fun setFix(fix: TrackingService.LocationFix?) {
        val field = TrackingService::class.java.getDeclaredField("lastLocationFix")
        field.isAccessible = true
        field.set(null, fix)
        check(TrackingService.lastLocationFix == fix) { "lastLocationFix did not stick" }
    }
}
