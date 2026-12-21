package com.bydmate.app.agent.nav

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.data.automation.GoogleMultistopMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * D4.1 route-plan persistence, pure-JVM half: [NavigationStateStore] restores a stored plan
 * only when it is younger than [NavigationStateStore.MAX_ROUTE_AGE_MS], stamps `restoredAtMs`,
 * and mirrors every set/clear into [RoutePlanPersistence]. Runs against a recording fake; the
 * SharedPreferences round-trip lives in [SharedPrefsRoutePlanPersistenceTest] (Robolectric).
 */
class NavigationStateStorePersistenceTest {

    private class RecordingPersistence(var stored: NavigationStateStore.Route? = null) : RoutePlanPersistence {
        val saves = mutableListOf<NavigationStateStore.Route>()
        var clears = 0

        override fun restore(): NavigationStateStore.Route? = stored

        override fun save(route: NavigationStateStore.Route) {
            saves += route
            stored = route
        }

        override fun clear() {
            clears++
            stored = null
        }
    }

    private fun route(
        startedAtMs: Long,
        destination: String = "Home street",
    ) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = destination,
        waypoints = listOf("Stop one"),
        startedAtMs = startedAtMs,
        destinationLat = 52.0,
        destinationLon = 5.1,
        routingQuery = "Home street 1",
        currentTarget = NavigationStateStore.RouteTarget("Stop one", "Stop one street", 52.1, 5.2, AddressPrecision.HOUSE),
        remainingStops = listOf(
            NavigationStateStore.RouteTarget("Home street", "Home street 1", 52.0, 5.1, AddressPrecision.HOUSE),
        ),
        strategy = GoogleMultistopMode.NATIVE,
        previewDeadlineMs = startedAtMs + 120_000L,
    )

    @Test fun `young stored route is restored and stamped with the restore time`() {
        val before = System.currentTimeMillis()
        val persistence = RecordingPersistence(route(startedAtMs = before - 60_000L))

        val store = NavigationStateStore(persistence)

        val restored = store.current()
        assertNotNull(restored)
        assertEquals("Home street", restored!!.destination)
        assertTrue(
            "restoredAtMs ${restored.restoredAtMs} must be stamped at restore (>= $before)",
            restored.restoredAtMs != null && restored.restoredAtMs >= before,
        )
        assertEquals(0, persistence.clears)
    }

    @Test fun `stored route just inside the age limit is restored`() {
        val now = System.currentTimeMillis()
        val persistence = RecordingPersistence(route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS + 60_000L))

        val store = NavigationStateStore(persistence)

        assertNotNull(store.current())
    }

    @Test fun `stored route at the exact lower age boundary is restored`() {
        // startedAt == now - MAX_ROUTE_AGE_MS + 1 is the oldest restorable stamp (the restore
        // window's inclusive lower bound). The store reads the wall clock internally, so a
        // construction whose read ticks past the capture rejects; retry until a same-ms read
        // lands exactly on the boundary let it through.
        repeat(30) {
            val persistence = RecordingPersistence(
                route(startedAtMs = System.currentTimeMillis() - NavigationStateStore.MAX_ROUTE_AGE_MS + 1),
            )
            if (NavigationStateStore(persistence).current() != null) return
        }
        fail("the exact-boundary route was never restored in 30 attempts")
    }

    @Test fun `stored route aged exactly MAX_ROUTE_AGE_MS is rejected and cleared`() {
        val now = System.currentTimeMillis()
        val persistence = RecordingPersistence(route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS))

        val store = NavigationStateStore(persistence)

        assertNull(store.current())
        assertNull(persistence.stored)
        assertEquals(1, persistence.clears)
    }

    @Test fun `expired stored route is rejected and cleared from persistence`() {
        val now = System.currentTimeMillis()
        val persistence = RecordingPersistence(
            route(startedAtMs = now - NavigationStateStore.MAX_ROUTE_AGE_MS - 1),
        )

        val store = NavigationStateStore(persistence)

        assertNull(store.current())
        assertEquals("an expired plan must not linger on disk", null, persistence.stored)
        assertEquals(1, persistence.clears)
    }

    @Test fun `future stored route is rejected and cleared`() {
        val persistence = RecordingPersistence(route(startedAtMs = System.currentTimeMillis() + 60_000L))

        val store = NavigationStateStore(persistence)

        assertNull(store.current())
        assertNull(persistence.stored)
    }

    @Test fun `corrupt MIN_VALUE startedAtMs is rejected and cleared`() {
        val persistence = RecordingPersistence(route(startedAtMs = Long.MIN_VALUE))

        val store = NavigationStateStore(persistence)

        assertNull(store.current())
        assertNull(persistence.stored)
    }

    @Test fun `set persists and clear removes memory and stored copy`() {
        val persistence = RecordingPersistence()
        val store = NavigationStateStore(persistence)
        val issued = route(startedAtMs = System.currentTimeMillis())

        store.set(issued)
        assertEquals(issued, store.current())
        assertEquals(issued, persistence.stored)
        assertEquals(listOf(issued), persistence.saves)

        store.clear()
        assertNull(store.current())
        assertNull(persistence.stored)
        assertEquals(1, persistence.clears)
    }

    @Test fun `NoOp persistence never restores and tolerates set and clear`() {
        val store = NavigationStateStore(NoOpRoutePlanPersistence)

        store.set(route(startedAtMs = System.currentTimeMillis()))
        assertNotNull(store.current())
        store.clear()
        assertNull(store.current())
        assertNull(NavigationStateStore(NoOpRoutePlanPersistence).current())
    }

}
