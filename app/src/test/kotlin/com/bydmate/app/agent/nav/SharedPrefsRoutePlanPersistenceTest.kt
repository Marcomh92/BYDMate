package com.bydmate.app.agent.nav

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.data.automation.GoogleMultistopMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D4.1 SharedPreferences half: [SharedPrefsRoutePlanPersistence] round-trips every plan field,
 * corrupt/non-finite stored data never resurrects a route, and a store over it honours the
 * restore age window. Split from the pure-JVM age-logic suite so only these tests pay for
 * Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SharedPrefsRoutePlanPersistenceTest {

    private fun route(startedAtMs: Long) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one"),
        startedAtMs = startedAtMs,
        destinationLat = 52.0,
        destinationLon = 5.1,
        routingQuery = "Home street 1",
        currentTarget = NavigationStateStore.RouteTarget(
            "Stop one", "Stop one street", 52.1, 5.2, AddressPrecision.HOUSE,
        ),
        remainingStops = listOf(
            NavigationStateStore.RouteTarget("Home street", "Home street 1", 52.0, 5.1, AddressPrecision.HOUSE),
        ),
        strategy = GoogleMultistopMode.NATIVE,
        previewDeadlineMs = startedAtMs + 120_000L,
    )
    // --- SharedPreferences round-trip ---

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun clearPrefs() {
        context.getSharedPreferences("bydmate_route_plan", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun rawPrefs() = context.getSharedPreferences("bydmate_route_plan", Context.MODE_PRIVATE)

    @Test fun `shared prefs persistence round-trips every plan field`() {
        val persistence = SharedPrefsRoutePlanPersistence(context)
        val issued = route(startedAtMs = 1_700_000_000_000L).copy(restoredAtMs = 1_700_000_060_000L)

        persistence.save(issued)

        assertEquals(issued, persistence.restore())
    }

    @Test fun `shared prefs restore of corrupt JSON yields null`() {
        rawPrefs().edit().putString("route_plan_v1", "{not json").commit()

        assertNull(SharedPrefsRoutePlanPersistence(context).restore())
    }

    @Test fun `shared prefs restore of a route missing required fields yields null`() {
        rawPrefs().edit().putString("route_plan_v1", """{"providerId":"google"}""").commit()

        assertNull(SharedPrefsRoutePlanPersistence(context).restore())
    }

    @Test fun `non-finite coordinates are not persisted`() {
        val persistence = SharedPrefsRoutePlanPersistence(context)
        val issued = route(startedAtMs = 1_700_000_000_000L).copy(
            destinationLat = Double.NaN,
            destinationLon = Double.POSITIVE_INFINITY,
            currentTarget = NavigationStateStore.RouteTarget("Stop", "Stop street", Double.NaN, 5.2),
        )

        persistence.save(issued)

        val restored = persistence.restore()
        assertNotNull(restored)
        assertNull(restored!!.destinationLat)
        assertNull(restored.destinationLon)
        assertNull(restored.currentTarget?.lat)
        assertEquals(5.2, restored.currentTarget?.lon)
    }

    @Test fun `store over shared prefs restores a young plan and clear wipes the stored copy`() {
        val persistence = SharedPrefsRoutePlanPersistence(context)
        val now = System.currentTimeMillis()
        persistence.save(route(startedAtMs = now - 30_000L))

        val store = NavigationStateStore(persistence)
        assertNotNull(store.current())
        assertTrue((store.current()!!.restoredAtMs ?: 0L) >= now)

        store.clear()
        assertNull(store.current())
        assertNull(persistence.restore())
    }

    @Test fun `store over shared prefs rejects an expired plan and wipes it`() {
        val persistence = SharedPrefsRoutePlanPersistence(context)
        val now = System.currentTimeMillis()
        persistence.save(route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS - 1))

        val store = NavigationStateStore(persistence)

        assertNull(store.current())
        assertNull(persistence.restore())
    }
}
