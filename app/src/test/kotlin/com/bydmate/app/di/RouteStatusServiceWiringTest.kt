package com.bydmate.app.di

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.SplitRestorer
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.SharedPrefsRoutePlanPersistence
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.TrackingLocationSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeNavigatorAppsPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeTravelTimePort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteLegAdvancer
import com.bydmate.app.assistant.services.RoutePlanLock
import com.bydmate.app.assistant.services.RouteStarter
import com.bydmate.app.assistant.services.RouteStatusService
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.util.AppStrings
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
        advancerOverride: RouteLegAdvancer? = null,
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
                type == RouteLegAdvancer::class.java -> advancerOverride ?: RouteLegAdvancer(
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

    // The plan lock is a DI singleton shared by add_stop (starter), the leg advancer and the
    // status watcher: each provider must hand the same instance through, or the lock
    // serializing plan mutations silently splits per component.
    @Test
    fun `route wiring shares one plan lock between starter advancer and status service`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val state = NavigationStateStore()
        val events = mutableListOf<ConversationEvent>()
        val lock = RoutePlanLock()
        val sink = NavigationEventSink { event: ConversationEvent -> events += event }
        val advancer = RouteLegAdvancer(state, mockk<RouteLauncherPort>(relaxed = true), sink, lock)

        val service = buildViaProvider(
            backgroundScope,
            state,
            events,
            TrackingLocationSource(),
            advancerOverride = advancer,
        )
        assertSame("the watcher must serialize on the advancer's lock", lock, fieldOf(service, "planLock"))

        val restorer = SplitRestorer(backgroundScope)
        val starter = buildStarterViaProvider(ctx, state, sink, lock, restorer, backgroundScope)

        assertSame("add_stop must serialize on the shared lock", lock, fieldOf(starter, "planLock"))
        assertSame("starts must owe the split pair to the shared restorer", restorer, fieldOf(starter, "splitRestorer"))
        assertTrue(
            "ActionDispatcher must be injected with the same restorer",
            ActionDispatcher::class.java.constructors.any { ctor ->
                ctor.parameterTypes.any { it == SplitRestorer::class.java }
            },
        )
        assertTrue(
            "one restorer for assistant and automation",
            SplitRestorer::class.java.isAnnotationPresent(javax.inject.Singleton::class.java),
        )

        // Structural guard for the advancer's DI binding: its constructor must declare the
        // RoutePlanLock parameter Hilt injects the singleton into. (Asserting the instance
        // this test passed in would be tautological; without a Hilt test this reflection is
        // what fails if the parameter is dropped and the lock silently splits.)
        assertTrue(
            "RouteLegAdvancer must declare a RoutePlanLock constructor parameter for DI",
            RouteLegAdvancer::class.java.constructors.any { ctor ->
                ctor.parameterTypes.any { it == RoutePlanLock::class.java }
            },
        )
    }

    /**
     * Builds the starter through the production `provideRouteStarter`, filling parameters by
     * type from one lookup map (a `when` over every parameter type would blow the complexity
     * budget without adding assertions).
     */
    @Suppress("LongParameterList") // the shared instances whose identity the caller asserts
    private fun buildStarterViaProvider(
        ctx: Context,
        state: NavigationStateStore,
        sink: NavigationEventSink,
        lock: RoutePlanLock,
        restorer: SplitRestorer,
        scope: CoroutineScope,
    ): RouteStarter {
        val companion = AssistantPortsModule.Companion
        val method = companion.javaClass.methods.firstOrNull {
            it.name == "provideRouteStarter" && !it.isSynthetic
        } ?: throw AssertionError("AssistantPortsModule.provideRouteStarter not found")
        val byType: Map<Class<*>, Any> = mapOf(
            Context::class.java to ctx,
            NavigationProviderResolver::class.java to mockk<NavigationProviderResolver>(relaxed = true),
            GoogleMapsNavigationProvider::class.java to mockk<GoogleMapsNavigationProvider>(relaxed = true),
            GoogleMapsPackageResolver::class.java to mockk<GoogleMapsPackageResolver>(relaxed = true),
            NavigationStateStore::class.java to state,
            NavigationUriLauncher::class.java to mockk<NavigationUriLauncher>(relaxed = true),
            NavigatorAppsPort::class.java to FakeNavigatorAppsPort(),
            GeocodeChain::class.java to mockk<GeocodeChain>(relaxed = true),
            TravelTimePort::class.java to FakeTravelTimePort(),
            MemoryPort::class.java to FakeMemoryPort(),
            NavigationEventSink::class.java to sink,
            CoroutineScope::class.java to scope,
            AppStrings::class.java to AppStrings(ctx),
            SplitSessionManager::class.java to mockk<SplitSessionManager>(relaxed = true),
            AssistantSettings::class.java to AssistantSettings(FakeSharedPreferences()),
            RoutePlanLock::class.java to lock,
            SplitRestorer::class.java to restorer,
        )
        val args = method.parameterTypes.map { type ->
            byType[type] ?: throw AssertionError("unknown provideRouteStarter parameter type: $type")
        }.toTypedArray()
        return method.invoke(companion, *args) as RouteStarter
    }

    private fun fieldOf(target: Any, name: String): Any? {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)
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
