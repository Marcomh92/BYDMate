package com.bydmate.app.agent.context

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.voice.VoiceGate
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U3/M1: `get_navigation_context` contract — family gating between the tracked route the app
 * launched and the live hub family, freshness of the tracked route, and honest
 * destination-known reporting (never a fabricated destination, never the other family's).
 */
class ContextSnapshotFormatterNavigationTest {

    private val now = 2_000_000_000_000L

    @Before fun resetHub() {
        NavGuidanceHub.reset()
    }

    private fun facts(
        destination: String = "",
        timeSec: Int = 0,
        distM: Int = 0,
        source: String = "google_notification",
    ) = NavRouteFacts(destination, timeSec, distM, "", source, now - 5_000L)

    private fun route(
        providerId: String = GoogleMapsNavigationProvider.ID,
        destination: String = "Tracked Address",
        startedAtMs: Long = now - 60_000L,
    ) = NavigationStateStore.Route(
        providerId = providerId,
        destination = destination,
        waypoints = emptyList(),
        startedAtMs = startedAtMs,
    )

    private fun snapshot(facts: NavRouteFacts = NavRouteFacts()) =
        NavGuidanceHub.Snapshot(routeFacts = facts)

    private fun navigation(
        route: NavigationStateStore.Route?,
        snapshot: NavGuidanceHub.Snapshot,
        hubFamily: NavGuidanceHub.GuidanceFamily? = null,
    ) = JSONObject(
        ContextSnapshotFormatter.navigation(route, snapshot, now, hubFamily),
    )

    @Test fun `no route no guidance and no facts is a no_active_route error`() {
        val out = navigation(null, snapshot())
        assertFalse(out.getBoolean("ok"))
        assertEquals("no_active_route", out.getString("status"))
    }

    @Test fun `fresh tracked route of the hub family supplies the destination in launched shape`() {
        val out = navigation(
            route(),
            snapshot(),
            hubFamily = NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertTrue(out.getBoolean("ok"))
        assertEquals("app", out.getString("route_source"))
        assertEquals(GoogleMapsNavigationProvider.ID, out.getString("provider"))
        assertEquals("Tracked Address", out.getString("destination"))
        assertTrue(out.getBoolean("destination_known"))
        assertTrue(out.getBoolean("route_fresh"))
        assertEquals(60L, out.getLong("route_age_s"))
        assertFalse(out.has("hint"))
    }

    @Test fun `tracked route from another family is hidden and facts destination wins`() {
        val out = navigation(
            route(),
            snapshot(facts(destination = "Facts Address", distM = 1200)),
            hubFamily = NavGuidanceHub.GuidanceFamily.YANDEX,
        )
        assertEquals("Facts Address", out.getString("destination"))
        assertEquals("external", out.getString("route_source"))
        assertFalse(out.has("provider"))
        assertTrue(out.getBoolean("destination_known"))
    }

    @Test fun `stale tracked route never supplies the destination over live facts`() {
        val stale = route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS - 1)
        val out = navigation(
            stale,
            snapshot(facts(destination = "Facts Address", timeSec = 300)),
            hubFamily = NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals("Facts Address", out.getString("destination"))
        assertEquals("external", out.getString("route_source"))
    }

    @Test fun `stale launched shape without live data reports route_fresh false and unknown destination`() {
        val stale = route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS - 1_000L)
        val out = navigation(stale, snapshot())
        assertEquals("app", out.getString("route_source"))
        assertFalse(out.getBoolean("route_fresh"))
        assertFalse(out.getBoolean("destination_known"))
        assertFalse("stale destination must not be presented as known", out.has("destination"))
    }

    @Test fun `blank tracked destination is not fresh evidence`() {
        val out = navigation(
            route(destination = "  "),
            snapshot(facts(destination = "Facts Address", timeSec = 600)),
            hubFamily = NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals("Facts Address", out.getString("destination"))
    }

    @Test fun `facts only snapshot is external with known destination and no hint`() {
        val out = navigation(null, snapshot(facts(destination = "Facts Address", timeSec = 720, distM = 5400)))
        assertEquals("external", out.getString("route_source"))
        assertEquals("Facts Address", out.getString("destination"))
        assertTrue(out.getBoolean("destination_known"))
        assertFalse(out.has("hint"))
        assertEquals(720, out.getInt("remaining_time_s"))
        assertEquals(5400, out.getInt("remaining_distance_m"))
        assertEquals(5L, out.getLong("route_facts_age_s"))
    }

    @Test fun `live facts without a destination answer destination_known false with the honest hint`() {
        val out = navigation(null, snapshot(facts(timeSec = 720)))
        assertFalse(out.getBoolean("destination_known"))
        assertFalse(out.has("destination"))
        assertEquals(NavRouteFacts.DESTINATION_UNKNOWN_HINT, out.getString("hint"))
    }

    @Test fun `guidance family follows only the google provider id`() {
        assertEquals(
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            route(providerId = GoogleMapsNavigationProvider.ID).guidanceFamily(),
        )
        assertEquals(
            NavGuidanceHub.GuidanceFamily.YANDEX,
            route(providerId = "yandex").guidanceFamily(),
        )
        assertEquals(
            NavGuidanceHub.GuidanceFamily.YANDEX,
            route(providerId = "").guidanceFamily(),
        )
    }

    @Test fun `coordinate tracked destination displays the facts label while the route stays launched`() {
        val out = navigation(
            route(destination = "55.75123,37.61789"),
            snapshot(facts(destination = "Аптека 36.6, Ленина 1", distM = 1200)),
            hubFamily = NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals("Аптека 36.6, Ленина 1", out.getString("destination"))
        assertEquals("app", out.getString("route_source"))
        assertTrue(out.getBoolean("destination_known"))
    }

    @Test fun `contributor passes the hub family so a mismatched tracked route stays hidden`() = runTest {
        val realNow = System.currentTimeMillis()
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts("Facts Address", 720, 5400, "", "google_notification", realNow),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = realNow,
        )
        val store = NavigationStateStore().apply {
            set(
                NavigationStateStore.Route(
                    providerId = "yandex",
                    destination = "Tracked Yandex Address",
                    waypoints = emptyList(),
                    startedAtMs = realNow,
                ),
            )
        }
        val contributor = ContextToolContributor(mockk<VoiceGate>(relaxed = true), store)

        val out = JSONObject(
            contributor.execute(AgentToolCall("1", ContextToolContributor.TOOL_NAVIGATION, "{}"), JSONObject())!!,
        )

        assertEquals("Facts Address", out.getString("destination"))
        assertEquals("external", out.getString("route_source"))
    }

    @Test fun `contributor tracked google route supplies destination when hub family matches`() = runTest {
        val realNow = System.currentTimeMillis()
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts("", 720, 0, "", "google_notification", realNow),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = realNow,
        )
        val store = NavigationStateStore().apply {
            set(
                NavigationStateStore.Route(
                    providerId = GoogleMapsNavigationProvider.ID,
                    destination = "Tracked Google Address",
                    waypoints = emptyList(),
                    startedAtMs = realNow,
                ),
            )
        }
        val contributor = ContextToolContributor(mockk<VoiceGate>(relaxed = true), store)

        val out = JSONObject(
            contributor.execute(AgentToolCall("1", ContextToolContributor.TOOL_NAVIGATION, "{}"), JSONObject())!!,
        )

        assertEquals("Tracked Google Address", out.getString("destination"))
        assertEquals("app", out.getString("route_source"))
        assertTrue(out.getBoolean("destination_known"))
    }
}
