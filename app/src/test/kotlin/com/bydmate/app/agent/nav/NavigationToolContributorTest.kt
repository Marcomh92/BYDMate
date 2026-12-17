package com.bydmate.app.agent.nav

import com.bydmate.app.agent.AgentToolCall
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tag-flow contract of [NavigationToolContributor] (BUG-010).
 *
 * The model-facing Russian `message`/`manual` sentences stay exactly as before; the raw machine
 * tags ride alongside in `reason`/`manual_reason` so card feedback can localize them. Static
 * early failures (missing destination, no route, too many stops, provider switch, missing
 * capability) carry the same tag shape as provider-driven results.
 *
 * Adversary notes (T2: one angle per result shape + static branch):
 * - each [NavigationResult] variant must expose its tag (Ok detail, Degraded pair, Unsupported,
 *   Failed) — a variant that forgot its tag would silently fall back to raw Russian in EN UI.
 * - static failures bypass the provider entirely, so they must build the tag JSON themselves;
 *   a static branch returning a message without its reason would poison the drift guard.
 * - Degraded must keep BOTH the reason and the manual_reason: the voice layer joins them
 *   reason-first, and dropping either half breaks the join.
 * Consciously skipped: provider internals (their tags are pinned here at the contributor
 * boundary only); ChoiceNavCallFlowTest still owns the A3 Russian wording pin.
 */
class NavigationToolContributorTest {

    private val state = NavigationStateStore()
    private val resolver = mockk<NavigationProviderResolver>()
    private val provider = FakeNavProvider()
    private val contributor = NavigationToolContributor(resolver, state)

    private fun startArgs(destination: String, waypoints: List<String> = emptyList()): JSONObject =
        JSONObject().put("destination", destination).put("waypoints", JSONArray(waypoints))

    // U5: navigation_status is status-only; live guidance belongs to get_navigation_context.
    @Test
    fun `navigation_status schema description points live guidance to get_navigation_context`() {
        val function = contributor.schemas()
            .map { it.getJSONObject("function") }
            .single { it.getString("name") == "navigation_status" }

        assertEquals(
            "Which navigator is being controlled and which route the app launched " +
                "(status only; live guidance is get_navigation_context).",
            function.getString("description"),
        )
    }

    private suspend fun start(destination: String, waypoints: List<String> = emptyList()): JSONObject {
        every { resolver.resolve() } returns provider
        return JSONObject(
            contributor.execute(
                AgentToolCall("1", "navigation_start", "{}"),
                startArgs(destination, waypoints),
            )!!,
        )
    }

    @Test
    fun `start ok keeps the Russian message and exposes the reason tag`() = runTest {
        provider.result = NavigationResult.Ok("guidance_started")

        val result = start("Дом")

        assertTrue(result.getBoolean("ok"))
        assertEquals("guidance_started", result.getString("reason"))
        assertEquals("Навигация запущена.", result.getString("message"))
        assertFalse("ok results carry no manual_reason", result.has("manual_reason"))
    }

    @Test
    fun `start degraded exposes reason and manual_reason alongside message and manual`() = runTest {
        provider.result = NavigationResult.Degraded(
            "waypoints_dropped_2",
            "stops_dropped_add_them_in_maps",
        )

        val result = start("Дом")

        assertTrue(result.getBoolean("ok"))
        assertEquals("degraded", result.getString("status"))
        assertEquals("waypoints_dropped_2", result.getString("reason"))
        assertEquals("stops_dropped_add_them_in_maps", result.getString("manual_reason"))
        assertEquals(
            "Часть остановок не поместилась в ссылку и не добавлена.",
            result.getString("message"),
        )
        assertEquals(
            "Оставшиеся остановки добавьте в Google Maps вручную.",
            result.getString("manual"),
        )
    }

    @Test
    fun `failed result keeps the reason tag with the Russian message`() = runTest {
        provider.result = NavigationResult.Failed("google_maps_not_installed")

        val result = start("Дом")

        assertFalse(result.getBoolean("ok"))
        assertEquals("google_maps_not_installed", result.getString("reason"))
        assertEquals("Навигатор не установлен.", result.getString("message"))
        assertFalse("failed results carry no manual hint", result.has("manual"))
        assertFalse("failed results carry no manual_reason tag", result.has("manual_reason"))
    }

