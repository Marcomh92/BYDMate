package com.bydmate.app.agent.nav

import com.bydmate.app.data.automation.RouteNavigatorUris
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U3 §3 (legacy provider): a coordinate destination records the route with its parsed
 * coordinates; a search-only degraded launch clears any prior tracked route and arms none;
 * waypoints and launch failures never mutate the store.
 */
class LegacyNavigationProviderTest {

    private val launched = mutableListOf<String>()
    private var accept = true
    private val launcher = NavigationUriLauncher { uri, _ -> launched += uri; accept }
    private val state = NavigationStateStore()
    private val provider = LegacyNavigationProvider(launcher, RouteNavigatorUris.YANDEX, state)

    @Before fun setup() {
        provider.nowMs = { 123_456L }
    }

    @Test fun `coordinate destination records route with parsed coordinates`() = runTest {
        val result = provider.execute(NavigationCommand.Start("55.1,27.2", emptyList()))

        assertEquals(NavigationResult.Ok("guidance_started"), result)
        assertEquals(
            NavigationStateStore.Route(
                providerId = RouteNavigatorUris.YANDEX,
                destination = "55.1,27.2",
                waypoints = emptyList(),
                startedAtMs = 123_456L,
                destinationLat = 55.1,
                destinationLon = 27.2,
            ),
            state.current(),
        )
    }

    @Test fun `semicolon coordinate destination records the same coordinates`() = runTest {
        val result = provider.execute(NavigationCommand.Start("55.1;27.2", emptyList()))

        assertEquals(NavigationResult.Ok("guidance_started"), result)
        assertEquals(55.1, state.current()?.destinationLat)
        assertEquals(27.2, state.current()?.destinationLon)
    }

    @Test fun `text destination search-only launch clears the previous route`() = runTest {
        state.set(NavigationStateStore.Route("yandex", "Старое", listOf("A"), 1L, 1.0, 2.0))

        val result = provider.execute(NavigationCommand.Start("Казань", emptyList()))

        assertEquals(
            NavigationResult.Degraded("search_only_not_started", "tap_the_start_button"),
            result,
        )
        assertNull(state.current())
    }

    @Test fun `waypoints are unsupported before any launch or store mutation`() = runTest {
        val preset = NavigationStateStore.Route("yandex", "Старое", emptyList(), 1L)
        state.set(preset)

        val result = provider.execute(NavigationCommand.Start("55.1,27.2", listOf("Остановка")))

        assertEquals(NavigationResult.Unsupported("navigator_has_no_waypoints"), result)
        assertTrue(launched.isEmpty())
        assertEquals(preset, state.current())
    }

    @Test fun `add stop is unsupported without launching`() = runTest {
        val result = provider.execute(NavigationCommand.AddStop(null, "55.1,27.2", listOf("Остановка")))

        assertEquals(NavigationResult.Unsupported("navigator_has_no_waypoints"), result)
        assertTrue(launched.isEmpty())
        assertNull(state.current())
    }

    @Test fun `launch failure records no route`() = runTest {
        accept = false

        val result = provider.execute(NavigationCommand.Start("55.1,27.2", emptyList()))

        assertEquals(NavigationResult.Failed("navigator_not_installed"), result)
        assertNull(state.current())
    }
}
