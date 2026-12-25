package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.media.GoogleMapsScreen
import com.bydmate.app.navdata.NavGuidanceHub
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** D2.4 late Start presses on virtual time; every time below is milliseconds after the launch. */
@OptIn(ExperimentalCoroutinesApi::class)
class GoogleStartPresserTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
    }

    @Before @After fun resetHub() = NavGuidanceHub.reset()

    /** Fake Maps: what is on screen is a function of the virtual time. */
    private class Car(private val test: TestScope) : GoogleStartPresser.Env {
        val state = NavigationStateStore()
        val route = NavigationStateStore.Route(
            providerId = "google_maps",
            destination = "Home",
            waypoints = listOf("Stop"),
            startedAtMs = NOW,
            previewDeadlineMs = NOW + 120_000L,
        )
        val presser = GoogleStartPresser(test, { NOW + test.currentTime }, state, this)

        var button: (Long) -> Boolean = { false }
        var preview: (Long) -> Boolean = { button(it) }
        var key: (Long) -> String? = { "NEW" }
        var bare = false
        var guidanceAfterClick = false
        val clicks = mutableListOf<Long>()

        init {
            state.set(route)
        }

        fun watch(staleKey: String? = null, pressedAt: Long? = null, isSameTrip: Boolean = false) = presser.watch(
            GoogleStartPresser.Launch(
                presser.generation,
                GoogleStartPresser.PreviewHold(NOW, staleKey, isSameTrip),
                pressedAt?.let { NOW + it },
            ),
        )

        fun at(ms: Long, block: () -> Unit) {
            test.launch {
                delay(ms - test.currentTime)
                block()
            }
        }

        override fun a11yConnected(): Boolean = true

        override fun screen(): GoogleMapsScreen {
            val t = test.currentTime
            val shown = preview(t)
            return GoogleMapsScreen(
                windowFound = true,
                guidance = guidanceAfterClick && clicks.isNotEmpty(),
                preview = shown,
                previewKey = if (shown) key(t) else null,
                bareStart = shown && bare && button(t),
            )
        }

        override fun buttonVisible(): Boolean = button(test.currentTime)

        override fun click(): Boolean {
            clicks += test.currentTime
            return true
        }

        override suspend fun wait(ms: Long) = delay(ms)
    }

    @Test fun `a button that appears after 15 s is pressed and guidance ends the watch`() = runTest {
        val car = Car(this).apply {
            preview = { true }
            button = { it >= 15_000L }
            guidanceAfterClick = true
        }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(15_000L), car.clicks)
        assertEquals("the watch ends on the first look that shows guidance", 15_500L, currentTime)
    }

    @Test fun `an ignored button is pressed three times, two seconds apart`() = runTest {
        val car = Car(this).apply { button = { it >= 5_000L } }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(5_000L, 7_000L, 9_000L), car.clicks)
    }

    @Test fun `the press made by the launch flow counts and spaces the late ones`() = runTest {
        val car = Car(this).apply { button = { it >= 5_000L } }

        car.watch(pressedAt = 4_000L)
        advanceUntilIdle()

        assertEquals(listOf(6_000L, 8_000L), car.clicks)
    }

    @Test fun `a plan whose deadline the watcher cleared is not pressed`() = runTest {
        val car = Car(this).apply { button = { it >= 5_000L } }
        car.at(3_000L) { car.state.set(car.route.copy(previewDeadlineMs = null)) }

        car.watch()
        advanceUntilIdle()

        assertTrue(car.clicks.isEmpty())
    }

    @Test fun `a cleared or replaced plan ends the watch`() = runTest {
        listOf<(Car) -> Unit>(
            { it.state.clear() },
            { it.state.set(it.route.copy(startedAtMs = NOW + 1L)) },
            { it.state.set(it.route.copy(waypoints = listOf("Other"))) },
        ).forEach { change ->
            val car = Car(this)
            val start = currentTime
            car.button = { it >= start + 5_000L }
            car.at(start + 3_000L) { change(car) }

            car.presser.watch(
                GoogleStartPresser.Launch(0, GoogleStartPresser.PreviewHold(NOW + start, null), null),
            )
            advanceUntilIdle()

            assertTrue(car.clicks.isEmpty())
        }
    }

    @Test fun `filled in coordinates keep the same plan watched`() = runTest {
        val car = Car(this).apply { button = { it >= 5_000L }; guidanceAfterClick = true }
        car.at(3_000L) { car.state.set(car.route.copy(destinationLat = 52.0, destinationLon = 5.1)) }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(5_000L), car.clicks)
    }

    @Test fun `a newer launch cancels the running watch and refuses an older launch`() = runTest {
        val car = Car(this).apply { button = { it >= 5_000L } }
        val older = GoogleStartPresser.Launch(car.presser.generation, GoogleStartPresser.PreviewHold(NOW, null), null)
        car.at(3_000L) { car.presser.cancel() }

        car.watch()
        advanceUntilIdle()
        car.presser.watch(older)
        advanceUntilIdle()

        assertTrue(car.clicks.isEmpty())
    }

    @Test fun `a preview that was seen and is gone ends the watch`() = runTest {
        val car = Car(this).apply {
            preview = { it < 4_000L || it >= 10_000L }
            button = { it >= 10_000L }
        }

        car.watch()
        advanceUntilIdle()

        assertTrue(car.clicks.isEmpty())
    }

    @Test fun `a short window transition does not count as leaving the preview`() = runTest {
        val car = Car(this).apply {
            preview = { it < 5_000L || it >= 6_500L }
            button = { it >= 6_500L }
            guidanceAfterClick = true
        }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(6_500L), car.clicks)
    }

    @Test fun `another route's preview after a press is not pressed`() = runTest {
        val car = Car(this).apply {
            button = { it >= 5_000L }
            key = { if (it < 6_000L) "NEW" else "OTHER" }
        }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(5_000L), car.clicks)
    }

    @Test fun `the watch ends 55 s after the launch even when it started late`() = runTest {
        val inside = Car(this).apply { preview = { true }; button = { it >= 54_500L }; guidanceAfterClick = true }
        inside.watch()
        advanceUntilIdle()
        assertEquals(listOf(54_500L), inside.clicks)

        val late = Car(this)
        val launchedAt = currentTime
        late.preview = { true }
        late.button = { it >= launchedAt + 55_000L }
        advanceTimeBy(10_000L)
        late.presser.watch(
            GoogleStartPresser.Launch(0, GoogleStartPresser.PreviewHold(NOW + launchedAt, null), null),
        )
        advanceUntilIdle()

        assertTrue(late.clicks.isEmpty())
        assertEquals(launchedAt + 55_000L, currentTime)
    }

    @Test fun `a bare Start label is not pressed before the settle`() = runTest {
        val car = Car(this).apply { button = { it >= 2_000L }; bare = true; guidanceAfterClick = true }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(3_500L), car.clicks)
    }

    @Test fun `a preview first seen within 1500 ms waits for the settle`() = runTest {
        val car = Car(this).apply { button = { it >= 1_500L }; guidanceAfterClick = true }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(3_500L), car.clicks)
    }

    @Test fun `an early preview is pressed as soon as its header changes`() = runTest {
        val car = Car(this).apply {
            button = { it >= 500L }
            key = { if (it < 1_000L) "OLD" else "NEW" }
            guidanceAfterClick = true
        }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(1_000L), car.clicks)
    }

    @Test fun `an unchanged preview of the same trip is pressed once it settled`() = runTest {
        val car = Car(this).apply { button = { true }; key = { "OLD" }; guidanceAfterClick = true }

        car.watch(staleKey = "OLD", isSameTrip = true)
        advanceUntilIdle()

        assertEquals(listOf(3_500L), car.clicks)
    }

    @Test fun `an unchanged preview of another trip is never pressed, to the end of the window`() = runTest {
        val car = Car(this).apply { button = { true }; key = { "OLD" } }

        car.watch(staleKey = "OLD")
        advanceUntilIdle()

        assertTrue(car.clicks.isEmpty())
        assertEquals("premise: the watch ran its whole window", 55_000L, currentTime)
    }

    @Test fun `a Start on a screen without the seen header is not pressed and the watch ends`() = runTest {
        val car = Car(this).apply {
            preview = { it < 6_000L }
            button = { it >= 5_000L }
        }

        car.watch()
        advanceUntilIdle()

        assertEquals(listOf(5_000L), car.clicks)
        assertEquals("left after four looks without the header", 7_500L, currentTime)
    }
}
