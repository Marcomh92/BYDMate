package com.bydmate.app.navdata

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.services.DeviceLiveContextProvider
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteLegAdvancer
import com.bydmate.app.assistant.services.RoutePlanLock
import com.bydmate.app.assistant.services.RouteStatusService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Route status, route end and live context of an app route the driver replaces in Google Maps. */
@OptIn(ExperimentalCoroutinesApi::class)
class GoogleDestinationRouteTest {

    private companion object {
        const val T0 = 1_700_000_000_000L
        val GOOGLE = NavGuidanceHub.GuidanceFamily.GOOGLE
    }

    private val state = NavigationStateStore()
    private val events = mutableListOf<ConversationEvent>()
    private var here: RouteAnchor? = null
    private var baseMs = T0

    @Before fun setUp() = NavGuidanceHub.reset()

    @After fun tearDown() = NavGuidanceHub.reset()

    private fun TestScope.nowMs() = baseMs + testScheduler.currentTime

    private fun TestScope.service(advancer: RouteLegAdvancer? = null): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns null
        val location = object : CurrentLocationSource {
            override fun current(): RouteAnchor? = here
        }
        return RouteStatusService(
            state, assessor, NavigationEventSink { events += it }, backgroundScope, location, advancer,
        ).also {
            it.nowMs = { nowMs() }
            it.carParkedProbe = { null }
            it.carMovingProbe = { false }
        }
    }

    private fun evidence(atMs: Long) {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(arrivalTime = "14:15", source = "google_notification"),
            GOOGLE,
            nowMs = atMs,
        )
    }

    private fun startInMaps(destination: String?, atMs: Long) {
        if (destination != null) NavGuidanceHub.sightGoogleDestination(destination, atMs - 2_000)
        NavGuidanceHub.noteGoogleStart(atMs - 1_000)
        evidence(atMs)
    }

    private fun trackHomeRoute() {
        state.set(
            NavigationStateStore.Route(
                providerId = GoogleMapsNavigationProvider.ID,
                destination = "Home street",
                waypoints = emptyList(),
                startedAtMs = T0,
                destinationLat = 52.0,
                destinationLon = 5.1,
            ),
        )
    }

    private suspend fun RouteStatusService.route(): ActiveRoute = (current() as RouteStatusOutcome.Active).route

    private fun contextRoute(atMs: Long) =
        DeviceLiveContextProvider(state).also { it.nowMs = { atMs } }.current().route

    @Test fun `the app's own preview and Start keep the tracked label`() = runTest {
        trackHomeRoute()
        startInMaps("Homestraat 1, Utrecht", T0 + 3_000)
        baseMs = T0 + 3_000

        assertEquals("Home street", service().route().destination)
        assertEquals("Home street", contextRoute(nowMs())?.destination)
    }

    @Test fun `a driver replacement is reported at once and by the stale read`() = runTest {
        trackHomeRoute()
        startInMaps("Home street", T0 + 3_000)
        startInMaps("Dam 1", T0 + 60_000)
        baseMs = T0 + 60_000
        val service = service()

        assertEquals("Dam 1", service.route().destination)
        assertNull("the old plan's coordinates must go with it", service.route().destinationLat)
        assertEquals("Dam 1", contextRoute(nowMs())?.destination)

        baseMs = T0 + 200_000
        val stale = service.route()
        assertEquals(true, stale.isStale)
        assertEquals("Dam 1", stale.destination)
        assertEquals("Dam 1", contextRoute(nowMs())?.destination)
    }

    @Test fun `an unnamed replacement never shows the old destination`() = runTest {
        trackHomeRoute()
        startInMaps("Home street", T0 + 3_000)
        startInMaps(null, T0 + 60_000)
        baseMs = T0 + 60_000

        assertNull(service().route().destination)
        assertNotNull(contextRoute(nowMs()))
        assertNull(contextRoute(nowMs())?.destination)
    }

    @Test fun `a replaced plan stops acting and ends after the grace as cancelled`() = runTest {
        trackHomeRoute()
        startInMaps("Home street", T0 + 3_000)
        val advancer = mockk<RouteLegAdvancer>()
        every { advancer.planLock } returns RoutePlanLock()
        coEvery { advancer.onWatcherTick(any(), any(), any(), any()) } returns RouteLegAdvancer.Action.NONE
        startInMaps("Dam 1", T0 + 60_000)
        baseMs = T0 + 60_000
        service(advancer)
        // Standing at the old destination: the arrival gate would fire if it still ran.
        here = RouteAnchor(52.0, 5.1)

        advanceTimeBy(RouteStatusService.REPLACED_ROUTE_GRACE_MS)
        assertNotNull(state.current())
        assertEquals(emptyList<String>(), events.map { it.text })

        advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS)
        assertNull(state.current())
        assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
        coVerify(exactly = 0) { advancer.onWatcherTick(any(), any(), any(), any()) }

        // The navdata lane now follows the new route.
        NavGuidanceHub.clearRouteFacts(GOOGLE)
        NavGuidanceHub.noteNotificationRemoved(GOOGLE, nowMs())
        advanceTimeBy(RouteStatusService.REMOVAL_GRACE_MS + 2 * RouteStatusService.WATCH_INTERVAL_MS)
        assertEquals("route to Dam 1 ended: cancelled", events.last().text)
    }

    // Once the removal grace passed, the live facts carry no destination any more.
    @Test fun `the end event still names the destination after the Google route stopped being established`() = runTest {
        startInMaps("Dam 1", T0)
        service()
        advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS)

        NavGuidanceHub.noteNotificationRemoved(GOOGLE, nowMs())
        advanceTimeBy(NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 2 * RouteStatusService.WATCH_INTERVAL_MS)

        assertEquals(listOf("route to Dam 1 ended: cancelled"), events.map { it.text })
    }

    @Test fun `the end event of an unknown replacement names no earlier destination`() = runTest {
        startInMaps("Dam 1", T0)
        service()
        advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS)

        startInMaps(null, nowMs())
        advanceTimeBy(2 * RouteStatusService.WATCH_INTERVAL_MS)
        NavGuidanceHub.clearRouteFacts(GOOGLE)
        NavGuidanceHub.noteNotificationRemoved(GOOGLE, nowMs())
        advanceTimeBy(RouteStatusService.REMOVAL_GRACE_MS + 2 * RouteStatusService.WATCH_INTERVAL_MS)

        assertEquals(listOf("route ended: cancelled"), events.map { it.text })
    }
}
