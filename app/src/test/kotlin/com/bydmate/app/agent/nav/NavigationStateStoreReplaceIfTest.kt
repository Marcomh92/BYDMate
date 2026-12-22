package com.bydmate.app.agent.nav

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.data.automation.GoogleMultistopMode
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-038 item 2, store half: [NavigationStateStore.replaceIf] is the atomic conditional commit
 * the leg advancer uses after a suspended launch. It writes (and persists) only when the tracked
 * route still equals the expected one; a lost commit against a concurrent newer route writes
 * nothing. Event suppression on a lost commit is pinned in `RouteLegAdvancerLaunchCommitTest`.
 */
class NavigationStateStoreReplaceIfTest {

    private class RecordingPersistence : RoutePlanPersistence {
        val saves = mutableListOf<NavigationStateStore.Route>()

        override fun restore(): NavigationStateStore.Route? = null

        override fun save(route: NavigationStateStore.Route) {
            saves += route
        }

        override fun clear() = Unit
    }

    private fun route(startedAtMs: Long, destination: String = "Home street") =
        NavigationStateStore.Route(
            providerId = GoogleMapsNavigationProvider.ID,
            destination = destination,
            waypoints = listOf("Stop one street"),
            startedAtMs = startedAtMs,
            destinationLat = 52.0,
            destinationLon = 5.0,
            routingQuery = "Home street 1",
            currentTarget = NavigationStateStore.RouteTarget(
                "Stop one", "Stop one street", 52.1, 5.1, AddressPrecision.HOUSE,
            ),
            remainingStops = listOf(
                NavigationStateStore.RouteTarget("Home street", "Home street 1", 52.0, 5.0, AddressPrecision.HOUSE),
            ),
            strategy = GoogleMultistopMode.LEGS,
        )

    @Test fun `replaceIf commits and persists when the expected route still matches`() {
        val persistence = RecordingPersistence()
        val store = NavigationStateStore(persistence)
        val expected = route(startedAtMs = 1_000L)
        val next = route(startedAtMs = 2_000L)
        store.set(expected)

        assertTrue(store.replaceIf(expected, next))

        assertEquals(next, store.current())
        assertEquals(listOf(expected, next), persistence.saves)
    }

    // The lost-race shape: the advancer read the observed route, then a concurrent new-route
    // start committed, then the conditional commit runs. Nothing may be written or persisted.
    @Test fun `replaceIf writes nothing when a concurrent newer route already replaced the expected one`() {
        val persistence = RecordingPersistence()
        val store = NavigationStateStore(persistence)
        val expected = route(startedAtMs = 1_000L)
        val concurrent = route(startedAtMs = 1_500L, destination = "Office park")
        val advanced = route(startedAtMs = 2_000L)
        store.set(expected)
        store.set(concurrent)

        assertFalse(store.replaceIf(expected, advanced))

        assertEquals("the newer route survives the lost commit", concurrent, store.current())
        assertEquals(
            "no write and no persistence mirror for the lost commit",
            listOf(expected, concurrent),
            persistence.saves,
        )
    }

    @Test fun `replaceIf with a null expected route commits only into an empty store`() {
        val persistence = RecordingPersistence()
        val store = NavigationStateStore(persistence)
        val first = route(startedAtMs = 1_000L)
        val second = route(startedAtMs = 2_000L, destination = "Office park")

        assertTrue("null expected matches the empty store", store.replaceIf(null, first))
        assertFalse("null expected no longer matches once a route is tracked", store.replaceIf(null, second))

        assertEquals(first, store.current())
        assertEquals(listOf(first), persistence.saves)
    }

    // The expected route is compared structurally (data-class equality), not by reference: a
    // caller that reconstructed the observed route must still commit.
    @Test fun `replaceIf commits when expected is a structurally equal distinct instance`() {
        val persistence = RecordingPersistence()
        val store = NavigationStateStore(persistence)
        val expected = route(startedAtMs = 1_000L)
        val next = route(startedAtMs = 2_000L)
        store.set(expected)

        assertTrue(store.replaceIf(expected.copy(), next))

        assertEquals(next, store.current())
        assertEquals(listOf(expected, next), persistence.saves)
    }

    // Structural pin for the atomicity contract (same reflection style as the wiring tests):
    // compare-and-write under the store monitor is what keeps a lock-free concurrent start
    // from landing between the check and the write.
    @Test fun `replaceIf is synchronized`() {
        val method = NavigationStateStore::class.java.getMethod(
            "replaceIf",
            NavigationStateStore.Route::class.java,
            NavigationStateStore.Route::class.java,
        )

        assertTrue(
            "replaceIf must be @Synchronized so compare and write are atomic",
            Modifier.isSynchronized(method.modifiers),
        )
    }
}
