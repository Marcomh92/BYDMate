package com.bydmate.app.agent.nav

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.ToolResultContract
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
 * The model-facing English `message`/`manual` sentences (U1) ride alongside the raw machine
 * tags in `reason`/`manual_reason` so card feedback can localize them. Static
 * early failures (missing destination, no route, too many stops, provider switch, missing
 * capability) carry the same tag shape as provider-driven results.
 *
 * Adversary notes (T2: one angle per result shape + static branch):
 * - each [NavigationResult] variant must expose its tag (Ok detail, Degraded pair, Unsupported,
 *   Failed) — a variant that forgot its tag would silently fall back to raw English in EN UI.
 * - static failures bypass the provider entirely, so they must build the tag JSON themselves;
 *   a static branch returning a message without its reason would poison the drift guard.
 * - Degraded must keep BOTH the reason and the manual_reason: the voice layer joins them
 *   reason-first, and dropping either half breaks the join.
 * Consciously skipped: provider internals (their tags are pinned here at the contributor
 * boundary only); ChoiceNavCallFlowTest still owns the A3 English wording pin.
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
            "Use only for controlled navigator and app-tracked route identity: provider, " +
                "can_start, can_add_stop, note, destination/stops/age_min (or active_route=false). " +
                "Not for live guidance (get_navigation_context) or energy/speed/SOC (get_route_info).",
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
    fun `start ok keeps the English message and exposes the reason tag`() = runTest {
        provider.result = NavigationResult.Ok("guidance_started")

        val result = start("Дом")

        assertTrue(result.getBoolean("ok"))
        assertEquals("guidance_started", result.getString("reason"))
        assertEquals("Navigation started.", result.getString("message"))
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
            "Some stops did not fit in the link and were not added.",
            result.getString("message"),
        )
        assertEquals(
            "Add the remaining stops manually in Google Maps.",
            result.getString("manual"),
        )
    }

    @Test
    fun `failed result keeps the reason tag with the English message`() = runTest {
        provider.result = NavigationResult.Failed("google_maps_not_installed")

        val result = start("Дом")

        assertFalse(result.getBoolean("ok"))
        assertEquals("google_maps_not_installed", result.getString("reason"))
        assertEquals("Navigator is not installed.", result.getString("message"))
        assertEquals(
            ToolResultContract.hintForStatus("failed"),
            result.getString("hint"),
        )
        assertFalse("failed results carry no manual hint", result.has("manual"))
        assertFalse("failed results carry no manual_reason tag", result.has("manual_reason"))
    }

    @Test
    fun `unsupported capability keeps the reason tag`() = runTest {
        provider.result = NavigationResult.Unsupported("google_maps_has_no_clear_intent")
        every { resolver.resolve() } returns provider
        state.set(
            NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()),
        )

        val result = JSONObject(
            contributor.execute(AgentToolCall("1", "navigation_clear", "{}"), JSONObject())!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("unsupported", result.getString("status"))
        assertEquals("google_maps_has_no_clear_intent", result.getString("reason"))
        assertEquals(
            "This navigator cannot stop navigation by command \u2014 tap Stop in it.",
            result.getString("message"),
        )
        assertEquals(
            ToolResultContract.hintForStatus("unsupported"),
            result.getString("hint"),
        )
        assertFalse("unsupported results carry no manual hint", result.has("manual"))
        assertFalse("unsupported results carry no manual_reason tag", result.has("manual_reason"))
        assertEquals(
            "an unsupported clear must not drop the tracked route",
            "Казань",
            state.current()?.destination,
        )
    }

    @Test
    fun `successful clear drops the tracked route`() = runTest {
        provider.result = NavigationResult.Ok("route_cleared")
        every { resolver.resolve() } returns provider
        state.set(
            NavigationStateStore.Route("test", "Казань", listOf("АЗС"), System.currentTimeMillis()),
        )

        val result = JSONObject(
            contributor.execute(AgentToolCall("1", "navigation_clear", "{}"), JSONObject())!!,
        )

        assertTrue(result.getBoolean("ok"))
        assertEquals("route_cleared", result.getString("reason"))
        assertEquals("an Ok clear must clear the tracked route", null, state.current())
    }

    @Test
    fun `blank destination fails statically with the missing_destination tag`() = runTest {
        val result = start("   ")

        assertFalse(result.getBoolean("ok"))
        assertEquals("missing_destination", result.getString("reason"))
        assertEquals("Destination not specified.", result.getString("message"))
        assertEquals(
            ToolResultContract.hintForStatus("missing_destination"),
            result.getString("hint"),
        )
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
        assertEquals(
            ToolResultContract.hintForStatus("no_active_route"),
            result.getString("hint"),
        )
        assertTrue(result.getString("message").startsWith("Route not started"))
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
        assertEquals(
            ToolResultContract.hintForStatus("too_many_stops"),
            result.getString("hint"),
        )
        assertEquals("I can add at most 5 stops.", result.getString("message"))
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
        assertEquals("provider_changed", result.getString("status"))
        assertEquals(
            ToolResultContract.hintForStatus("provider_changed"),
            result.getString("hint"),
        )
        assertTrue(result.getString("message").startsWith("The navigator changed"))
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

    // U3: navigation_status carries hub route facts additively; a tracked route from the
    // other guidance family is omitted whole (no stops/age/destination of the wrong route).
    private suspend fun status(): JSONObject {
        every { resolver.resolve() } returns provider
        return JSONObject(
            contributor.execute(AgentToolCall("9", "navigation_status", "{}"), JSONObject())!!,
        )
    }

    private fun hubFacts(
        destination: String = "",
        timeSec: Int = 720,
        atMs: Long,
        source: String = "google_notification",
    ) = com.bydmate.app.navdata.NavRouteFacts(destination, timeSec, 5400, "19:42", source, atMs)

    @Test
    fun `navigation_status carries hub route facts with destination and age`() = runTest {
        com.bydmate.app.navdata.NavGuidanceHub.reset()
        val now = System.currentTimeMillis()
        com.bydmate.app.navdata.NavGuidanceHub.updateRouteFacts(
            hubFacts(destination = "ТЦ Европа", atMs = now - 65_000),
            com.bydmate.app.navdata.NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = now - 65_000,
        )

        val result = status()

        assertTrue(result.getBoolean("destination_known"))
        assertEquals("ТЦ Европа", result.getString("destination"))
        assertEquals(720, result.getInt("remaining_time_s"))
        assertEquals(5400, result.getInt("remaining_distance_m"))
        assertEquals("19:42", result.getString("arrival_time"))
        assertEquals("google_notification", result.getString("route_facts_source"))
        assertTrue(result.getLong("route_facts_age_s") in 60..75)
        assertFalse(result.has("hint"))
        assertFalse(result.has("stops"))
    }

    @Test
    fun `navigation_status with live facts but unknown destination carries the honest hint`() = runTest {
        com.bydmate.app.navdata.NavGuidanceHub.reset()
        val now = System.currentTimeMillis()
        com.bydmate.app.navdata.NavGuidanceHub.updateRouteFacts(
            hubFacts(atMs = now - 1000),
            com.bydmate.app.navdata.NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = now - 1000,
        )

        val result = status()

        assertFalse(result.getBoolean("destination_known"))
        assertEquals(
            com.bydmate.app.navdata.NavRouteFacts.DESTINATION_UNKNOWN_HINT,
            result.getString("hint"),
        )
        assertEquals(720, result.getInt("remaining_time_s"))
        assertFalse(result.has("destination"))
    }

    @Test
    fun `navigation_status omits a tracked route from the other guidance family`() = runTest {
        com.bydmate.app.navdata.NavGuidanceHub.reset()
        val now = System.currentTimeMillis()
        state.set(
            NavigationStateStore.Route(
                GoogleMapsNavigationProvider.ID, "Казань", listOf("АЗС"), now - 120_000,
            ),
        )
        com.bydmate.app.navdata.NavGuidanceHub.updateRouteFacts(
            hubFacts(atMs = now - 1000),
            com.bydmate.app.navdata.NavGuidanceHub.GuidanceFamily.YANDEX,
            nowMs = now - 1000,
        )

        val result = status()

        assertFalse(result.getBoolean("active_route"))
        assertFalse("wrong-family stops must not leak", result.has("stops"))
        assertFalse("wrong-family age must not leak", result.has("age_min"))
        assertFalse("wrong-family destination must not leak", result.has("destination"))
        assertFalse(result.getBoolean("destination_known"))
    }

    @Test
    fun `navigation_status keeps a matching tracked route stops and age beside the facts`() = runTest {
        com.bydmate.app.navdata.NavGuidanceHub.reset()
        val now = System.currentTimeMillis()
        state.set(NavigationStateStore.Route("test", "Казань", listOf("АЗС"), now - 120_000))
        com.bydmate.app.navdata.NavGuidanceHub.updateRouteFacts(
            hubFacts(atMs = now - 1000, source = "yandex_notification"),
            com.bydmate.app.navdata.NavGuidanceHub.GuidanceFamily.YANDEX,
            nowMs = now - 1000,
        )

        val result = status()

        // The tracked-route branch signals liveness with stops/age instead of active_route.
        assertFalse(result.has("active_route"))
        assertEquals("АЗС", result.getJSONArray("stops").getString(0))
        assertEquals(2L, result.getLong("age_min"))
        assertEquals("Казань", result.getString("destination"))
        assertTrue(result.getBoolean("destination_known"))
        assertEquals(720, result.getInt("remaining_time_s"))
    }

    @Test
    fun `navigation_status with nothing live omits facts and the hint`() = runTest {
        com.bydmate.app.navdata.NavGuidanceHub.reset()
        state.clear()

        val result = status()

        assertFalse(result.getBoolean("active_route"))
        assertFalse(result.getBoolean("destination_known"))
        assertFalse(result.has("hint"))
        assertFalse(result.has("remaining_time_s"))
        assertFalse(result.has("route_facts_age_s"))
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