    @Test
    fun `unsupported capability keeps the reason tag`() = runTest {
        provider.result = NavigationResult.Unsupported("google_maps_has_no_clear_intent")
        every { resolver.resolve() } returns provider

        val result = JSONObject(
            contributor.execute(AgentToolCall("1", "navigation_clear", "{}"), JSONObject())!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("unsupported", result.getString("status"))
        assertEquals("google_maps_has_no_clear_intent", result.getString("reason"))
        assertEquals(
            "Этот навигатор не останавливает навигацию по команде — нажмите «Стоп» в нём.",
            result.getString("message"),
        )
        assertFalse("unsupported results carry no manual hint", result.has("manual"))
        assertFalse("unsupported results carry no manual_reason tag", result.has("manual_reason"))
    }

    @Test
    fun `blank destination fails statically with the missing_destination tag`() = runTest {
        val result = start("   ")

        assertFalse(result.getBoolean("ok"))
        assertEquals("missing_destination", result.getString("reason"))
        assertEquals("Не указано место.", result.getString("message"))
        assertTrue("static failures never reach the provider", provider.commands.isEmpty())
    }

    @Test
    fun `add stop without a route fails statically with the no_active_route tag`() = runTest {
        every { resolver.resolve() } returns provider
        state.clear()

        val result = JSONObject(
            contributor.execute(
                AgentToolCall("2", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            )!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_active_route", result.getString("reason"))
        assertTrue(result.getString("message").startsWith("Маршрут не запущен"))
        assertTrue("static failures never reach the provider", provider.commands.isEmpty())
    }

    @Test
    fun `add stop past the stop limit fails statically with the too_many_stops tag`() = runTest {
        every { resolver.resolve() } returns provider
        state.set(
            NavigationStateStore.Route("test", "Казань", listOf("1", "2", "3", "4", "5"), System.currentTimeMillis()),
        )

        val result = JSONObject(
            contributor.execute(
                AgentToolCall("2", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            )!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("too_many_stops", result.getString("reason"))
        assertEquals("Больше 5 остановок не добавлю.", result.getString("message"))
        assertTrue("static failures never reach the provider", provider.commands.isEmpty())
    }

    @Test
    fun `add stop after a provider switch fails statically with the provider_changed tag`() = runTest {
        every { resolver.resolve() } returns provider.copy(id = "other")
        state.set(
            NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()),
        )

        val result = JSONObject(
            contributor.execute(
                AgentToolCall("2", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            )!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("provider_changed", result.getString("reason"))
        assertTrue(result.getString("message").startsWith("Навигатор сменился"))
        assertTrue("static failures never reach the provider", provider.commands.isEmpty())
    }

    @Test
    fun `add stop on a provider without waypoint support fails with the no_waypoints tag`() = runTest {
        provider.capabilities = NavigationCapabilities(
            canStart = true,
            canAddStop = false,
            canManageRoute = false,
            canObserveGuidance = true,
        )
        every { resolver.resolve() } returns provider
        state.set(
            NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()),
        )

        val result = JSONObject(
            contributor.execute(
                AgentToolCall("2", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            )!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_waypoints_support", result.getString("reason"))
        assertTrue("static failures never reach the provider", provider.commands.isEmpty())
    }

    @Test
    fun `start with waypoints on a provider without waypoint support fails with the no_waypoints tag`() =
        runTest {
            provider.capabilities = NavigationCapabilities(
                canStart = true,
                canAddStop = false,
                canManageRoute = false,
                canObserveGuidance = true,
            )

            val result = start("Дом", listOf("АЗС"))

            assertFalse(result.getBoolean("ok"))
            assertEquals("no_waypoints_support", result.getString("reason"))
            assertTrue("static failures never reach the provider", provider.commands.isEmpty())
        }

    private class FakeNavProvider(
        override var id: String = "test",
        override var capabilities: NavigationCapabilities = NavigationCapabilities(
            canStart = true,
            canAddStop = true,
            canManageRoute = true,
            canObserveGuidance = true,
        ),
        var result: NavigationResult = NavigationResult.Ok("guidance_started"),
    ) : NavigationProvider {
        val commands = mutableListOf<NavigationCommand>()

        override suspend fun execute(command: NavigationCommand): NavigationResult {
            commands += command
            return result
        }

        fun copy(id: String): FakeNavProvider =
            FakeNavProvider(id, capabilities, result).also { it.commands.addAll(commands) }
    }
}

// Logic Verified: Ok/Degraded/Unsupported/Failed tag+message shapes; static failures
// (missing_destination, no_active_route, too_many_stops, provider_changed, no_waypoints_support)
// carry reason tags without touching the provider.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (local FakeNavProvider only).
// Review Status: not yet reviewed.
