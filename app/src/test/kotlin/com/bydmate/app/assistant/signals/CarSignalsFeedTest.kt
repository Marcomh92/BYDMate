package com.bydmate.app.assistant.signals

import android.location.Location
import app.cash.turbine.test
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.loop.TimedSnapshot
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-03 / TST-5: the real [CarSignalsFeed] under test (no mock at the seam). The feed subscribes
 * to the polling loop itself; here the loop's sample flow stays silent and the feed is driven
 * through its public test drivers ([CarSignalsFeed.onSample] / [CarSignalsFeed.onLocation], the
 * same calls `TrackingService` makes), which is exactly the surface production uses.
 *
 * Adversary angles: tick before any GPS fix, fix without accuracy, a stale fix carried into the
 * next tick, and a late collector that must still see the newest tick.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CarSignalsFeedTest {

    private val samples = MutableSharedFlow<TimedSnapshot>(extraBufferCapacity = 1)
    private lateinit var feed: CarSignalsFeed

    @Before fun setUp() {
        // The loop is a platform edge here; its samples flow stays silent so the feed is driven
        // only through onSample/onLocation, the calls TrackingService makes in production.
        val loop = mockk<SharedAdaptiveLoop>()
        every { loop.samples } returns samples
        feed = CarSignalsFeed(loop, nowWall = { 4242L })
    }

    private fun location(lat: Double, lon: Double, accuracy: Float? = null): Location =
        Location("w03-feed").apply {
            latitude = lat
            longitude = lon
            if (accuracy != null) setAccuracy(accuracy)
        }

    @Test fun `latest is null before the first sample and no location is known`() {
        assertNull(feed.latest.value)
        assertNull(feed.latestLocation())
    }

    @Test fun `onSample publishes a tick carrying the snapshot and merging no-fix-yet`() {
        val data = fakeDiPars(powerState = 2, speed = 50)

        feed.onSample(data, measuredAtElapsedMs = 1234L, receivedAtWallMs = 99000L)

        val tick = feed.latest.value
        assertSame(data, tick?.data)
        assertEquals(1234L, tick?.measuredAtElapsedMs)
        assertEquals(99000L, tick?.receivedAtWallMs)
        assertNull(tick?.location)
        assertEquals(false, tick?.nav?.guidanceActive)
    }

    @Test fun `onLocation records the newest fix and the next tick carries it`() {
        feed.onLocation(location(52.09, 5.12, accuracy = 12f))

        val fix = feed.latestLocation()
        assertEquals(52.09, fix?.latitude)
        assertEquals(5.12, fix?.longitude)
        assertEquals(12f, fix?.accuracyMeters)
        assertEquals(4242L, fix?.atWallMs)
        assertEquals(true, fix?.isLive)

        feed.onSample(fakeDiPars(speed = 30), measuredAtElapsedMs = 1L, receivedAtWallMs = 2L)
        assertSame(fix, feed.latest.value?.location)
    }

    @Test fun `a fix without accuracy reports null accuracy instead of inventing one`() {
        feed.onLocation(location(52.0, 5.0))

        assertNull(feed.latestLocation()?.accuracyMeters)
    }

    @Test fun `locations flow emits each published fix in order`() = runTest {
        feed.locations.test {
            feed.onLocation(location(1.0, 2.0))
            feed.onLocation(location(3.0, 4.0))
            assertEquals(1.0, awaitItem().latitude, 0.0)
            assertEquals(3.0, awaitItem().latitude, 0.0)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test fun `ticks replay the newest snapshot to a late collector`() = runTest {
        feed.onSample(fakeDiPars(speed = 10), measuredAtElapsedMs = 10L)
        feed.onSample(fakeDiPars(speed = 20), measuredAtElapsedMs = 20L)

        feed.ticks.test {
            val first = awaitItem()
            assertEquals(20L, first.measuredAtElapsedMs)
            assertEquals(20, first.data.speed)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
