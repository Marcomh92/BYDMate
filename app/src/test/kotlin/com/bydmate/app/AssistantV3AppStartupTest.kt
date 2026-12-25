package com.bydmate.app

import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.bench.BenchEntryPoint
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.ui.debug.HeadUnitSpikeEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W-03 / TST-5 / LNK-12: the real [BYDMateApp] start sequence under Robolectric — the real Hilt
 * graph, no test application substitute, no new dependency. Robolectric instantiates
 * [BYDMateApp] (and runs its `onCreate`, including the guarded lazy v3 start) before this test
 * body; reaching the assertions at all proves app start survived graph construction.
 *
 * Only the hardware edges are driven by hand, through the same public seams production uses:
 * one fake car signal through [CarSignalsFeed], one `calls.state` push and one `messages.posted`
 * push through the real [LinkPushBus]. Each effect is observed on the production consumer
 * (feed `latest`, call-state source `state`, messages source `posted` flow). Waits are bounded
 * polls on real dispatcher threads (the graph's scopes run on `Dispatchers.Default`); nothing
 * sleeps unbounded.
 *
 * Runs in its own JVM through `:app:testDebugAppStartup` (which `testDebugUnitTest` triggers): the
 * started app's loops outlive each test and would disturb other tests in the same process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = BYDMateApp::class, sdk = [29])
class AssistantV3AppStartupTest {

    // No test-only entry point: a test-source @EntryPoint is never generated into the main
    // Hilt component (ClassCastException at the accessor). The graph is reached through the
    // production entry points instead: HeadUnitSpikeEntryPoint (main source set) for the car
    // signals feed and call-state source, and the debug-only BenchEntryPoint (debug source
    // set, compiled into the debug component these tests run against) for the link push bus.
    private val app: BYDMateApp get() = ApplicationProvider.getApplicationContext()
    private val spikeEntryPoint: HeadUnitSpikeEntryPoint
        get() = EntryPointAccessors.fromApplication(app, HeadUnitSpikeEntryPoint::class.java)
    private val benchEntryPoint: BenchEntryPoint
        get() = EntryPointAccessors.fromApplication(app, BenchEntryPoint::class.java)

    private fun awaitTrue(description: String, timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            if (condition()) return
            Thread.sleep(25L)
        }
        fail("timed out after ${timeoutMs}ms waiting for: $description")
    }

    @Test fun `the real BYDMateApp started its Hilt graph and the guarded v3 startup`() {
        // Reaching here means onCreate completed; the injected holder must be initialized.
        assertNotNull(app.assistantV3Startup)
        assertNotNull(spikeEntryPoint.carSignalsFeed())
        assertNotNull(spikeEntryPoint.linkCallStateSource())
        // No production entry point exposes LinkMessagesSource; its `posted` flow is exactly
        // the push bus's messagesPosted SharedFlow (LinkMessagesSource.kt), so that is the
        // production accessor observed below.
        assertNotNull(benchEntryPoint.linkPushBus().messagesPosted)
    }

    @Test fun `the v3 startup subscribed the messages service to phone messages`() {
        // MessagesService is the only collector of this flow and subscribes in start(), so this
        // fails when the app no longer runs the v3 startup. No test collector may be added here.
        val posted = benchEntryPoint.linkPushBus().messagesPosted as MutableSharedFlow<PhoneMessageThread>

        awaitTrue("the messages service to collect messages.posted") { posted.subscriptionCount.value > 0 }
    }

    @Test fun `one fake car signal through the real feed is observable`() {
        val feed = spikeEntryPoint.carSignalsFeed()
        val data = fakeDiPars(powerState = 2, speed = 50, gear = 4, soc = 81)

        feed.onSample(data, measuredAtElapsedMs = 777L, receivedAtWallMs = 123_456L)

        val tick = feed.latest.value
        assertNotNull("feed must publish the pushed snapshot", tick)
        assertEquals(777L, tick?.measuredAtElapsedMs)
        assertEquals(123_456L, tick?.receivedAtWallMs)
        assertEquals(2, tick?.data?.powerState)
        assertEquals(50, tick?.data?.speed)
    }

    @Test fun `one fake GPS fix through the real feed hook is observable`() {
        val feed = spikeEntryPoint.carSignalsFeed()
        feed.onLocation(Location("w03-app").apply {
            latitude = 52.09
            longitude = 5.12
            setAccuracy(9f)
        })

        awaitTrue("latestLocation to carry the pushed fix") {
            feed.latestLocation()?.latitude == 52.09
        }
        assertEquals(5.12, feed.latestLocation()?.longitude)
        assertEquals(9f, feed.latestLocation()?.accuracyMeters)
    }

    @Test fun `one calls state push reaches the real call state source`() {
        val pushBus = benchEntryPoint.linkPushBus()
        val source = spikeEntryPoint.linkCallStateSource()

        pushBus.publishCallState(
            PhoneCallStateEvent(PhoneCallState.RINGING, tsMs = 555L, name = "Anna"),
        )

        awaitTrue("call state source to show ringing") {
            source.state.value.state == PhoneCallState.RINGING
        }
        assertEquals(555L, source.state.value.tsMs)
    }

    @Test fun `one messages posted push reaches the real messages source`() {
        val pushBus = benchEntryPoint.linkPushBus()
        // LinkMessagesSource.posted is this exact SharedFlow (LinkMessagesSource.kt: `val
        // posted = pushBus.messagesPosted`); no production entry point exposes the source.
        // Deterministic sink: completion signals instead of polling shared state. The
        // collector is a plain collecting sink on the bus flow (see the no-entry-point
        // note above); the deferreds complete exactly on subscription and on receipt.
        val subscribed = CompletableDeferred<Unit>()
        val received = CompletableDeferred<PhoneMessageThread>()
        val collector = CoroutineScope(Dispatchers.Default).launch {
            pushBus.messagesPosted.onSubscription { subscribed.complete(Unit) }.collect { thread ->
                if (thread.threadId == "w03-thread") received.complete(thread)
            }
        }
        try {
            runBlocking { withTimeout(10_000L) { subscribed.await() } }
            pushBus.publishMessagesPosted(
                PhoneMessageThread(
                    threadId = "w03-thread",
                    app = "sms",
                    appLabel = "Messages",
                    group = false,
                    title = "Anna",
                    messages = listOf(PhoneMessage(tsMs = 42L, from = "Anna", text = "Hoi")),
                    canReply = true,
                    canMarkRead = true,
                ),
            )
            val thread = runBlocking { withTimeout(10_000L) { received.await() } }
            assertEquals("Anna", thread.title)
            assertEquals("Hoi", thread.messages.single().text)
        } finally {
            collector.cancel()
        }
    }
}

